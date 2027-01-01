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
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test

/**
 * The command another context's saga or timer sent, at its target's command topic: the source commit its record names is
 * compared there, and a conflict parks the aggregate at its first attempt, marked as what no automatic retry settles.
 */
class IntakeSourceConflictTest : CommandIntakeFixtures() {
    /**
     * A reservation as a timer sends one, `wow:` and [name] both its id and its request id, or, with a [caller], what
     * differs from it in that alone.
     */
    private fun wire(
        name: String,
        ref: AggregateRef,
        caller: Caller? = null,
        quantity: Int = 1,
    ): CommandWire = ClusterCodec.wire(
        "stock.item.Reserve",
        Command(
            "wow:$name",
            "wow:$name",
            ref,
            Reserve(quantity),
            headers = ScheduleContext("sales.order/$TENANT/o-1#reserve@1", "reserve", 1, 0).headers(),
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
            eventually { backends.log.read(free.ref).toList().size == 1 }
            listOf(held to "'$STORED'", unnamed to "with no source commit id stored").forEach { (record, stored) ->
                val parked = backends.ledger.parked(INTAKE, record.ref)!!
                parked.reason.assert().contains(SourceCommitConflictException::class.java.name, "'$SENT'", stored)
                parked.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
                parked.retries.assert().isEqualTo(0)
            }
            stock.decided.assert().containsExactly(free.id)
            backends.log.read(free.ref).toList().single().sourceAppendId.assert().isEqualTo(SENT)
        }

    /**
     * The lane of a creation that names no aggregate has a `/` in its id, which no aggregate's id has: an item's may be
     * as near to it as `(none):` and the same request id, and is neither held behind the creation nor skipped with it.
     */
    @Test
    fun `a timer's creation that names no item parks apart from an item named like its lane, which goes on`(): Unit =
        runBlocking {
            val node = stockNode().also { it.start() }
            val backends = stockBackends.backends(STOCK)
            val unnamed = timer("unnamed", due = System.currentTimeMillis()).copyWith(target = ITEM.unassigned(TENANT))
            val lane = ITEM.ref(TENANT, "(none)/${unnamed.requestId}")
            val namesake = ITEM.ref(TENANT, "(none):${unnamed.requestId}")
            backends.log.voidRequest(ITEM.ref(TENANT, "i-elsewhere"), unnamed.requestId, STORED)

            ContextTimerFirer(emptyList(), coordinator, admissionOf(), sender).fire(unnamed)
                .assert().isEqualTo(TimerOutcomes.SENT)
            eventually { backends.ledger.parked(INTAKE, lane) != null }
            val parked = checkNotNull(backends.ledger.parked(INTAKE, lane))
            parked.reason.assert().contains("'$SENT'", "'$STORED'")
            // Read past its offset: whatever comes to its lane from now on waits behind it.
            eventually { checkpoint(node, lane) >= 1L }

            val first = wire("c-first", namesake).also { sender.send(it) }
            eventually { backends.log.read(namesake).toList().size == 1 }
            backends.ledger.parked(INTAKE, namesake).assert().isNull()
            checkNotNull(backends.ledger.parked(INTAKE, lane)).parkingId.assert().isEqualTo(parked.parkingId)

            node.context(STOCK).intake!!.skip(CommandIntake.NAME, lane).assert().isTrue()
            backends.ledger.parked(INTAKE, lane).assert().isNull()

            val later = wire("c-later", namesake).also { sender.send(it) }
            eventually { backends.log.read(namesake).toList().size == 2 }
            backends.log.read(namesake).toList().map { it.requestId }.assert()
                .containsExactly(first.requestId, later.requestId)
            stock.decided.assert().containsExactly(first.id, later.id)
        }

    private val log = InMemoryEventLog()
    private val coordinator by lazy {
        WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin(STOCK_SERVICE, "stock-1"),
        )
    }

