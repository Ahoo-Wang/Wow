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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.AdmissionReads
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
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
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #11059 at the command topic's intake: a command the server itself made, read again by a release that does not read it
 * (its type, its body, an id or its tenant refused by now), is answered by the commit the log holds, never as refused.
 * A record that carries a caller, or that a relaying node marked, has nothing looked up.
 */
class IntakeUnreadRetryTest : CommandIntakeFixtures() {
    private val log = InMemoryEventLog()
    private val reads = AdmissionReads(log)
    private val signals = CopyOnWriteArrayList<WaitSignal>()

    /** The item as a release has it that dropped [Reserve]; with [alias], under a new name. */
    private fun later(alias: Boolean): AggregateModel<ItemState> = aggregate(STOCK, "item") {
        initial { ItemState() }
        decide<Hold>(Creation.ALLOWED) { _, body -> Decision.events(Reserved(body.quantity)) }
        if (alias) alias<Hold>("stock.item.Reserve")
        evolve<Reserved> { reserved += it.quantity }
    }

    data class Hold(val quantity: Int)

    private fun intake(
        model: AggregateModel<*> = stock.model,
        tenants: TenantPolicy = TenantPolicy.CALLERS,
    ) = CommandIntake(
        STOCK,
        listOf(model),
        WaitCoordinator(
            Executor(Kernel(reads)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            SignalSender { _, signal, _ -> signals += signal },
            Origin(STOCK_SERVICE, "stock-1"),
            WaitOptions(),
        ),
        SourceTopics(topics, PREFIX, topics, intake = true),
        admissionOf(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads)), tenants = tenants),
    )

    private fun derived(
        requestId: String = "r-1",
        ref: AggregateRef = ITEM.ref(TENANT, "i-1"),
        quantity: Int = 1,
        caller: Caller? = null,
        relayed: Boolean = false,
        causation: Causation? = Causation("root", "root"),
    ): CommandWire = ClusterCodec.wire(
        "stock.item.Reserve",
        Command("c-$requestId", requestId, ref, Reserve(quantity), causation = causation, caller = caller),
        ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-1"), 1, committed = true),
        actingTenant = TENANT,
        relayed = relayed,
    )

    private fun json(body: String): JsonNode = ClusterCodec.mapper.readTree(body)

    private fun CommandWire.unreadable() = copyWith(body = json("""{"quantity":1,"since":"2.0"}"""))

    private fun receipt(): Any = CommandMessages.receiptOf(EnvelopeCodec.decode(topics.messages(RECEIPTS).last().value))

    private fun refusal(): ErrorInfo = (receipt() as CommandReceipt.Rejected<*>).error

    private suspend fun CommandIntake.assertAnswered(wire: CommandWire, ref: AggregateRef = wire.ref) {
        execute(wire, null).assert().isEqualTo(HandledEntry.NOTHING)
        val again = receipt()
        again.assert().describedAs(again.toString()).isInstanceOf(CommandReceipt.Committed::class.java)
        again as CommandReceipt.Committed<*>
        again.ref.assert().isEqualTo(ref)
        again.version.assert().isEqualTo(1)
        again.result.duplicate.assert().isTrue()
        again.result.function.name.assert().isIn("Reserve", "Hold")
    }

    @Test
    fun `a committed command whose body is not read by now sends the receipt of its commit`(): Unit = runBlocking {
        val intake = intake()
        intake.execute(derived(), null)
        intake.assertAnswered(derived().unreadable())
        // A creation that names no aggregate is answered by the one it created.
        intake.execute(derived("r-new", ITEM.unassigned(TENANT)), null)
        val created = (receipt() as CommandReceipt.Committed<*>).ref
        intake.assertAnswered(derived("r-new", ITEM.unassigned(TENANT)).unreadable(), created)
        stock.decided.assert().containsExactly("c-r-1", "c-r-new")
        reads.claims.assert().isEmpty()
    }

    @Test
    fun `a committed command of a type the context dropped is answered, and so is one it renamed`(): Unit = runBlocking {
        intake().execute(derived(), null)
        intake(later(alias = false)).assertAnswered(derived())
        intake(later(alias = true)).assertAnswered(derived().unreadable())
    }

    @Test
    fun `a committed command to a tenant its type is fixed out of by now is answered`(): Unit = runBlocking {
        val elsewhere = derived().copyWith(actingTenant = "other")
        intake().execute(elsewhere, null)
        val fixed = intake(tenants = TenantPolicy.fixed(mapOf(ITEM to "one")))
        fixed.assertAnswered(elsewhere)
        fixed.assertAnswered(elsewhere.unreadable())
        fixed.execute(elsewhere.copyWith(id = "c-2", requestId = "r-2"), null)
        refusal().code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        stock.decided.assert().containsExactly("c-r-1")
    }

    @Test
    fun `the wait of an answered command is told that it committed`(): Unit = runBlocking {
        val intake = intake()
        intake.execute(derived(), null)
        val wait = WaitContext(
            "w-1",
            Origin(SALES_SERVICE, "sales-1"),
            listOf(Hop.accepted(STOCK), Hop.committed(STOCK)),
            System.currentTimeMillis() + 60_000,
        )
        intake.execute(derived().unreadable(), wait)
        signals.map { it.result.hop to it.result.status }.assert().containsExactly(
            Hop.accepted(STOCK) to CommandResult.Status.SUCCEEDED,
            Hop.committed(STOCK) to CommandResult.Status.SUCCEEDED,
        )
        signals.last().result.duplicate.assert().isTrue()
    }

    @Test
    fun `one whose request cannot be looked up, or whose command name is unknown on either side, is thrown`(): Unit =
        runBlocking {
            intake().execute(derived(), null)
            reads.unavailable = true
            val unavail = runCatching { intake().execute(derived().unreadable(), null) }.exceptionOrNull()
            unavail.assert().isInstanceOf(WowProblemException::class.java)
            (unavail as WowProblemException).code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
            unavail.cause.assert().isInstanceOf(StorageUnavailableException::class.java)
            reads.unavailable = false
            // Both names unknown and different.
            (
                runCatching { intake(later(alias = false)).execute(derived().copyWith(type = "stock.item.Book"), null) }
                    .exceptionOrNull() as WowProblemException
                ).code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            // Mirror (#11246): sent unknown (Book), recorded known (Reserve).
            (
                runCatching { intake().execute(derived().copyWith(type = "stock.item.Book"), null) }
                    .exceptionOrNull() as WowProblemException
                ).code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            // Rolling upgrade (#11246): Release 2 commits Hold (@Alias Reserve), Release 1 receives unreadable Reserve retry.
            val renamedWire = ClusterCodec.wire(
                "stock.item.Hold",
                Command("c-r-ren", "r-ren", ITEM.ref(TENANT, "i-1"), Hold(1), causation = Causation("root", "root")),
                ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-1"), 1, committed = true),
                actingTenant = TENANT,
            )
            intake(later(alias = true)).execute(renamedWire, null)
            val receiptsBefore = topics.messages(RECEIPTS).size
            (
                runCatching { intake().execute(derived("r-ren").unreadable(), null) }
                    .exceptionOrNull() as WowProblemException
                ).code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            topics.messages(RECEIPTS).assert().hasSize(receiptsBefore)
        }

    @Test
    fun `one whose request is unused, voided, or another command's is refused, and appends nothing`(): Unit =
        runBlocking {
            val intake = intake()
            intake.execute(derived().unreadable(), null).assert().isEqualTo(HandledEntry.UNRECORDED)
            val unused = refusal()
            unused.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)

            log.voidRequest(ITEM.ref(TENANT, "i-1"), "r-void")
            intake.execute(derived("r-void").unreadable(), null)
            // A void proves the original refusal code so @OnRejected(codes) stays consistent.
            refusal().code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)

            intake.execute(derived(), null)
            // On another aggregate, and of another type.
            intake.execute(derived(ref = ITEM.ref(TENANT, "i-2")).unreadable(), null)
            refusal().assert().isEqualTo(unused)
            intake.execute(derived().copyWith(type = "stock.item.Restock").unreadable(), null)
            refusal().code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            // Unused request of an unknown type is still refused as unhandled.
            intake.execute(derived("r-unseen").copyWith(type = "stock.item.Book"), null)
            refusal().code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            stock.decided.assert().containsExactly("c-r-1")
        }

    @Test
    fun `a record with a caller, or none of its server's making, has nothing looked up and throws when replyTo is set`():
        Unit = runBlocking {
        val intake = intake()
        intake.execute(derived(), null)
        reads.inPartition.clear()
        reads.acrossType.clear()
        val alice = Caller.of(TENANT, subject = "alice")
        listOf(
            derived(caller = alice, causation = null),
            derived(caller = alice, causation = null, relayed = true),
            derived(caller = alice),
            derived(relayed = true),
        ).forEach { wire ->
            runCatching { intake.execute(wire.unreadable(), null) }.exceptionOrNull()
                .assert().isInstanceOf(UnprovenRefusalException::class.java)
            runCatching { intake.execute(wire.copyWith(type = "stock.item.Book"), null) }.exceptionOrNull()
                .assert().isInstanceOf(UnprovenRefusalException::class.java)
        }
        // A record with neither causation nor replyTo is not server-owned: refused at ACCEPTED with zero lookups.
        val unmarked = derived(causation = null).copyWith(replyTo = null)
        intake.execute(unmarked.unreadable(), null)
        intake.execute(unmarked.copyWith(type = "stock.item.Book"), null)
        // Unknown aggregate type throws UnprovenRefusalException with no lookup.
        val unknownAgg = derived(ref = me.ahoo.wow.api.aggregate.AggregateType(STOCK, "ghost").ref(TENANT, "g-1"))
        runCatching { intake.execute(unknownAgg, null) }.exceptionOrNull()
            .assert().isInstanceOf(UnprovenRefusalException::class.java)
        // Relayed records with no caller do not look up via ServiceCommandAdmission.admit either.
        val fixed = intake(tenants = TenantPolicy.fixed(mapOf(ITEM to "one")))
        runCatching { fixed.execute(derived(relayed = true).copyWith(actingTenant = "other"), null) }.exceptionOrNull()
            .assert().isInstanceOf(UnprovenRefusalException::class.java)
        // No log holds a stream under such an id (NUL or lone surrogate): proven refused without touching the store.
        listOf("r-\u0000", "r-\uD800").forEach { badId ->
            intake.execute(derived(badId).unreadable(), null)
            refusal().code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        }
        reads.lookups.assert().isEmpty()
    }

    @Test
    fun `a committed rejection is answered as it was`(): Unit = runBlocking {
        val rejecting = aggregate<ItemState>(STOCK, "item") {
            initial { ItemState() }
            decide<Reserve>(Creation.ALLOWED) { state, body ->
                val reserved = Reserved(body.quantity)
                if (state.reserved > 0) {
                    Decision.reject("sold-out", "None is left.", listOf(reserved))
                } else {
                    Decision.events(reserved)
                }
            }
            evolve<Reserved> { reserved += it.quantity }
        }
        val intake = intake(rejecting)
        // A rejection keeps its events only on an aggregate that exists.
        intake.execute(derived("r-0"), null)
        intake.execute(derived(), null)
        val first = refusal()
        intake.execute(derived().unreadable(), null).assert().isEqualTo(HandledEntry.NOTHING)
        refusal().assert().isEqualTo(first)
        first.code.assert().contains("sold-out")
    }
}
