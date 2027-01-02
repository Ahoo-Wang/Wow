/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.RetryCheckUnknownException
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.id.AggregateIdGenerator
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test

/**
 * #10852: a request that committed, sent again once a validator refuses its body: a rule of the time (`@Future`), or
 * one a release tightened. It is answered by the commit the log holds, never as a command that was refused: its sender
 * would undo what stands. What cannot be told whether it committed is no refusal either. Who gets no such answer is
 * [RefusedRetriesSecurityTest]'s.
 */
class RefusedRetriesTest : CommandGatewayFixtures() {
    private val reads = AdmissionReads(log)

    /** Draws `cart-n1`, `cart-n2`, ... and cannot aim, as a CosId generator: a request is looked up across the type. */
    private var drawn = 0
    private val drawing = IdGenerators(aggregates = AggregateIdGenerator { "cart-n${++drawn}" })

    private fun retrying(body: Class<*>, ids: IdGenerators = IdGenerators.DEFAULT) =
        gateway(validators = listOf(RefusingLater(body)), ids = ids, committed = CommittedRequests.of(reads))

    private fun CommandResult.assertDuplicateOf(first: CommandResult) {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        duplicate.assert().isTrue()
        ref.assert().isEqualTo(first.ref)
        version.assert().isEqualTo(first.version)
    }

    @Test
    fun `a committed command the validators refuse by now is answered as its duplicate, decided once`(): Unit =
        runBlocking {
            val gateway = retrying(AddItem::class.java)
            val adding = request(requestId = "r-1", wait = WaitPlan.COMMITTED)
            val first = gateway.execute(adding)
            first.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            gateway.execute(adding).assertDuplicateOf(first)

            decided.assert().hasSize(1)
            // Looked up in the partition of the cart it names, the refused attempt's one read.
            reads.inPartition.assert().containsExactly("r-1")
            reads.acrossType.assert().isEmpty()
        }

    @Test
    fun `a committed creation without an id is answered with the aggregate it created, from the one partition its id is aimed at`():
        Unit = runBlocking {
        val gateway = retrying(OpenCart::class.java)
        val opening = request("OpenCart", "{}", aggregateId = null, requestId = "r-open", wait = WaitPlan.COMMITTED)
        val first = gateway.execute(opening)
        first.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        gateway.execute(opening).assertDuplicateOf(first)

        decided.assert().hasSize(1)
        reads.inPartition.assert().containsExactly("r-open", "r-open")
        reads.acrossType.assert().isEmpty()
        reads.claims.assert().isEmpty()
        Partitioner.partitionOf(first.ref, log.partitions).assert()
            .isEqualTo(Partitioner.partitionOfRequest(model.type, TENANT, "r-open", log.partitions))
    }

    @Test
    fun `a committed creation of a generator that cannot aim is found across its type, and claims nothing again`(): Unit =
        runBlocking {
            val gateway = retrying(OpenCart::class.java, drawing)
            val opening = request("OpenCart", "{}", aggregateId = null, requestId = "r-open", wait = WaitPlan.COMMITTED)
            val first = gateway.execute(opening)
            first.ref.id.assert().isEqualTo("cart-n1")

            gateway.execute(opening).assertDuplicateOf(first)

            reads.acrossType.assert().containsExactly("r-open", "r-open")
            reads.inPartition.assert().isEmpty()
            // The first attempt's claim alone, and its draw.
            reads.claims.assert().containsExactly("r-open")
            drawn.assert().isEqualTo(1)
        }

    @Test
    fun `a refused command whose request cannot be looked up fails as a store that is down, never as invalid`(): Unit =
        runBlocking {
            val gateway = retrying(AddItem::class.java)
            val adding = request(requestId = "r-1", wait = WaitPlan.COMMITTED)
            gateway.execute(adding).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            reads.unavailable = true

            val failed = gateway.execute(adding)

            failed.status.assert().isEqualTo(CommandResult.Status.FAILED)
            failed.error!!.code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
            failed.error!!.violations.assert().isEmpty()
            reads.unavailable = false
            gateway.execute(adding).duplicate.assert().isTrue()
        }

    @Test
    fun `a refused command whose request was voided is refused for good, as every attempt of it is`(): Unit =
        runBlocking {
            log.voidRequest(model.type.ref(TENANT, "cart-1"), "r-void", null)
            val gateway = gateway(validators = listOf(REFUSING), committed = CommittedRequests.of(reads))
            listOf(
                request(requestId = "r-void"),
                request("OpenCart", "{}", aggregateId = null, requestId = "r-void"),
            ).forEach { voided ->
                val refused = gateway.execute(voided)
                refused.assertRefused(FrameworkCodes.COMMAND_REQUEST_VOIDED)
                refused.error!!.message.assert().contains("r-void")
            }
            reads.claims.assert().isEmpty()
            decided.assert().isEmpty()
        }

