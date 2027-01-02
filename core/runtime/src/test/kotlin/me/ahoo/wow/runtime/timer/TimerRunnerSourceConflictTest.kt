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

package me.ahoo.wow.runtime.timer

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.ItemsAdded
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.lang.reflect.Field
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * A timer whose target holds its request from another source commit parks at its first attempt: no retry changes what the
 * target holds. The reason an operator reads names the two commits, and nothing the command holds.
 */
class TimerRunnerSourceConflictTest : TimerRunnerFixtures() {
    private val parkedId = SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION)

    /** Each call of the log that is a round trip of a durable one, by its name. */
    private class Trips(private val delegate: EventLog) : EventLog by delegate {
        val made = ArrayList<String>()

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            made += "append"
            return delegate.append(stream, transport)
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int) =
            delegate.read(ref, fromVersion, toVersion).also { made += "read" }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int) =
            delegate.readTail(ref, fromVersion, earlier).also { made += "readTail" }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            made += "findByRequestId"
            return delegate.findByRequestId(ref, requestId)
        }

        override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup {
            made += "voidRequest"
            return delegate.voidRequest(ref, requestId, sourceAppendId)
        }

        /** What [block] calls. */
        suspend fun of(block: suspend () -> Unit): List<String> {
            made.clear()
            block()
            return made.toList()
        }
    }

    /** An aggregate whose id is its owner's: a command that names none goes to the one of the owner it is sent for. */
    private val wallet = aggregate<Any>(SHOP, "wallet") {
        id(AggregateIdSource.OWNER)
        initial { Any() }
        decide<AddItems>(Creation.ALLOWED) { _, body -> Decision.events(ItemsAdded(body.items)) }
        evolve<ItemsAdded> { }
    }
    private val memory = InMemoryEventLog()
    private val log = Trips(memory)
    private val registry = WaitRegistry()

    /** Made once its test has set [loopContext]: a command run on a thread of its own leaves virtual time waiting. */
    private val coordinator by lazy {
        WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            SubscriptionDirectory.NONE,
            LocalSignalSender("node-1", registry),
            Origin(SHOP_SERVICE, "node-1"),
            WaitOptions(),
            executionContext = loopContext,
        )
    }
    private val sending by lazy {
        ContextTimerFirer(
            listOf(cartModel(), wallet),
            coordinator,
            admissionOf(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log))),
        )
    }

    /** A due timer of the cart [id], under [key], that adds `s3cret-item` to it. */
    private fun adding(id: String, key: String = "add-$id") = Timer(
        id = "${order("o-1")}#$key@1",
        owner = order("o-1"),
        key = key,
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(clock.millis()),
        dueAt = clock.millis(),
        target = CART.ref(TENANT, id),
        commandType = "$CART.AddItems",
        body = """{"items":["s3cret-item"]}""",
        sourceRequestId = "req-$key",
        sourceAppendId = SENT,
        headers = mapOf("app_id" to "hidden-app"),
    )

    private fun sendingRunner(timers: TimerStore = store): TimerRunner =
        TimerRunner(
            SHOP,
            timers,
            ledger,
            sending,
            loop(maxAttempts = 10),
            RuntimeFailures.DEFAULT
        ).also { runners += it }

    private suspend fun parked(id: String): ParkedAggregate? = ledger.parked(parkedId, CART.ref(TENANT, id))

    private fun conflict(stored: String?) = SourceCommitConflictException(order("o-1"), "r-1", SENT, stored)

    @Test
    fun `a timer whose target holds its request from another source parks at once, and every other timer goes on`() =
        runTimerTest {
            val held = adding("held")
            val unnamed = adding("unnamed")
            val free = adding("free")
            memory.voidRequest(held.target, held.requestId, STORED)
            memory.voidRequest(unnamed.target, unnamed.requestId, null)
            listOf(held, unnamed, free).forEach { store.put(it).assert().isTrue() }

            sendingRunner().startPartition(0)
            awaitUntil { listOf(held, unnamed).all { status(it.key).status == TimerStatus.PARKED } }
            awaitUntil { status(free.key).status == TimerStatus.FIRED }

            listOf(held, unnamed).forEach { status(it.key).attempts.assert().describedAs(it.key).isEqualTo(1) }
            status(free.key).outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
            memory.read(free.target).toList().single().sourceAppendId.assert().isEqualTo(SENT)
            listOf(held, unnamed).forEach { memory.read(it.target).toList().assert().isEmpty() }

            checkNotNull(parked("held")).reason.assert()
                .contains(SourceCommitConflictException::class.java.name, "'$SENT'", "'$STORED'")
            checkNotNull(parked("unnamed")).reason.assert()
                .contains("'$SENT'", "with no source commit id stored")
            listOf("held", "unnamed").forEach {
                parked(it)!!.reason.assert().doesNotContain("s3cret-item").doesNotContain("hidden-app")
            }
            // Parked, it is not sent again however long it waits.
            clock.advance(10.minutes)
            advanceRounds(3)
            status(held.key).attempts.assert().isEqualTo(1)
        }

    @Test
    fun `an operator's retry of the same firing parks again, and a skip cancels the whole schedule`() = runTimerTest {
        answers["pay"] = conflict(STORED)
        store.put(timer("pay"))
        val runner = runner(loop = loop(maxAttempts = 10))
        runner.startPartition(0)
        awaitUntil { status("pay").status == TimerStatus.PARKED }
        awaitUntil { ledger.parked(parkedId, order("o-1")) != null }
        fired.size.assert().isEqualTo(1)

        runner.retry(order("o-1"), parkingId = null).assert().isEqualTo(1)
        awaitUntil { fired.size == 2 && status("pay").status == TimerStatus.PARKED }
        status("pay").attempts.assert().isEqualTo(1)
        awaitUntil { ledger.parked(parkedId, order("o-1")) != null }

        runner.skip(order("o-1")).assert().isEqualTo(1)
        status("pay").status.assert().isEqualTo(TimerStatus.CANCELLED)
        fired.size.assert().isEqualTo(2)
    }

    /** What the ledger parks [timer], which names no aggregate, under: its own request, as the command topic runs one. */
    private suspend fun parkedUnnamed(timer: Timer): ParkedAggregate? =
        ledger.parked(parkedId, timer.target.type.ref(TENANT, "(none)/${timer.requestId}"))

    /** A timer that adds to the wallet of [owner], whose id it leaves to admission: the target names none of it. */
    private fun addingToWalletOf(owner: String): Timer = adding(owner).copyWith(
        target = wallet.type.unassigned(TENANT),
        commandType = "${wallet.type}.AddItems",
        scope = Scope(owner),
    )

    @Test
    fun `two owners' timers that name no aggregate park apart, and skipping one leaves the other as it was`() =
        runTimerTest {
            val alice = addingToWalletOf("alice")
            val bob = addingToWalletOf("bob")
            alice.target.assert().isEqualTo(bob.target)
            memory.voidRequest(wallet.type.ref(TENANT, "alice"), alice.requestId, STORED)
            memory.voidRequest(wallet.type.ref(TENANT, "bob"), bob.requestId, OTHER)
            listOf(alice, bob).forEach { store.put(it).assert().isTrue() }

            val runner = sendingRunner()
            runner.startPartition(0)
            awaitUntil { listOf(alice, bob).all { status(it.key).status == TimerStatus.PARKED } }
            awaitUntil { listOf(alice, bob).all { parkedUnnamed(it) != null } }

            val alicesEntry = checkNotNull(parkedUnnamed(alice))
            alicesEntry.reason.assert().contains(alice.id, "'$SENT'", "'$STORED'").doesNotContain(OTHER)
            val bobsEntry = checkNotNull(parkedUnnamed(bob))
            bobsEntry.reason.assert().contains(bob.id, "'$SENT'", "'$OTHER'").doesNotContain(STORED)
            ledger.parked(parkedId, alice.target).assert().isNull()

            runner.skip(alicesEntry.ref, alicesEntry.parkingId).assert().isEqualTo(1)

            status(alice.key).status.assert().isEqualTo(TimerStatus.CANCELLED)
            status(alice.key).outcome.assert().isEqualTo(TimerOutcomes.SKIPPED)
            parkedUnnamed(alice).assert().isNull()
            status(bob.key).status.assert().isEqualTo(TimerStatus.PARKED)
            checkNotNull(parkedUnnamed(bob)).run { parkingId to reason }.assert()
                .isEqualTo(bobsEntry.parkingId to bobsEntry.reason)

            // The one left is still an operator's to retry: sent again, it parks again under the same entry's ref.
            runner.retry(bobsEntry.ref, bobsEntry.parkingId).assert().isEqualTo(1)
            awaitUntil { status(bob.key).status == TimerStatus.PARKED && parkedUnnamed(bob) != null }
            status(bob.key).attempts.assert().isEqualTo(1)
            status(alice.key).status.assert().isEqualTo(TimerStatus.CANCELLED)
        }

    /** What the ledger parks [timer] under, whether or not it names an aggregate. */
    private suspend fun parkedOf(timer: Timer): ParkedAggregate? =
        if (timer.target.isAssigned) ledger.parked(parkedId, timer.target) else parkedUnnamed(timer)

    /**
     * An aggregate's own id may be `(none):` and any text without a `/`, a timer's request id included: none of them is
     * what a timer that names no aggregate parks under.
     */
    @Test
    fun `a timer that names no aggregate and the aggregates named like it are each retried and skipped alone`() =
        runTimerTest {
            val unnamed = adding("unnamed").copyWith(target = CART.unassigned(TENANT))
            val prefixed = adding("(none):wow:order-1", key = "add-prefixed")
            val namesake = adding("(none):${unnamed.requestId}", key = "add-namesake")
            val timers = listOf(unnamed, prefixed, namesake)
            memory.voidRequest(CART.ref(TENANT, "elsewhere"), unnamed.requestId, STORED)
            listOf(prefixed, namesake).forEach { memory.voidRequest(it.target, it.requestId, STORED) }
            timers.forEach { store.put(it).assert().isTrue() }

            val runner = sendingRunner()
            runner.startPartition(0)
            awaitUntil { timers.all { status(it.key).status == TimerStatus.PARKED && parkedOf(it) != null } }
            val parkings = timers.associate { timer ->
                val entry = checkNotNull(parkedOf(timer))
                entry.reason.assert().describedAs(timer.key).startsWith("${timer.id}: ")
                timer.key to entry.parkingId
            }
            suspend fun assertLeftAsItWas(timer: Timer) {
                status(timer.key).status.assert().describedAs(timer.key).isEqualTo(TimerStatus.PARKED)
                checkNotNull(parkedOf(timer)).parkingId.assert().describedAs(timer.key).isEqualTo(parkings[timer.key])
            }

            runner.skip(namesake.target, parkings[namesake.key]).assert().isEqualTo(1)
            status(namesake.key).status.assert().isEqualTo(TimerStatus.CANCELLED)
            parkedOf(namesake).assert().isNull()
            listOf(unnamed, prefixed).forEach { assertLeftAsItWas(it) }

            // Sent again, it conflicts again: its first parking is released, and the one it is in now is another.
            runner.retry(prefixed.target, parkings[prefixed.key]).assert().isEqualTo(1)
            awaitUntil {
                val again = parkedOf(prefixed)?.parkingId
                status(prefixed.key).status == TimerStatus.PARKED && again != null && again != parkings[prefixed.key]
            }
            assertLeftAsItWas(unnamed)
            status(namesake.key).status.assert().isEqualTo(TimerStatus.CANCELLED)

            runner.skip(checkNotNull(parkedOf(unnamed)).ref, parkings[unnamed.key]).assert().isEqualTo(1)
            status(unnamed.key).status.assert().isEqualTo(TimerStatus.CANCELLED)
            parkedOf(unnamed).assert().isNull()
            status(prefixed.key).status.assert().isEqualTo(TimerStatus.PARKED)
            parkedOf(prefixed).assert().isNotNull()
        }

    @Test
    fun `an entry of the plain target that names no aggregate still stands for every timer parked for it`() =
        runTimerTest {
            val timers = listOf("alice", "bob").map(::addingToWalletOf)
            timers.forEach {
                store.put(it).assert().isTrue()
                val parked = TimerChange(it, it.copyWith(status = TimerStatus.PARKED, attempts = 1))
                store.settle(listOf(parked)).assert().containsExactly(true)
            }
            val unnamed = wallet.type.unassigned(TENANT)
            ParkedAggregates(ledger).park(ParkedAggregate.of(parkedId, unnamed, 0, 1, "parked before", clock.millis()))

            sendingRunner().skip(unnamed).assert().isEqualTo(2)

            timers.forEach { status(it.key).status.assert().describedAs(it.key).isEqualTo(TimerStatus.CANCELLED) }
            ledger.parked(parkedId, unnamed).assert().isNull()
        }

    /** A timer that adds to the cart [id] each minute, its first slot still to come; a slot missed is coalesced. */
    private fun addingEachMinute(id: String): Timer {
        val rule = ScheduleRule.Cron("0 * * * * *", misfire = Misfire.COALESCE)
        val due = ScheduleSlots.firstDue(rule, clock.millis())
        return adding(id).copyWith(rule = rule, dueAt = due, slotDueAt = due)
    }

    private fun moveTo(time: Long) = clock.advance((time - clock.millis()).milliseconds)

    /**
     * The recurring timer of the cart [id] once an operator fired it by hand before its first slot, whose request alone
     * the cart holds from another source: answered why, and put back as it was. The fire may have run on a node that does
     * not own the partition, so parking the timer is left to the owner's own attempt.
     */
    private suspend fun firedByHand(id: String): Timer {
        val first = addingEachMinute(id)
        memory.voidRequest(first.target, first.requestId, STORED)
        store.put(first).assert().isTrue()
        val runner = sendingRunner()
        runner.startPartition(0)

        val answer = runner.fireNow(first.owner, first.key)

        answer.status.assert().isEqualTo(TriggerStatus.FAILED)
        answer.timerStatus.assert().isEqualTo(TimerStatus.PENDING)
        answer.reason.assert().contains("'$SENT'", "'$STORED'")
        status(first.key).run {
            status.assert().isEqualTo(TimerStatus.PENDING)
            listOf(slot, slotDueAt, dueAt).assert().isEqualTo(listOf(1L, first.slotDueAt, first.slotDueAt))
            attempts.assert().isEqualTo(0)
        }
        parked(id).assert().isNull()
        memory.read(first.target).toList().assert().isEmpty()
        return first
    }

    @Test
    fun `a recurring timer whose manual fire conflicted commits its next slot under that slot's own request`() =
        runTimerTest {
            val first = firedByHand("coalesced")
            val second = checkNotNull(ScheduleSlots.afterFired(first, first.slotDueAt))
            second.requestId.assert().isNotEqualTo(first.requestId)

            // No node looked between the two: the first slot is coalesced into the second, and never sent again.
            moveTo(second.slotDueAt + 1)
            awaitUntil { status(first.key).slot == 3L }

            status(first.key).run {
                status.assert().isEqualTo(TimerStatus.PENDING)
                outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
                attempts.assert().isEqualTo(0)
            }
            memory.read(first.target).toList().single().run {
                requestId.assert().isEqualTo(second.requestId)
                sourceAppendId.assert().isEqualTo(SENT)
            }
            advanceRounds(3)
            parked("coalesced").assert().isNull()
        }

    @Test
    fun `a recurring timer whose manual fire conflicted parks at the first attempt of that slot once it is due`() =
        runTimerTest {
            val first = firedByHand("parked")

            moveTo(first.slotDueAt)
            awaitUntil { status(first.key).status == TimerStatus.PARKED }
            awaitUntil { parked("parked") != null }

            status(first.key).run { slot to attempts }.assert().isEqualTo(1L to 1)
            checkNotNull(parked("parked")).reason.assert().contains("'$SENT'", "'$STORED'")
            memory.read(first.target).toList().assert().isEmpty()
        }

    @Test
    fun `a conflict is unrecoverable, and its reason names a source only where it is a name`() {
        val failures = RuntimeFailures.DEFAULT
        failures.classify(conflict(STORED), null).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        failures.reasonOf(conflict(STORED)).assert().endsWith(
            ": sent from source commit '$SENT' but its target holds the request id from source commit '$STORED'",
        )
        failures.reasonOf(conflict(null)).assert().endsWith(
            ": sent from source commit '$SENT' but its target holds the request id with no source commit id stored",
        )
        // A producer writes the record of a topic: what is no id is never quoted.
        failures.reasonOf(conflict("alice@example.com, paid 12")).assert()
            .contains("'$SENT'", "whose id is no name").doesNotContain("alice")
        // Described, its own message stays out of the log, as its fields are not the log's to keep.
        failures.forLog(
            conflict("alice@example.com")
        ).assert().isNotInstanceOf(SourceCommitConflictException::class.java)
    }

    /** What the source costs: one id derived, and no call of the log that a command of no source does not make. */
    @Test
    fun `a firing derives its request id once, and its source costs no round trip, committed or sent again`(): Unit =
        runBlocking {
            fun plain(id: String) = Command(
                id = "c-$id",
                requestId = "r-$id",
                ref = CART.ref(TENANT, id),
                body = AddItems(listOf("apple")),
                causation = Causation("root", "shop.order/$TENANT/o-1@1"),
            )
            val timer = adding("sourced")
            val unsourced = plain("plain")

            val committed = log.of { sending.fire(timer).assert().isEqualTo(TimerOutcomes.COMMITTED) }
            committed.assert().isEqualTo(log.of { coordinator.forward(cartModel(), unsourced, null) })
            val again = log.of { sending.fire(timer).assert().isEqualTo(TimerOutcomes.DUPLICATE) }
            again.assert().isEqualTo(log.of { coordinator.forward(cartModel(), unsourced, null) })

            // One text, read by its command's id, its request id and its stream: the one the timer derived.
            val stream = memory.read(timer.target).toList().single()
            stream.requestId.assert().isSameAs(timer.requestId)
            stream.commandId.assert().isSameAs(timer.requestId)
        }

    /** A store that keeps the changes made to it: their timers are the very ones the runner claimed and parked. */
    private class Changes(private val delegate: TimerStore) : TimerStore by delegate {
        val made = CopyOnWriteArrayList<TimerChange>()

        override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
            made += changes
            return delegate.settle(changes)
        }
    }

    /** Whether [timer] itself derived its request id: a copy of one that did has not, and would derive it again. */
    private fun derived(timer: Timer): Boolean = (REQUEST_ID.get(timer) as Lazy<*>).isInitialized()

    /** The ledger's ref of a timer that names no aggregate holds its request id, which its send has derived already. */
    @Test
    fun `a firing that parks a timer that names no aggregate derives its request id once, its send's`() =
        runTimerTest {
            val unnamed = addingToWalletOf("alice")
            memory.voidRequest(wallet.type.ref(TENANT, "alice"), unnamed.requestId, STORED)
            store.put(unnamed).assert().isTrue()
            val changes = Changes(store)

            sendingRunner(changes).startPartition(0)
            awaitUntil { status(unnamed.key).status == TimerStatus.PARKED && parkedUnnamed(unnamed) != null }

            val (claim, parking, parked) = changes.made
            changes.made.map { it.next.status }
                .assert().containsExactly(TimerStatus.FIRING, TimerStatus.PARKING, TimerStatus.PARKED)
            val claimed = claim.next
            derived(claimed).assert().isTrue()
            parking.loaded.assert().isSameAs(claimed)
            listOf(claim.loaded, parking.next, parked.next).forEach {
                it.assert().isNotSameAs(claimed)
                derived(it).assert().describedAs("$it").isFalse()
            }
        }

    private companion object {
        /** Where a timer keeps its request id once it derived it. */
        val REQUEST_ID: Field = Timer::class.java.getDeclaredField("requestId\$delegate").apply { isAccessible = true }

        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
        const val OTHER = "019a00d8-d0e8-7c5e-9b3a-4f1d2e6a8c07"
    }
}
