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
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** The built-in `reservation` subscription (decision D50): it confirms the keys a committed entry reserved. */
class ReservationSubscriptionTest {
    data class Register(val name: String)
    data class Registered(val name: String)
    data class Rename(val name: String)
    data class Renamed(val name: String)
    data class Move(val name: String)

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

    /** A clock that stands still until a test moves it, so a test decides when a pending reservation expires. */
    private class TestClock : Clock() {
        @Volatile
        var now = 1_700_000_000_000L

        override fun millis(): Long = now

        override fun instant(): Instant = Instant.ofEpochMilli(now)

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    /**
     * The store the subscription confirms through: it records each confirmation asked of it, and throws while
     * [failing] is set.
     */
    private class RecordingStore(private val delegate: ReservationStore) : ReservationStore by delegate {
        val confirms = CopyOnWriteArrayList<Pair<String, AggregateRef>>()
        val releases = CopyOnWriteArrayList<Pair<String, AggregateRef>>()

        /** The keys a release freed, by their digests. */
        val freed = CopyOnWriteArrayList<String>()

        @Volatile
        var failing = false

        override suspend fun confirm(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            version: Int,
        ): ConfirmOutcome {
            confirms += digest to owner
            check(!failing) { "The reservation store is down." }
            return delegate.confirm(scope, digest, owner, version)
        }

        override suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): Boolean {
            releases += digest to owner
            return delegate.release(scope, digest, owner, version).also { if (it) freed += digest }
        }
    }

    /** The kernel's view of the store: its after-append actions never happen, as when the node crashed. */
    private class CrashBeforeConfirm(private val delegate: ReservationStore) : ReservationStore by delegate {
        override suspend fun confirm(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            version: Int,
        ): ConfirmOutcome = ConfirmOutcome.Confirmed

