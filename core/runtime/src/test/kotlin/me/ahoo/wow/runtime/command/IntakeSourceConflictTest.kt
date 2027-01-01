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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test

/**
 * The command another context's timer sent, at its target's command topic: the source commit its record names is compared
 * there, and a conflict parks the aggregate at its first attempt, marked as what no automatic retry settles.
 */
class IntakeSourceConflictTest : CommandIntakeFixtures() {
    private fun wire(
        id: String,
        ref: AggregateRef,
        caller: Caller? = null,
        quantity: Int = 1,
    ): CommandWire = ClusterCodec.wire(
        "stock.item.Reserve",
        Command(
            id,
            "r-$id",
            ref,
            Reserve(quantity),
            causation = Causation("root", "sales.order/$TENANT/o-1@1").takeIf { caller == null },
            caller = caller,
        ),
        actingTenant = TENANT,
    ).copyWith(sourceAppendId = SENT)

    @Test
    fun `a record whose request the target holds from another source parks at once, as unrecoverable`(): Unit =
        runBlocking {
            stockNode().start()
            val backends = stockBackends.backends(STOCK)
            val held = wire("c-held", ITEM.ref(TENANT, "i-held"))
            val unnamed = wire("c-unnamed", ITEM.ref(TENANT, "i-unnamed"))
            val free = wire("c-free", ITEM.ref(TENANT, "i-free"))
            backends.log.voidRequest(held.ref, held.requestId, STORED)
            backends.log.voidRequest(unnamed.ref, unnamed.requestId, null)

            listOf(held, unnamed, free).forEach { sender.send(it) }

            eventually { backends.ledger.parked(INTAKE, held.ref) != null }
            eventually { backends.ledger.parked(INTAKE, unnamed.ref) != null }
            eventually { free.id in stock.decided }
            listOf(held to "'$STORED'", unnamed to "with no source commit id stored").forEach { (record, stored) ->
                val parked = backends.ledger.parked(INTAKE, record.ref)!!
                parked.reason.assert().contains(SourceCommitConflictException::class.java.name, "'$SENT'", stored)
                parked.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
                parked.retries.assert().isEqualTo(0)
            }
            stock.decided.assert().containsExactly(free.id)
            backends.log.read(free.ref).toList().single().sourceAppendId.assert().isEqualTo(SENT)
        }

    private val log = InMemoryEventLog()

    /** An intake alone, whose every answer a test sees. */
    private val intake by lazy {
        CommandIntake(
            STOCK,
            listOf(stock.model),
            WaitCoordinator(
                Executor(Kernel(log)),
                WaitRegistry(),
                SubscriptionDirectory.NONE,
                { _, _, _ -> },
                Origin(STOCK_SERVICE, "stock-1"),
            ),
            SourceTopics(topics, PREFIX, topics, intake = true),
            admissionOf(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log))),
        )
    }

    @Test
    fun `a record of the source the target holds is a repeat, and one that is unread keeps its source in the lane`():
        Unit = runBlocking {
        val sent = wire("c-1", ITEM.ref(TENANT, "i-1"))
        repeat(2) { intake.execute(sent, null) }
        stock.decided.assert().containsExactly("c-1")

        // Its body no release reads any more: refused in its aggregate's lane, where the two sources are compared.
        val unread = { source: String? ->
            sent.copyWith(body = ClusterCodec.mapper.readTree("""{"since":"2.0"}"""), sourceAppendId = source)
        }
        intake.execute(unread(SENT), null)
        runCatching { intake.execute(unread(STORED), null) }.exceptionOrNull()
            .assert().isInstanceOf(SourceCommitConflictException::class.java)
        log.read(sent.ref).toList().assert().hasSize(1)

        // A creation whose refusal is proven voids its request under the source its record names.
        val unassigned = wire("c-2", ITEM.unassigned(TENANT))
            .copyWith(body = ClusterCodec.mapper.readTree("""{"since":"2.0"}"""))
        intake.execute(unassigned, null)
        log.findByRequestId(ITEM, TENANT, unassigned.requestId).assert().isEqualTo(RequestLookup.Voided.of(SENT))
    }

    @Test
    fun `a record with a caller keeps none of the source it names, and is compared with nothing`(): Unit = runBlocking {
        val alice = Caller.of(tenantId = TENANT, scope = Scope("alice"), subject = "alice")
        val sent = wire("c-caller", ITEM.ref(TENANT, "i-caller"), caller = alice)

        intake.execute(sent, null)
        // Held from no source, and named again with one: answered as the repeat it is.
        intake.execute(sent.copyWith(sourceAppendId = STORED), null)

        stock.reservations.single().sourceAppendId.assert().isNull()
        log.read(sent.ref).toList().single().sourceAppendId.assert().isNull()
    }

    private companion object {
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