    /** An intake alone, whose every answer a test sees. */
    private val intake by lazy {
        CommandIntake(
            STOCK,
            listOf(stock.model),
            coordinator,
            SourceTopics(topics, PREFIX, topics, intake = true),
            admissionOf(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log))),
        )
    }

    /** The timer of a sales order that reserves the item `i-<name>` at [due], its schedule set by the commit [SENT]. */
    private fun timer(name: String, due: Long) = Timer(
        id = "sales.order/$TENANT/o-1#$name@1",
        owner = ORDER.ref(TENANT, "o-1"),
        key = name,
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(due),
        dueAt = due,
        target = ITEM.ref(TENANT, "i-$name"),
        commandType = "stock.item.Reserve",
        body = """{"quantity":1}""",
        sourceRequestId = "req-$name",
        sourceAppendId = SENT,
    )

    /** What the intake tells a timer's record by is what a timer writes: its loop on time, an operator before it. */
    @Test
    fun `a record a timer sent over the topic keeps its source, whether its loop or an operator fired it`(): Unit =
        runBlocking {
            val now = System.currentTimeMillis()
            val onTime = timer("on-time", due = now)
            val byHand = timer("by-hand", due = now + 3_600_000)
            val firer = ContextTimerFirer(emptyList(), coordinator, admissionOf(), sender)
            firer.fire(onTime).assert().isEqualTo(TimerOutcomes.SENT)
            firer.fireDetailed(byHand, realNow = now).outcome.assert().isEqualTo(ObservedOutcome.SENT)

            topics.messages(COMMANDS).map { CommandMessages.commandOf(EnvelopeCodec.decode(it.value)) }
                .forEach { intake.execute(it, null) }

            listOf(onTime, byHand).forEach { timer ->
                log.read(timer.target).toList().single().run {
                    requestId.assert().describedAs(timer.key).isEqualTo(timer.requestId)
                    sourceAppendId.assert().describedAs(timer.key).isEqualTo(SENT)
                }
            }
        }

    /** Where the receipts of the command go that the order saga of `o-1` sent: its commit's too. */
    private val replyTo = ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-1"), 1, 0, committed = true)

    /** The reservation as the order saga sends it: no schedule, and its receipts awaited. */
    private fun sagas(name: String, ref: AggregateRef, quantity: Int = 1): CommandWire =
        wire(name, ref, quantity = quantity).copyWith(headers = emptyMap(), replyTo = replyTo)

    private fun receipts(): List<Any> =
        topics.messages(RECEIPTS).map { CommandMessages.receiptOf(EnvelopeCodec.decode(it.value)) }

    /** A saga's command, as a timer's, and each receipt of it tells what its handler's commands are sent from. */
    @Test
    fun `a saga's record keeps its source, and so do its receipts, its commit's and its rejection's`(): Unit =
        runBlocking {
            topics.create(RECEIPTS, PARTITIONS)
            val committed = sagas("c-committed", ITEM.ref(TENANT, "i-committed"))
            val rejected = sagas("c-rejected", ITEM.ref(TENANT, "i-rejected"), quantity = AVAILABLE + 1)
            // Written with a source, and by no saga: its receipt says what it was admitted with, none.
            val forged = sagas("c-forged", ITEM.ref(TENANT, "i-forged")).copyWith(id = "c-forged")

            listOf(committed, rejected, forged).forEach { intake.execute(it, null) }

            log.read(committed.ref).toList().single().sourceAppendId.assert().isEqualTo(SENT)
            val (ofCommitted, ofRejected, ofForged) = receipts()
            (ofCommitted as CommandReceipt.Committed<*>).run { commandId to sourceAppendId }
                .assert().isEqualTo(committed.id to SENT)
            (ofRejected as CommandReceipt.Rejected<*>).run { commandId to sourceAppendId }
                .assert().isEqualTo(rejected.id to SENT)
            (ofForged as CommandReceipt.Committed<*>).run { commandId to sourceAppendId }
                .assert().isEqualTo(forged.id to null)
        }

    @Test
    fun `a saga's record whose request another source holds parks at the intake, and sends no receipt`(): Unit =
        runBlocking {
            topics.create(RECEIPTS, PARTITIONS)
            stockNode().start()
            val backends = stockBackends.backends(STOCK)
            val held = sagas("c-held", ITEM.ref(TENANT, "i-held"))
            val unnamed = sagas("c-unnamed", ITEM.ref(TENANT, "i-unnamed"))
            backends.log.voidRequest(held.ref, held.requestId, STORED)
            backends.log.voidRequest(unnamed.ref, unnamed.requestId, null)

            listOf(held, unnamed).forEach { sender.send(it) }

            eventually { listOf(held, unnamed).all { backends.ledger.parked(INTAKE, it.ref) != null } }
            listOf(held to "'$STORED'", unnamed to "with no source commit id stored").forEach { (record, stored) ->
                val parked = backends.ledger.parked(INTAKE, record.ref)!!
                parked.reason.assert().contains(SourceCommitConflictException::class.java.name, "'$SENT'", stored)
                parked.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
                parked.retries.assert().isEqualTo(0)
            }
            stock.decided.assert().isEmpty()
            topics.messages(RECEIPTS).assert().isEmpty()
        }

    /** A producer's plain command, neither derived by a saga nor sent for a schedule. */
    private fun CommandWire.plain(): CommandWire = copyWith(causation = null, headers = emptyMap())

    /** The command topic is open to any producer of its service, and only a derived command is of a source commit. */
    @Test
    fun `a record of neither a saga nor a timer keeps none of the source it names, and its repeats are no conflict`(): Unit =
        runBlocking {
            topics.create(RECEIPTS, PARTITIONS)
            val ordinary = mapOf<String, (CommandWire) -> CommandWire>(
                "no causation and no schedule" to { it.plain() },
                "no causation, a schedule that names no slot" to {
                    it.copyWith(causation = null, headers = it.headers - ScheduleContext.SLOT)
                },
                "a request id any producer may give" to { it.copyWith(id = "r-${it.id}", requestId = "r-${it.id}") },
                "an id that is not its request's" to { it.copyWith(id = "c-${it.id}") },
                "a receipt awaited, with no causation" to { it.plain().copyWith(replyTo = replyTo) },
            )
            val firsts = ArrayList<String>()
            ordinary.entries.forEachIndexed { index, (case, written) ->
                val sent = written(wire("c-plain-$index", ITEM.ref(TENANT, "i-plain-$index")))
                firsts += sent.id
                sent.sourceAppendId.assert().describedAs(case).isEqualTo(SENT)

                intake.execute(sent, null)
                // Named again, from another source: answered as the repeat it is.
                intake.execute(sent.copyWith(sourceAppendId = STORED), null)

                log.read(sent.ref).toList().single().sourceAppendId.assert().describedAs(case).isNull()

                // Nor does the void of one whose refusal is proven name it; a producer's own is proven by nothing.
                val unread = written(wire("c-unread-$index", ITEM.unassigned(TENANT)))
                    .copyWith(body = ClusterCodec.mapper.readTree("""{"since":"2.0"}"""))
                intake.execute(unread, null)
                val proven = unread.causation != null || unread.replyTo != null
                log.findByRequestId(ITEM, TENANT, unread.requestId).assert().describedAs(case)
                    .isEqualTo(if (proven) RequestLookup.Voided.of(null) else null)
            }
            stock.decided.assert().containsExactlyElementsOf(firsts)
        }

    @Test
    fun `a record of the source the target holds is a repeat, and one that is unread keeps its source in the lane`():
        Unit = runBlocking {
        val sent = wire("c-1", ITEM.ref(TENANT, "i-1"))
        repeat(2) { intake.execute(sent, null) }
        stock.decided.assert().containsExactly(sent.id)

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