        override suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int) = true
    }

    private val clock = TestClock()
    private val reservations = InMemoryReservationStore(clock)
    private val store = RecordingStore(reservations)
    private val log = InMemoryEventLog(partitions = 2)
    private val kernel = Kernel(
        log,
        reservations = CrashBeforeConfirm(reservations),
        options = KernelOptions(reservationTtl = TTL)
    )
    private val lost = CopyOnWriteArrayList<String>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            when (event) {
                is ObservedEvent.ReservationLost -> lost += event.context
                else -> Unit
            }
        }
    }
    private val confirming = ReservationSubscription("shop", store, observer)
    private val ledger = InMemoryFailureLedger()
    private val sequence = AtomicInteger()
    private val runtimes = CopyOnWriteArrayList<SubscriptionRuntime>()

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

    private suspend fun find(name: String) = reservations.find(SCOPE, digestOf(name))

    private suspend fun confirmedBy(name: String, id: String): Boolean =
        find(name)?.let { it.confirmed && it.owner == user(id) } == true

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

        clock.now += (TTL * 2).inWholeMilliseconds
        confirmedBy("ahoo", "u-1").assert().isTrue()
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        // Only the entry that reserved asked the store; the rename and the rejection carried no keys.
        store.confirms.toList().assert().containsExactly(digestOf("ahoo") to user("u-1"))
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
            find("ahoo").assert().isNull()
            store.confirms.map { it.first }.assert().doesNotContain(digestOf("ahoo")).contains(digestOf("first"))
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
        store.releases.map { it.first }.assert().doesNotContain(digestOf("ahoo"))
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
    }

    @Test
    fun `a crash between the append and the confirmation is recovered from the log`(): Unit = runBlocking {
        // The node commits and crashes before confirming: the key is left pending, and expires.
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo")!!.confirmed.assert().isFalse()
        clock.now += (TTL * 2).inWholeMilliseconds
        find("ahoo").assert().isNull()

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
        // A saga moved the key: u-1 released it and u-2 holds it now.
        reservations.release(SCOPE, SCOPE.digestOf("ahoo"), user("u-1"), ReservationStore.ANY_VERSION).assert().isTrue()
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)

        // A new checkpoint replays every entry from the beginning.
        store.confirms.clear()
        runtime(InMemoryCheckpointStore()).start(setOf(0, 1))
        eventually { store.confirms.size == 3 }
        confirmedBy("ahoo", "u-2").assert().isTrue()
        confirmedBy("kept", "u-3").assert().isTrue()
        ledger.isParked(
            SubscriptionId(model.type.context, SystemSubscriptions.RESERVATION),
            user("u-1")
        ).assert().isFalse()
    }

    @Test
    fun `replaying an old rename never frees the key a later entry confirmed again`(): Unit = runBlocking {
        // The kernel confirmed and released after each append: u-1 holds ahoo again, confirmed by its third entry.
        val live = Kernel(log, reservations = reservations, options = KernelOptions(reservationTtl = TTL))
        listOf(Register("ahoo"), Move("bob"), Move("ahoo")).forEachIndexed { n, body ->
            live.execute(model, Command("live-$n", "live-$n", user("u-1"), body))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        confirmedBy("ahoo", "u-1").assert().isTrue()

        // A subscription far behind replays the entries: the second's release of ahoo is an older fact's.
        runtime().start(setOf(0, 1))
        eventually { store.releases.size == 2 }
        store.freed.toList().assert().isEqualTo(listOf(digestOf("bob")))
        confirmedBy("ahoo", "u-1").assert().isTrue()
        find("bob").assert().isNull()
    }

    @Test
    fun `replaying a release whose fast path failed never frees the key a later entry re-reserved`(): Unit =
        runBlocking {
            // The second entry's release of ahoo failed after its append; the third re-reserved ahoo, still held.
            var failed = false
            val releaseFails = object : ReservationStore by reservations {
                override suspend fun release(
                    scope: ReservationScope,
                    digest: String,
                    owner: AggregateRef,
                    version: Int,
                ): Boolean {
                    if (digest == digestOf("ahoo") && !failed) {
                        failed = true
                        throw IOException("The reservation store is down for one release.")
                    }
                    return reservations.release(scope, digest, owner, version)
                }
            }
            val live = Kernel(log, reservations = releaseFails, options = KernelOptions(reservationTtl = TTL))
            listOf(Register("ahoo"), Move("bob"), Move("ahoo")).forEachIndexed { n, body ->
                live.execute(model, Command("live-$n", "live-$n", user("u-1"), body))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            failed.assert().isTrue()

            // The subscription catches up through all three entries, the failed release included.
            runtime().start(setOf(0, 1))
            eventually { store.releases.size == 2 }
            confirmedBy("ahoo", "u-1").assert().isTrue()
            find("ahoo")?.version.assert().isEqualTo(3)
            find("bob").assert().isNull()
            register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        }

    @Test
    fun `a committed key whose pending reservation expired before the subscription reached it is refused to others`():
        Unit = runBlocking {
        // The node commits and crashes before confirming; the subscription is parked or behind (#8436).
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        clock.now += (TTL * 2).inWholeMilliseconds
        find("ahoo").assert().isNull()
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)

        runtime().start(setOf(0, 1))
        eventually { confirmedBy("ahoo", "u-1") }
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        lost.toList().assert().isEmpty()
    }

    @Test
    fun `a key taken over while its fact's append was in flight stays with whoever took it`(): Unit = runBlocking {
        register("u-1", "secret-ahoo@example.com")
        clock.now += (TTL * 2).inWholeMilliseconds
        // A taker whose lookup ran before the append landed found nothing committed, and took the key over.
        val expired = reservations.reserve(
            SCOPE,
            SCOPE.digestOf("secret-ahoo@example.com"),
            user("someone-else"),
            ReservationAttempt.of("hold", "r-hold", 1),
            TTL
        )
        reservations.takeOver(
            SCOPE,
            SCOPE.digestOf("secret-ahoo@example.com"),
            user("someone-else"),
            ReservationAttempt.of("hold", "r-hold", 1),
            TTL,
            (expired as ReserveOutcome.Expired).by,
        ).assert().isNotNull()

        LoggedEvents.of<ReservationSubscription>().use { logged ->
            runtime().start(setOf(0, 1))
            eventually { lost.isNotEmpty() }
            find("secret-ahoo@example.com")!!.owner.assert().isEqualTo(user("someone-else"))
            lost.toList().assert().isEqualTo(listOf("shop"))
            ledger.isParked(
                SubscriptionId(model.type.context, SystemSubscriptions.RESERVATION),
                user("u-1")
            ).assert().isFalse()
            // The error log names the scope's namespace and owner, never the reserved key value (#8125).
            val message = logged.messages.single { "lost its key" in it }
            message.assert()
                .contains(NAMES)
                .contains("someone-else")
                .doesNotContain("secret-ahoo@example.com")
        }
    }

    @Test
    fun `a failing store parks the aggregate, and retrying it confirms from the entries' streams`(): Unit =
        runBlocking {
            store.failing = true
            val runtime = runtime()
            runtime.start(setOf(0, 1))
            register("u-1", "ahoo")
            eventually {
                ledger.isParked(
                    SubscriptionId(model.type.context, SystemSubscriptions.RESERVATION),
                    user("u-1")
                )
            }
            find("ahoo")!!.confirmed.assert().isFalse()

            store.failing = false
            runtime.retry(SystemSubscriptions.RESERVATION, user("u-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            confirmedBy("ahoo", "u-1").assert().isTrue()
            ledger.isParked(
                SubscriptionId(model.type.context, SystemSubscriptions.RESERVATION),
                user("u-1")
            ).assert().isFalse()
        }

    @Test
    fun `a release lost to a crash after the append is applied from the log`(): Unit = runBlocking {
        register("u-1", "old")
        // The node commits the move and crashes before releasing: the old key is still held.
        execute("u-1", Move("new")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("old")?.owner.assert().isEqualTo(user("u-1"))

        runtime().start(setOf(0, 1))
        eventually { find("old") == null && confirmedBy("new", "u-1") }
        store.releases.toList().assert().containsExactly(digestOf("old") to user("u-1"))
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
        // otherwise the kernel's fast path does as well, before or after it.
        val crashed = object : ReservationStore by CrashBeforeConfirm(reservations) {
            override suspend fun abandon(
                scope: ReservationScope,
                digest: String,
                owner: AggregateRef,
                attempt: ReservationAttempt,
            ): Boolean = true
        }
        val node = Kernel(
            log,
            reservations = if (crashing) crashed else reservations,
            options = KernelOptions(reservationTtl = TTL),
        )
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
            clock.now += (TTL * 2).inWholeMilliseconds
            register("other-$n", key).assert().describedAs("$row").isInstanceOf(
                if (row.held) CommandOutcome.Rejected::class.java else CommandOutcome.Committed::class.java,
            )
            // The entry names no key as released that its decision reserved as well.
            store.releases.map { it.first }.assert().describedAs("$row").doesNotContain(digestOf(key))
        }
    }

    @Test
    fun `a replayed release never frees a key another aggregate holds since`(): Unit = runBlocking {
        register("u-1", "old")
        execute("u-1", Move("new"))
        val first = runtime()
        first.start(setOf(0, 1))
        eventually { find("old") == null }
        first.stop()
        register("u-2", "old").assert().isInstanceOf(CommandOutcome.Committed::class.java)

        store.releases.clear()
        store.confirms.clear()
        runtime(InMemoryCheckpointStore()).start(setOf(0, 1))
        eventually { store.releases.isNotEmpty() && store.confirms.size == 3 }
        confirmedBy("old", "u-2").assert().isTrue()
        confirmedBy("new", "u-1").assert().isTrue()
    }

    private companion object {
        const val NAMES = "user.name"
        val SCOPE = ReservationScope(AggregateType("shop", "user"), "t", NAMES)
        val TTL = 1.seconds

        /** The digest a user's [name] is reserved by. */
        fun digestOf(name: String): String = SCOPE.digestOf(name)
    }
}
