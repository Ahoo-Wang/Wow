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

package me.ahoo.wow.runtime.reservation

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.observation.CommandHookFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** The built-in `reservation` subscription (decision D50): it confirms the keys a committed entry reserved. */
class ReservationSubscriptionTest {
    data class Register(val name: String)
    data class Registered(val name: String)
    data class Rename(val name: String)
    data class Renamed(val name: String)
    data class Move(val name: String)

    /** Reserves both names and releases the user's own in one decision. */
    data class RegisterBoth(val first: String, val second: String)

    /** Reserves its name, then refuses, recording the refusal: a rejection that commits events. */
    data class Claim(val name: String)

    /** Releases the user's name, then refuses, recording the refusal. */
    data class Drop(val reason: String)
    data class Refused(val reason: String)

    /** Reserves and releases the key of its name in one decision, comparing it with none the user holds. */
    data class Respell(val name: String, val releaseFirst: Boolean)

    class User {
        var name: String? = null
    }

    private val model = aggregate<User>("shop", "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            when {
                reserve(NAMES, body.name) -> Decision.events(Registered(body.name))
                else -> Decision.reject("taken", body.name)
            }
        }
        decide<Rename> { _, body -> Decision.events(Renamed(body.name)) }
        decideSuspending<Move> { state, body ->
            when {
                reserve(NAMES, body.name) -> {
                    state.name?.let { release(NAMES, it) }
                    Decision.events(Renamed(body.name))
                }

                else -> Decision.reject("taken", body.name)
            }
        }
        decideSuspending<RegisterBoth> { state, body ->
            check(reserve(NAMES, body.first) && reserve(NAMES, body.second))
            state.name?.let { release(NAMES, it) }
            Decision.events(Renamed(body.first))
        }
        decideSuspending<Claim>(Creation.ALLOWED) { _, body ->
            if (!reserve(NAMES, body.name)) {
                return@decideSuspending Decision.reject("taken", body.name)
            }
            Decision.reject("refused", body.name, events = listOf(Refused(body.name)))
        }
        decide<Drop> { state, body ->
            state.name?.let { release(NAMES, it) }
            Decision.reject("refused", body.reason, events = listOf(Refused(body.reason)))
        }
        decideSuspending<Respell> { _, body ->
            if (body.releaseFirst) release(NAMES, body.name.lowercase())
            check(reserve(NAMES, body.name.lowercase()))
            if (!body.releaseFirst) release(NAMES, body.name.lowercase())
            Decision.events(Renamed(body.name))
        }
        evolve<Registered> { name = it.name }
        evolve<Renamed> { name = it.name }
        evolve<Refused> { }
    }

    /** The store the subscription settles through: it records the keys asked of it, and throws while [failing] is set. */
    private class RecordingStore(private val delegate: ReservationStore) : ReservationStore by delegate {
        /** The keys it was asked for, by their digests. */
        val asked = CopyOnWriteArraySet<String>()

        /** The keys a write here freed, by their digests. */
        val freed = CopyOnWriteArrayList<String>()

        @Volatile
        var failing = false

        val failedWrites = AtomicInteger()

        override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? {
            asked += digest
            return delegate.read(scope, digest, majority)
        }

        override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean {
            if (failing) {
                failedWrites.incrementAndGet()
                error("The reservation store is down.")
            }
            return delegate.replace(scope, digest, before, after).also { if (it && after == null) freed += digest }
        }
    }

    private val clock = MutableClock()
    private val reservations = InMemoryReservationStore()
    private val store = RecordingStore(reservations)
    private val log = InMemoryEventLog(partitions = 2)
    private val lost = CopyOnWriteArrayList<String>()
    private val hookFailures = CopyOnWriteArrayList<CommandHookFailed>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            when (event) {
                is ObservedEvent.ReservationLost -> lost += event.context
                is CommandHookFailed -> hookFailures += event
                else -> Unit
            }
        }
    }

    /** A node that dies after each commit: the subscription alone settles the keys. */
    private val kernel = kernelOn(CrashingAfterAppend(reservations))
    private val confirming =
        ReservationSubscription("shop", KeyReservations(store, log, clock::millis, TTL), observer)
    private val ledger = InMemoryFailureLedger()
    private val sequence = AtomicInteger()
    private val runtimes = CopyOnWriteArrayList<SubscriptionRuntime>()

    private fun kernelOn(store: ReservationStore) = Kernel(
        log,
        clock = clock::millis,
        reservations = store,
        observer = observer,
        options = KernelOptions(reservationTtl = TTL),
    )

    private fun runtime(
        checkpoints: CheckpointStore = InMemoryCheckpointStore(),
        failures: FailureLedger = ledger,
    ) = SubscriptionRuntime(
        testGroup("shop"),
        log,
        checkpoints,
        failures,
        listOf(confirming.subscription),
        testOptions(),
    ).also { runtimes += it }

    private fun user(id: String): AggregateRef = model.type.ref("t", id)

    private suspend fun execute(id: String, body: Any): CommandOutcome {
        val n = sequence.incrementAndGet()
        return kernel.execute(model, Command("c-$n", "r-$n", user(id), body))
    }

    private suspend fun register(id: String, name: String): CommandOutcome = execute(id, Register(name))

    private suspend fun row(name: String) = reservations.row(SCOPE, name)

    private suspend fun confirmedBy(name: String, id: String): Boolean =
        reservations.confirmedBy(SCOPE, name, user(id))

    private suspend fun parkedReason(id: String): String? =
        ledger.parked(SubscriptionId("shop", SystemSubscriptions.RESERVATION), user(id))?.reason

    /** Waits until the subscription of [checkpoints] is past every entry of the log. */
    private suspend fun caughtUp(checkpoints: CheckpointStore) = eventually {
        val reached = checkpoints.list(testGroup("shop")).associate { it.partition to it.position }
        (0..1).all { partition -> log.head(partition).let { it == null || it == reached[partition] } }
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        runtimes.forEach { it.stop() }
    }

    @Test
    fun `is the reservation subscription of the context`() {
        confirming.subscription.name.assert().isEqualTo("wow.reservation")
        confirming.subscription.filter.context.assert().isEqualTo("shop")
        confirming.subscription.filter.aggregates.assert().isEmpty()
        confirming.subscription.kind.assert().isEqualTo(FunctionKind.SYSTEM)
    }

    @Test
    fun `a committed entry's pending keys are confirmed, so they outlive the pending expiry`(): Unit = runBlocking {
        runtime().start(setOf(0, 1))
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        execute("u-1", Rename("ahoo-wang")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        eventually { confirmedBy("ahoo", "u-1") }

        clock.advance(TTL * 2)
        confirmedBy("ahoo", "u-1").assert().isTrue()
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        // Only the entry that reserved asked the store; the rename and the rejection carried no keys.
        store.asked.toList().assert().containsExactly(digestOf("ahoo"))
    }

    /**
     * Waits until the subscription has handled every entry of [id] so far: it commits one more, reserving a key of
     * its own, and waits for the subscription to confirm it, which it does after the entries before it.
     */
    private suspend fun handledUpTo(id: String) {
        val sentinel = "$id-sentinel-${sequence.get()}"
        register(id, sentinel).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        eventually { confirmedBy(sentinel, id) }
    }

    @Test
    fun `a rejection that commits events confirms none of its keys, so another aggregate takes the key`(): Unit =
        runBlocking {
            runtime().start(setOf(0, 1))
            // An existing user: a creation's rejection commits no events.
            register("u-1", "first").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            val refused = execute("u-1", Claim("ahoo")) as CommandOutcome.Committed
            refused.rejection!!.code.assert().isEqualTo("shop.user.refused")
            // The kernel gave its hold up at once, and the subscription confirms nothing for the refused decision.
            handledUpTo("u-1")
            row("ahoo")!!.conf.assert().isNull()
            store.asked.assert().doesNotContain(digestOf("ahoo")).contains(digestOf("first"))
            clock.advance(TTL)
            register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            eventually { confirmedBy("ahoo", "u-2") }
        }

    @Test
    fun `a rejection that commits events releases none of the keys its decision released`(): Unit = runBlocking {
        runtime().start(setOf(0, 1))
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        eventually { confirmedBy("ahoo", "u-1") }
        (execute("u-1", Drop("not now")) as CommandOutcome.Committed).rejection.assert().isNotNull()
        handledUpTo("u-1")
        // The refused decision's release is not applied: the user keeps its name.
        confirmedBy("ahoo", "u-1").assert().isTrue()
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
    }

    @Test
    fun `a crash between the append and the confirmation is recovered from the log`(): Unit = runBlocking {
        // The node commits and crashes before confirming: the key is left pending, and expires.
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        row("ahoo")!!.conf.assert().isNull()
        clock.advance(TTL * 2)
        row("ahoo")!!.isLive(clock.millis()).assert().isFalse()

        // The partition's next owner reads the entry from its checkpoint and confirms the key, expired or not.
        runtime().start(setOf(0, 1))
        eventually { confirmedBy("ahoo", "u-1") }
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
    }

    @Test
    fun `a replay confirms again harmlessly and never takes a key back`(): Unit = runBlocking {
        register("u-1", "ahoo")
        register("u-3", "kept")
        val first = runtime()
        first.start(setOf(0, 1))
        eventually { confirmedBy("ahoo", "u-1") && confirmedBy("kept", "u-3") }
        first.stop()
        // u-1 moved to another key, and u-2 holds its first now.
        val live = kernelOn(reservations)
        listOf("u-1" to Move("moved"), "u-2" to Register("ahoo")).forEach { (id, body) ->
            live.execute(model, Command("live-$id", "live-$id", user(id), body))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }

        // A new checkpoint replays every entry from the beginning.
        val replaying = InMemoryCheckpointStore()
        runtime(replaying).start(setOf(0, 1))
        caughtUp(replaying)
        confirmedBy("ahoo", "u-2").assert().isTrue()
        confirmedBy("kept", "u-3").assert().isTrue()
        parkedReason("u-1").assert().isNull()
        lost.assert().isEmpty()
    }

    @Test
    fun `replaying an old rename never frees the key a later entry took again`(): Unit = runBlocking {
        // The kernel released after each append: u-1 holds ahoo again, by its third entry.
        val live = kernelOn(reservations)
        listOf(Register("ahoo"), Move("bob"), Move("ahoo")).forEachIndexed { n, body ->
            live.execute(model, Command("live-$n", "live-$n", user("u-1"), body))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }

        // A subscription far behind replays the entries: the second's release of ahoo is an older fact's.
        runtime().start(setOf(0, 1))
        eventually { confirmedBy("ahoo", "u-1") }
        row("ahoo")!!.conf!!.version.assert().isEqualTo(3)
        store.freed.assert().isEmpty()
        row("bob").assert().isNull()
        lost.assert().isEmpty()
    }

    @Test
    fun `replaying a release whose fast path failed never frees the key a later entry re-reserved`(): Unit =
        runBlocking {
            // The second entry's release of ahoo failed after its append; the third re-reserved ahoo, still held.
            var failed = false
            val releaseFails = object : ReservationStore by reservations {
                override suspend fun replace(
                    scope: ReservationScope,
                    digest: String,
                    before: String?,
                    after: String?,
                ): Boolean {
                    if (digest == digestOf("ahoo") && after == null && !failed) {
                        failed = true
                        throw IOException("The reservation store is down for one release.")
                    }
                    return reservations.replace(scope, digest, before, after)
                }
            }
            val live = kernelOn(releaseFails)
            listOf(Register("ahoo"), Move("bob"), Move("ahoo")).forEachIndexed { n, body ->
                live.execute(model, Command("live-$n", "live-$n", user("u-1"), body))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            failed.assert().isTrue()

            // The subscription catches up through all three entries, the failed release included.
            runtime().start(setOf(0, 1))
            eventually { row("ahoo")?.conf?.version == 3 }
            confirmedBy("ahoo", "u-1").assert().isTrue()
            row("bob").assert().isNull()
            register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        }

    @Test
    fun `a committed key whose pending reservation expired before the subscription reached it is refused to others`():
        Unit = runBlocking {
        // The node commits and crashes before confirming; the subscription is parked or behind (#8436).
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        clock.advance(TTL * 2)
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)

        runtime().start(setOf(0, 1))
        eventually { confirmedBy("ahoo", "u-1") }
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        lost.toList().assert().isEmpty()
    }

    /** Gives [name] to [thief], as no rule of Wow does: the hold the entry of its owner names is gone. */
    private suspend fun stolen(name: String, thief: String) {
        val stolen = ReservationRow.first(holdOf(user(thief)).until(clock.millis() + TTL.inWholeMilliseconds))
        reservations.replace(SCOPE, digestOf(name), row(name)!!.text, stolen).assert().isTrue()
    }

    @Test
    fun `a committed key another aggregate holds stays with it, and parks the aggregate that lost it at once`(): Unit =
        runBlocking {
            register("u-1", SECRET)
            stolen(SECRET, "someone-else")

            LoggedEvents.of<ReservationSubscription>().use { logged ->
                runtime().start(setOf(0, 1))
                eventually { parkedReason("u-1") != null }
                row(SECRET)!!.holds.single().owner.assert().isEqualTo(user("someone-else"))
                // Observed and logged once: no retry gets the key back.
                lost.toList().assert().containsExactly("shop")
                // The error log names the scope's namespace and owners, never the reserved key (#8125).
                val message = logged.messages.single { "lost its key" in it }
                message.assert().contains(NAMES, "u-1", "someone-else")
                    .doesNotContain(SECRET).doesNotContain(digestOf(SECRET))
            }
            parkedReason("u-1").assert()
                .contains(NAMES, "u-1", "someone-else")
                .contains("release it from the former then retry", "reserve it for the former again then skip")
                .doesNotContain(SECRET).doesNotContain(digestOf(SECRET))
        }

    /** A key a commit lost keeps no other of its entry unsettled, so nobody else waits on it. */
    @Test
    fun `an entry that lost one key has its other keys confirmed and released all the same`(): Unit = runBlocking {
        register("u-1", "old")
        execute("u-1", RegisterBoth("lost", "kept")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        reservations.replace(SCOPE, digestOf("lost"), row("lost")!!.text, null).assert().isTrue()
        runtime().start(setOf(0, 1))
        eventually { parkedReason("u-1") != null }
        confirmedBy("kept", "u-1").assert().isTrue()
        row("old").assert().isNull()
        // A key nobody holds is not taken back: someone may have been told it is free.
        row("lost").assert().isNull()
        parkedReason("u-1").assert().contains("but no aggregate holds it")
    }

    @Test
    fun `an aggregate that lost a key goes on once it released the key, and its entry is retried`(): Unit = runBlocking {
        val runtime = runtime()
        register("u-1", "ahoo")
        stolen("ahoo", "u-2")
        runtime.start(setOf(0, 1))
        eventually { parkedReason("u-1") != null }
        runtime.retry(SystemSubscriptions.RESERVATION, user("u-1")).assert().isEqualTo(RetryOutcome.PARKED)

        execute("u-1", Move("another")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        runtime.retry(SystemSubscriptions.RESERVATION, user("u-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
        parkedReason("u-1").assert().isNull()
        eventually { confirmedBy("another", "u-1") }
        row("ahoo")!!.holds.single().owner.assert().isEqualTo(user("u-2"))
    }

    @Test
    fun `an aggregate that lost a key goes on once it reserved the freed key again, and its entry is skipped`(): Unit =
        runBlocking {
            val runtime = runtime()
            register("u-1", "ahoo")
            stolen("ahoo", "u-2")
            runtime.start(setOf(0, 1))
            eventually { parkedReason("u-1") != null }

            // The other gives it up, and the aggregate takes it by a command of its own.
            reservations.replace(SCOPE, digestOf("ahoo"), row("ahoo")!!.text, null).assert().isTrue()
            execute("u-1", Respell("ahoo", releaseFirst = true)).assert()
                .isInstanceOf(CommandOutcome.Committed::class.java)
            runtime.skip(SystemSubscriptions.RESERVATION, user("u-1")).assert().isTrue()
            // The skip passes over the entry of that command too, whose key its aggregate has by the log all the same.
            clock.advance(TTL * 2)
            kernelOn(reservations).execute(model, Command("c-taker", "r-taker", user("u-2"), Register("ahoo")))
                .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            row("ahoo")!!.conf.assert().isEqualTo(ReservationRow.Conf(user("u-1"), 2))
        }

    @Test
    fun `a failing store parks the aggregate, and retrying it confirms from the entries' streams`(): Unit =
        runBlocking {
            store.failing = true
            val runtime = runtime()
            runtime.start(setOf(0, 1))
            register("u-1", "ahoo")
            eventually { parkedReason("u-1") != null }
            row("ahoo")!!.conf.assert().isNull()
            store.failedWrites.get().assert().isGreaterThan(0)
            hookFailures.assert().isEmpty()

            store.failing = false
            runtime.retry(SystemSubscriptions.RESERVATION, user("u-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            confirmedBy("ahoo", "u-1").assert().isTrue()
            parkedReason("u-1").assert().isNull()
            hookFailures.assert().isEmpty()
        }

    @Test
    fun `a release lost to a crash after the append is applied from the log`(): Unit = runBlocking {
        register("u-1", "old")
        // The node commits the move and crashes before releasing: the old key is still held.
        execute("u-1", Move("new")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        row("old")!!.holds.single().owner.assert().isEqualTo(user("u-1"))

        runtime().start(setOf(0, 1))
        eventually { row("old") == null && confirmedBy("new", "u-1") }
        store.freed.toList().assert().containsExactly(digestOf("old"))
        register("u-2", "old").assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    /** [held]: whether the aggregate has the key in the end, which it had [before] or first takes in the decision. */
    private data class OneKey(val before: Boolean, val releaseFirst: Boolean, val held: Boolean)

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a key held before a decision reserves and releases it stays held, one the decision took first is given up`(
        crashing: Boolean,
    ): Unit = runBlocking {
        // Crashing, the node leaves every key as its decision left it, and the subscription alone settles them;
        // otherwise the kernel gives up what it does as well, before or after it.
        val node = if (crashing) kernel else kernelOn(reservations)
        runtime().start(setOf(0, 1))
        listOf(
            OneKey(before = true, releaseFirst = false, held = true),
            OneKey(before = true, releaseFirst = true, held = true),
            OneKey(before = false, releaseFirst = false, held = false),
            OneKey(before = false, releaseFirst = true, held = true),
        ).forEachIndexed { n, row ->
            val (id, key) = "u-$n" to "ahoo-$n"
            listOf(Register(if (row.before) key else "first-$n"), Respell("Ahoo-$n", row.releaseFirst)).forEach {
                node.execute(model, Command("$id-$it", "$id-$it", user(id), it))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            handledUpTo(id)
            // A key given up is free once its reservation expired, at the latest; a kept one never is.
            clock.advance(TTL * 2)
            register("other-$n", key).assert().describedAs("$row").isInstanceOf(
                if (row.held) CommandOutcome.Rejected::class.java else CommandOutcome.Committed::class.java,
            )
            // The entry names no key as released that its decision reserved as well.
            log.read(user(id)).toList().flatMap { it.keyChanges?.released.orEmpty() }.map { it.digest }
                .assert().describedAs("$row").doesNotContain(digestOf(key))
        }
    }

    @Test
    fun `a replayed release never frees a key another aggregate holds since`(): Unit = runBlocking {
        register("u-1", "old")
        execute("u-1", Move("new"))
        val first = runtime()
        first.start(setOf(0, 1))
        eventually { row("old") == null }
        first.stop()
        register("u-2", "old").assert().isInstanceOf(CommandOutcome.Committed::class.java)

        val replaying = InMemoryCheckpointStore()
        runtime(replaying).start(setOf(0, 1))
        caughtUp(replaying)
        confirmedBy("old", "u-2").assert().isTrue()
        confirmedBy("new", "u-1").assert().isTrue()
    }

    private companion object {
        const val NAMES = "user.name"
        const val SECRET = "secret-ahoo@example.com"
        val SCOPE = ReservationScope(AggregateType("shop", "user"), "t", NAMES)
        val TTL = 1.seconds

        /** The digest a user's [name] is reserved by. */
        fun digestOf(name: String): String = SCOPE.digestOf(name)
    }
}