    @Test
    fun `a retry sent on is the command as it was sent, addressed to the aggregate its request created`(): Unit =
        runBlocking {
            val gateway = retrying(AddItem::class.java)
            val creating = request(aggregateId = null, requestId = "r-add", wait = WaitPlan.COMMITTED)
            val first = gateway.execute(creating)
            val decidedOnce: Command<*> = commands.single()

            gateway.execute(creating).assertDuplicateOf(first)

            commands.assert().containsExactly(decidedOnce)
        }

    @Test
    fun `a refused retry whose kernel check is undecidable fails as command unknown at the gateway`(): Unit =
        runBlocking {
            val base = gateway(committed = CommittedRequests.of(reads))
            base.execute(request("OpenCart", "{}", requestId = "r-open", wait = WaitPlan.COMMITTED))
                .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val transfer = request(
                Lifecycle.TRANSFER_OWNER,
                """{"ownerId":"bob"}""",
                requestId = "r-transfer",
                wait = WaitPlan.COMMITTED,
            )
            base.execute(transfer).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val missingHistory = object : EventLog by log {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    emptyFlow()
            }
            val undecidable = gateway(
                validators = listOf(REFUSING),
                coordinator = coordinator(executor = Executor(Kernel(missingHistory))),
                committed = CommittedRequests.of(reads),
            )

            val failed = undecidable.execute(transfer)

            failed.status.assert().isEqualTo(CommandResult.Status.FAILED)
            failed.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            failed.error!!.violations.assert().isEmpty()
        }

    @Test
    fun `a refused retry whose request lookup fails with a non-storage error fails as command unknown`(): Unit =
        runBlocking {
            val failingLog = object : EventLog by log {
                override suspend fun findByRequestId(ref: AggregateRef, requestId: String) =
                    error("corrupt record")
            }
            val gateway = gateway(validators = listOf(REFUSING), committed = CommittedRequests.of(failingLog))

            val failed = gateway.execute(request(requestId = "r-corrupt", wait = WaitPlan.COMMITTED))

            failed.status.assert().isEqualTo(CommandResult.Status.FAILED)
            failed.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            failed.error!!.message.assert().doesNotContain("corrupt record")
            failed.error!!.violations.assert().isEmpty()
        }

    @Test
    fun `a fatal error below what the lookup failed with is thrown, any other failure leaves the request unknown`():
        Unit = runBlocking {
        suspend fun failing(failure: Throwable): Throwable? =
            runCatching { findOrUnknown { throw failure } }.exceptionOrNull()
        val away = { cause: Throwable? -> StorageUnavailableException("away", cause) }
        val fatal = OutOfMemoryError("heap")
        (carrying(fatal) + carrying(fatal, away)).forEach { failure ->
            failing(failure).assert().describedAs(failure.toString()).isSameAs(fatal)
        }
        listOf(overflown(), cancelledByFatal()).forEach { failure ->
            failing(failure).assert().isInstanceOf(RetryCheckUnknownException::class.java)
            failing(failure)!!.cause.assert().isSameAs(failure)
        }
        val unavailable = overflown(away)
        failing(unavailable).assert().isSameAs(unavailable)
    }

    @Test
    fun `a committed id-less creation refused by validators on retry stays duplicate under a service-named authorizer`():
        Unit = runBlocking {
        val serviceNames = CommandAuthorizer { _, action ->
            val named = action.creation != Creation.NONE && action.ref.id != CommandGateway.UNADDRESSED
            if (named) Authorization.Denied("The service names its carts.") else Authorization.Allowed
        }
        listOf("aimed" to IdGenerators.DEFAULT, "drawn" to drawing).forEach { (kind, ids) ->
            val gateway = gateway(
                authorizer = serviceNames,
                validators = listOf(RefusingLater(OpenCart::class.java)),
                ids = ids,
                committed = CommittedRequests.of(reads),
            )
            val opening = request(
                command = "OpenCart",
                body = "{}",
                aggregateId = null,
                requestId = "r-$kind",
                wait = WaitPlan.COMMITTED,
            )
            val first = gateway.execute(opening)
            first.status.assert().describedAs(kind).isEqualTo(CommandResult.Status.SUCCEEDED)
            gateway.execute(opening).assertDuplicateOf(first)
        }
    }

    private companion object {
        val REFUSING = CommandValidator { listOf(RefusingLater.VIOLATION) }
    }
}
