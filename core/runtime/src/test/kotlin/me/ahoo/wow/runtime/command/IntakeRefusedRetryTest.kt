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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.AdmissionReads
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandPermits
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.RefusingLater
import me.ahoo.wow.runtime.admission.UnprovenRefusalException
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #10852 at the command topic's intake: a command read again once its validators refuse it (a receipt that could not
 * be sent, a checkpoint not stored yet, its sender's retry) is answered by the commit the log holds. Its receipt says
 * that it committed, never that it was refused, which would have its saga undo what stands; and none is sent while its
 * request cannot be looked up. A caller this node refuses is told nothing of a commit, and has nothing looked up.
 */
class IntakeRefusedRetryTest : CommandIntakeFixtures() {
    private val log = InMemoryEventLog()
    private val reads = AdmissionReads(log)
    private val refused = CopyOnWriteArrayList<ObservedEvent.Refused>()
    private val signals = CopyOnWriteArrayList<WaitSignal>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is ObservedEvent.Refused) refused += event
        }
    }

    @Volatile
    private var allows = true
    private val authorizer = CommandAuthorizer { _, _ -> if (allows) Authorization.Allowed else DENIAL }

    /** The service that may not send its command, once it is set (`wow.callers.<service>.commands`). */
    @Volatile
    private var forbidden: String? = null
    private val permits = CommandPermits { caller, _, _, _ -> "Not permitted.".takeIf { caller.subject == forbidden } }

    /** The stock context's intake, whose validators take the first [taken] checks of an item's reservation. */
    private fun intake(taken: Int = 1) = CommandIntake(
        STOCK,
        listOf(stock.model),
        WaitCoordinator(
            Executor(Kernel(reads)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            SignalSender { _, signal, _ -> signals += signal },
            Origin(STOCK_SERVICE, "stock-1"),
            WaitOptions(),
        ),
        SourceTopics(topics, PREFIX, topics, intake = true),
        admissionOf(
            creations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads)),
            validators = listOf(RefusingLater(Reserve::class.java, taken)),
            authorizer = authorizer,
            platformRoles = PlatformRoles.of(PLATFORM_ADMIN),
        ).withCallPermits(STOCK_SERVICE, permits),
        observer = observer,
    )

    /** A reservation the order saga sent, which asks for the receipt of its commit too. */
    private fun derived(requestId: String = "r-1", ref: AggregateRef = ITEM.ref(TENANT, "i-1")): CommandWire =
        ClusterCodec.wire(
            "stock.item.Reserve",
            Command("c-$requestId", requestId, ref, Reserve(1), causation = Causation("root", "root")),
            ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-1"), 1, committed = true),
            actingTenant = TENANT,
        )

    /** A reservation of the caller [subject], in its own scope, [relayed] by another service or sent as itself. */
    private fun called(
        subject: String,
        requestId: String = "r-1",
        relayed: Boolean = true,
        service: Boolean = false,
        roles: List<String> = emptyList(),
        replyTo: ReplyTo? = null,
    ): CommandWire {
        val scope = if (service) Scope.NONE else Scope(subject)
        val caller = Caller.of(TENANT, scope, subject, service = service, roles = roles)
        val command = Command(
            "c-$requestId",
            requestId,
            ITEM.ref(TENANT, "i-1"),
            Reserve(1),
            scope = caller.scope,
            operator = caller.toOperator(),
            caller = caller,
        )
        return ClusterCodec.wire("stock.item.Reserve", command, replyTo, actingTenant = TENANT, relayed = relayed)
    }

    private fun liveWait() = WaitContext(
        "w-1",
        Origin(SALES_SERVICE, "sales-1"),
        listOf(Hop.committed(STOCK)),
        System.currentTimeMillis() + 60_000,
    )

    private fun receipts(): List<Any> =
        topics.messages(RECEIPTS).map { CommandMessages.receiptOf(EnvelopeCodec.decode(it.value)) }

    /** What the last receipt refuses its command with. */
    private fun refusal(): ErrorInfo = (receipts().last() as CommandReceipt.Rejected<*>).error

    @Test
    fun `a committed command the validators refuse by now sends the receipt of its commit, a duplicate`(): Unit =
        runBlocking {
            val intake = intake()
            listOf(derived(), derived("r-new", ITEM.unassigned(TENANT))).forEach { wire ->
                topics.messages(RECEIPTS).size.let { before ->
                    intake.execute(wire, null)
                    val first = receipts().last() as CommandReceipt.Committed<*>

                    // The log holds its outcome: nothing of the aggregate waits for the checkpoint (#7803).
                    intake.execute(wire, null).assert().isEqualTo(HandledEntry.NOTHING)

                    receipts().size.assert().isEqualTo(before + 2)
                    val again = receipts().last()
                    again.assert().describedAs(again.toString()).isInstanceOf(CommandReceipt.Committed::class.java)
                    again as CommandReceipt.Committed<*>
                    again.ref.assert().isEqualTo(first.ref)
                    again.version.assert().isEqualTo(first.version)
                    again.result.duplicate.assert().isTrue()
                }
            }
            stock.decided.assert().containsExactly("c-r-1", "c-r-new")
            refused.assert().isEmpty()
            reads.claims.assert().isEmpty()
        }

    @Test
    fun `a refused command whose request cannot be looked up is not settled, its receipt sent once it is`(): Unit =
        runBlocking {
            val intake = intake()
            intake.execute(derived(), null)
            reads.unavailable = true

            // Thrown: the subscription reads the command again, and pauses for a store that is down.
            val failure = runCatching { intake.execute(derived(), null) }.exceptionOrNull()
            failure.assert().isInstanceOf(WowProblemException::class.java)
            (failure as WowProblemException).code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
            failure.cause.assert().isInstanceOf(StorageUnavailableException::class.java)

            receipts().assert().hasSize(1)
            refused.assert().isEmpty()
            reads.unavailable = false
            intake.execute(derived(), null)
            (receipts().last() as CommandReceipt.Committed<*>).result.duplicate.assert().isTrue()
        }

    @Test
    fun `a command refused the first time is refused after one lookup, and appends nothing`(): Unit = runBlocking {
        intake(taken = 0).execute(derived(), null).assert().isEqualTo(HandledEntry.UNRECORDED)

        refusal().code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        refusal().violations.assert().containsExactly(RefusingLater.VIOLATION)
        reads.lookups.assert().containsExactly("r-1")
        reads.claims.assert().isEmpty()
        (0 until log.partitions).sumOf { log.head(it) ?: 0L }.assert().isZero()
    }

    /** Refused before its body is read: its answer is the one an unused request gets, and no store is asked. */
    @Test
    fun `a caller this node refuses is told nothing of a commit, and has nothing looked up`(): Unit = runBlocking {
        val intake = intake()
        val reply = ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-1"), 1, committed = true)
        intake.execute(called("alice", replyTo = reply), null)
        receipts().single().assert().isInstanceOf(CommandReceipt.Committed::class.java)
        reads.inPartition.clear()
        reads.acrossType.clear()

        suspend fun answered(wire: (String) -> CommandWire): ErrorInfo {
            signals.clear()
            intake.execute(wire("r-unused"), liveWait())
            val unused = signals.single().result
            unused.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            signals.clear()
            intake.execute(wire("r-1"), liveWait())
            val used = signals.single().result
            used.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            used.error.assert().isEqualTo(unused.error)
            return used.error!!
        }

        allows = false
        answered { called("alice", it) }.code.assert().isEqualTo(DENIAL.code)
        // With replyTo set, an unproven ACCEPTED refusal throws instead of sending a rejection receipt (#11059).
        runCatching { intake.execute(called("alice", "r-1", replyTo = reply), null) }.exceptionOrNull()
            .assert().isInstanceOf(UnprovenRefusalException::class.java)
        allows = true
        answered { called("alice", it, roles = listOf(PLATFORM_ADMIN)) }
            .code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        forbidden = "service:desk-service"
        answered { called("service:desk-service", it, relayed = false, service = true) }
            .code.assert().isEqualTo(FrameworkCodes.CALL_COMMAND_FORBIDDEN)
        reads.lookups.assert().isEmpty()
    }

    /** Authorized, and yet out of the aggregate's reach, which the kernel alone knows: the answer of an unused request. */
    @Test
    fun `a relayed caller out of the aggregate's scope is refused as invalid, as under an unused request`(): Unit =
        runBlocking {
            val intake = intake()
            intake.execute(called("alice"), null)

            signals.clear()
            intake.execute(called("bob", "r-unused"), liveWait())
            val unused = signals.single().result.error!!
            signals.clear()
            intake.execute(called("bob"), liveWait())
            val used = signals.single().result.error!!

            unused.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            used.assert().isEqualTo(unused)
            stock.decided.assert().containsExactly("c-r-1")
        }

    private companion object {
        const val PLATFORM_ADMIN = "platform-admin"
        val DENIAL = Authorization.Denied.of("Only a clerk may do this.", "stock.clerks-only")
    }
}
