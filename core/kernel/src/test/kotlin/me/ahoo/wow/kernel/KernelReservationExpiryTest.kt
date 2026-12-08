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

package me.ahoo.wow.kernel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Decision D50, #8436: a committed fact never loses its key because its pending reservation expired before anything
 * confirmed it; a key is another owner's only once the attempts that held it are known not to have committed it, and
 * never will: their requests are voided first (#8491).
 */
class KernelReservationExpiryTest {
    data class Register(val name: String)
    data class Registered(val name: String)

    /** Reserves [name], then refuses: the attempt gives its hold up. */
    data class Claim(val name: String)

    /** Reserves the new name and releases the old one. */
    data class Rename(val name: String)

    /** Commits an event and reserves nothing: its entry carries no transport. */
    data class Touch(val note: String)

    class User(val id: String) {
        var name: String? = null
    }

    private val model = aggregate<User>("test", "user") {
        initial { User(it.id) }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            when {
                reserve(NAMES, body.name) -> Decision.events(Registered(body.name))
                else -> Decision.reject("taken", body.name)
            }
        }
        decide<Touch>(Creation.ALLOWED) { _, body -> Decision.events(Registered(body.note)) }
        decideSuspending<Claim> { _, body ->
            reserve(NAMES, body.name)
            Decision.reject("refused", body.name)
        }
        decideSuspending<Rename> { state, body ->
            if (!reserve(NAMES, body.name)) return@decideSuspending Decision.reject("taken", body.name)
            state.name?.let { release(NAMES, it) }
            Decision.events(Registered(body.name))
        }
        evolve<Registered> { name = it.name }
    }

    /** The clock the store judges expiry by: it stands still until a test moves it. */
    private class TestClock : Clock() {
        @Volatile
        var now = 1_700_000_000_000L

        override fun millis(): Long = now

        override fun instant(): Instant = Instant.ofEpochMilli(now)

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    /**
     * The log, with one-shot gates: the next append commits ([next]) or not, and is answered unknown either way, and
     * the read that would settle it fails, so the outcome stays unknown, as after a lost reply; [beforeLookup] runs
     * once in the next request lookup of its aggregate (a holder's, not the command's own request check), before it
     * reads, and [emptyNextRead] makes the next entry read find nothing; [beforeAppend] and [afterAppend] run once
     * around the next append, as while it is in flight, and [beforeVoid] once in the next void, before it writes.
     */
    private class UnknownAppends(private val delegate: EventLog) : EventLog by delegate {
        var next: Boolean? = null
        var beforeAppend: (suspend () -> Unit)? = null
        var afterAppend: (suspend () -> Unit)? = null
        var beforeVoid: (suspend () -> Unit)? = null
        var beforeLookup: Pair<AggregateRef, suspend () -> Unit>? = null
        var emptyNextRead = false
        private var failNextRead = false

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            beforeLookup?.takeIf { it.first == ref }?.also { beforeLookup = null }?.second?.invoke()
            return delegate.findByRequestId(ref, requestId)
        }

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            beforeAppend?.also { beforeAppend = null }?.invoke()
            val commits = next ?: return delegate.append(stream, transport)
                .also { afterAppend?.also { afterAppend = null }?.invoke() }
            next = null
            if (commits) {
                delegate.append(stream, transport).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
            failNextRead = true
            return AppendOutcome.Unknown(IOException("The reply was lost."))
        }

        override suspend fun voidRequest(ref: AggregateRef, requestId: String): RequestLookup {
            beforeVoid?.also { beforeVoid = null }?.invoke()
            return delegate.voidRequest(ref, requestId)
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            if (failNextRead) {
                failNextRead = false
                flow { throw IOException("The store did not answer.") }
            } else if (emptyNextRead) {
                emptyNextRead = false
                emptyFlow()
            } else {
                delegate.readEntries(ref, fromVersion, toVersion)
            }
    }

    /**
     * The kernel's view of the store: its confirmations (and, while [releasing] is false, its releases) never happen,
     * as when the node crashed after the append.
     */
    private class CrashBeforeConfirm(private val delegate: ReservationStore) : ReservationStore by delegate {
        var crashing = true
        var releasing = true

        override suspend fun release(scope: ReservationScope, key: String, owner: AggregateRef, version: Int): Boolean =
            if (releasing) delegate.release(scope, key, owner, version) else throw IOException("crashed")

        override suspend fun confirm(
            scope: ReservationScope,
            key: String,
            owner: AggregateRef,
            version: Int,
        ): ConfirmOutcome = if (crashing) throw IOException("crashed") else delegate.confirm(scope, key, owner, version)
    }

    private val clock = TestClock()
    private val reservations = InMemoryReservationStore(clock)
    private val crashing = CrashBeforeConfirm(reservations)
    private val log = UnknownAppends(InMemoryEventLog(partitions = 1))
    private val kernel = Kernel(log, reservations = crashing, options = KernelOptions(reservationTtl = TTL))
    private var sequence = 0

    private fun user(id: String): AggregateRef = model.type.ref("t", id)

    private suspend fun register(id: String, name: String, request: String = "r-${++sequence}"): CommandOutcome =
        kernel.execute(model, Command("c-$request", request, user(id), Register(name)))

    private suspend fun find(name: String): Reservation? = reservations.find(SCOPE, name)

    private fun expire() {
        clock.now += TTL.inWholeMilliseconds
    }

    /** The key is still [id]'s, and the `reservation` subscription, catching up, confirms it for [id]'s fact 1. */
    private suspend fun keptBy(id: String, name: String) {
        reservations.find(SCOPE, name).assert().isNotNull()
        find(name)?.owner.assert().isEqualTo(user(id))
        reservations.confirm(SCOPE, name, user(id), 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        find(name).assert().isEqualTo(Reservation(SCOPE, name, user(id), null, version = 1))
    }

    private suspend fun refused(id: String, name: String) =
        (register(id, name) as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.taken")

    @Test
    fun `a key whose fact committed but was never confirmed stays the fact's after its pending reservation expired`() =
        runTest {
            register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            expire()
            find("ahoo").assert().isNull()
            crashing.crashing = false

            refused("u-2", "ahoo")
            keptBy("u-1", "ahoo")
        }

    @Test
    fun `a key whose append was answered unknown but committed stays the fact's, its request retried or not`() =
        runTest {
            log.next = true
            register("u-1", "ahoo", request = "r-first").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            expire()
            crashing.crashing = false
            // The caller retries: the request is found committed, and nothing of the retry gives the key up.
            register(
                "u-1",
                "ahoo",
                request = "r-first"
            ).assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)

            refused("u-2", "ahoo")
            keptBy("u-1", "ahoo")
        }

    @Test
    fun `a key whose append was answered unknown and did not commit is another owner's once it expired`() = runTest {
        log.next = false
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.taken")
        expire()

        crashing.crashing = false
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo").assert().isEqualTo(Reservation(SCOPE, "ahoo", user("u-2"), null, version = 1))
    }

    @Test
    fun `a key whose holders' requests committed without it is another owner's once it expired`() = runTest {
        crashing.crashing = false
        register("u-1", "bob", request = "r-x").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        kernel.execute(model, Command("c-y", "r-y", user("u-1"), Touch("note")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // Earlier attempts of the same requests reserved the key, and were decided again without it: one committed
        // another key, the other no key at all.
        listOf("r-x", "r-y").forEach { request ->
            reservations.reserve(SCOPE, "ahoo", user("u-1"), Holds.of(request, 1), TTL)
                .assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
        }
        expire()

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo").assert().isEqualTo(Reservation(SCOPE, "ahoo", user("u-2"), null, version = 1))
    }

    @Test
    fun `a key whose holder's request was voided is another owner's once it expired`() = runTest {
        crashing.crashing = false
        reservations.reserve(SCOPE, "ahoo", user("u-1"), Holds.of("r-voided", 1), TTL)
            .assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
        // A void means the request never commits, so never with the key: the hold keeps nothing.
        log.voidRequest(user("u-1"), "r-voided")
        expire()

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo").assert().isEqualTo(Reservation(SCOPE, "ahoo", user("u-2"), null, version = 1))
    }

    @Test
    fun `a key its committed holder gave up while the taker looked it up is the taker's`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        crashing.crashing = false
        // The reservation subscription reaches the holder's fact and a later rename of it during the lookup.
        log.beforeLookup = user("u-1") to {
            reservations.confirm(SCOPE, "ahoo", user("u-1"), 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            reservations.release(SCOPE, "ahoo", user("u-1"), 2).assert().isTrue()
        }

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo").assert().isEqualTo(Reservation(SCOPE, "ahoo", user("u-2"), null, version = 1))
    }

    @Test
    fun `a key its committed holder reserves again and gives up in a later attempt stays the holder's`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        crashing.crashing = false
        // A later command of the holder reserves the key again, then is refused: it gives up its own hold only.
        val claim = kernel.execute(model, Command("c-claim", "r-claim", user("u-1"), Claim("ahoo")))
        (claim as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.refused")
        refused("u-2", "ahoo")
        expire()
        refused("u-2", "ahoo")
        keptBy("u-1", "ahoo")
    }

    @Test
    fun `any of a reservation's holds that committed with the key keeps it, whichever comes first`() = runTest {
        // An earlier attempt of another request holds the key first, and never commits.
        reservations.reserve(SCOPE, "ahoo", user("u-1"), Holds.of("r-never", 1), TTL)
            .assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo")?.holds?.size.assert().isEqualTo(2)
        expire()
        crashing.crashing = false

        refused("u-2", "ahoo")
        keptBy("u-1", "ahoo")
        // The key went back to its owner, so none of the owner's attempts was voided: they may still commit with it.
        log.findByRequestId(user("u-1"), "r-never").assert().isNull()
    }

    @Test
    fun `an append of the holder in flight past its key's takeover meets the void, and the key stays the taker's`() =
        runTest {
            crashing.crashing = false
            // The holder's append is held past its reservation's time to live; another owner takes the key meanwhile.
            log.beforeAppend = {
                expire()
                register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            listOf("the held append", "a retry of its request").forEach { attempt ->
                val voided = register("u-1", "ahoo", request = "r-held") as CommandOutcome.Rejected
                voided.rejection.code.assert().describedAs(attempt).isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
                find("ahoo").assert().describedAs(attempt)
                    .isEqualTo(Reservation(SCOPE, "ahoo", user("u-2"), null, version = 1))
            }
            log.findByRequestId(user("u-1"), "r-held").assert().isEqualTo(RequestLookup.Voided)
        }

    @Test
    fun `a holder's append that lands between the takeover's lookup and its void keeps the key`() = runTest {
        // The holder's node crashes after its append: nothing but the void's answer keeps the key for its fact.
        val go = CompletableDeferred<Unit>()
        val landed = CompletableDeferred<Unit>()
        // Bounded in virtual time: a takeover that voids nothing never opens the gate, and the row then fails, not hangs.
        log.beforeAppend = { withTimeoutOrNull(TTL) { go.await() } }
        log.afterAppend = { landed.complete(Unit) }
        val holder = async { register("u-1", "ahoo", request = "r-late") }
        runCurrent()
        expire()
        // The takeover's lookup finds nothing committed; the holder's append lands before the void, which finds it.
        log.beforeVoid = {
            go.complete(Unit)
            landed.await()
        }

        refused("u-2", "ahoo")
        holder.await().assert().isInstanceOf(CommandOutcome.Committed::class.java)
        crashing.crashing = false
        keptBy("u-1", "ahoo")
    }

    @Test
    fun `every hold's request is voided before the key is taken, and a void that fails takes nothing`() = runTest {
        crashing.crashing = false
        listOf("r-a", "r-b").forEachIndexed { index, request ->
            reservations.reserve(SCOPE, "ahoo", user("u-1"), Holds.of(request, index + 1), TTL)
                .assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
        }
        expire()
        val expired = find("ahoo")

        log.beforeVoid = { throw IOException("The log did not answer.") }
        runCatching { register("u-2", "ahoo") }.exceptionOrNull().assert().isInstanceOf(IOException::class.java)
        find("ahoo").assert().isEqualTo(expired)

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        listOf("r-a", "r-b").forEach { request ->
            log.findByRequestId(user("u-1"), request).assert().describedAs(request).isEqualTo(RequestLookup.Voided)
        }
    }

    @Test
    fun `a retry of a request under another id takes over its own earlier attempt's key, voiding nothing`() = runTest {
        crashing.crashing = false
        // The first attempt of a creation, under the id its admission aimed, reserved the key and crashed; the retry
        // is aimed another id. Both meet at the request key, so one commits at most.
        reservations.reserve(SCOPE, "ahoo", user("u-1"), Holds.of("r-retried", 1), TTL)
            .assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
        expire()

        register("u-2", "ahoo", request = "r-retried").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo").assert().isEqualTo(Reservation(SCOPE, "ahoo", user("u-2"), null, version = 1))
        (log.findByRequestId(user("u-1"), "r-retried") as EventStreamRecord).ref.assert().isEqualTo(user("u-2"))
    }

    @Test
    fun `a hold of the taker's request id in another tenant is voided, its request key another`() = runTest {
        crashing.crashing = false
        // A system key's scope spans tenants: the holder's request key is in its own tenant.
        val holder = model.type.ref("t-other", "u-1")
        reservations.reserve(SCOPE, "ahoo", holder, Holds.of("r-shared", 1), TTL)
            .assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
        expire()

        register("u-2", "ahoo", request = "r-shared").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        log.findByRequestId(holder, "r-shared").assert().isEqualTo(RequestLookup.Voided)
    }

    @Test
    fun `a holder's request id committed by another aggregate of the type does not keep the holder's key`() = runTest {
        crashing.crashing = false
        register("u-9", "ahoo", request = "r-shared").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        reservations.release(SCOPE, "ahoo", user("u-9"), ReservationStore.ANY_VERSION).assert().isTrue()
        reservations.reserve(SCOPE, "ahoo", user("u-1"), Holds.of("r-shared", 1), TTL)
            .assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
        expire()

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo")?.owner.assert().isEqualTo(user("u-2"))
    }

    @Test
    fun `a lookup that fails, or finds a stream it cannot read, fails the command and leaves the key`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        crashing.crashing = false
        val expired = reservations.reserve(
            SCOPE,
            "ahoo",
            user("u-3"),
            ReservationAttempt.of("h", "r-h", 1),
            TTL
        ) as ReserveOutcome.Expired

        log.beforeLookup = user("u-1") to { throw IOException("The log did not answer.") }
        runCatching { register("u-2", "ahoo") }.exceptionOrNull().assert().isInstanceOf(IOException::class.java)
        log.emptyNextRead = true
        runCatching { register("u-2", "ahoo") }.exceptionOrNull().assert().isNotNull()
        reservations.reserve(
            SCOPE,
            "ahoo",
            user("u-3"),
            ReservationAttempt.of("h", "r-h", 1),
            TTL
        ).assert().isEqualTo(expired)
        refused("u-2", "ahoo")
    }

    @Test
    fun `a renewal keeps every hold of its owner, so a replayed older release leaves a later committed fact's key`() =
        runTest {
            crashing.releasing = false
            // Facts 1 to 3 of u-1 commit, none of their confirmations or releases applied: [h1, h3] hold `ahoo`.
            register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            listOf("bob", "ahoo").forEach { name ->
                kernel.execute(model, Command("c-${++sequence}", "r-$sequence", user("u-1"), Rename(name)))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            find("ahoo")!!.holds.map { it.attempt.version }.assert().containsExactly(1, 3)
            clock.now += TTL.inWholeMilliseconds
            // u-2 finds fact 1 committed with the key: renewed for u-1, fact 3's hold kept beside it.
            (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.taken")
            // The subscription replays fact 1's confirmation and fact 2's release.
            reservations.confirm(SCOPE, "ahoo", user("u-1"), 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            reservations.release(SCOPE, "ahoo", user("u-1"), 2).assert().isTrue()
            // Fact 3 committed with the key: nobody else takes it.
            (register("u-3", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.taken")
            reservations.confirm(SCOPE, "ahoo", user("u-1"), 3).assert().isEqualTo(ConfirmOutcome.Confirmed)
            find("ahoo")!!.owner.assert().isEqualTo(user("u-1"))
        }

    @Test
    fun `a takeover that keeps missing its expired reservation fails as a busy store`() = runTest {
        val hold = ReservationHold(Holds.of("r-never", 2), clock.now)
        val expired = Reservation(SCOPE, "ahoo", user("u-1"), clock.now, listOf(hold))
        var takeovers = 0
        val missing = object : ReservationStore by reservations {
            override suspend fun reserve(
                scope: ReservationScope,
                key: String,
                owner: AggregateRef,
                attempt: ReservationAttempt,
                ttl: Duration,
            ): ReserveOutcome = ReserveOutcome.Expired.of(expired)

            override suspend fun takeOver(
                scope: ReservationScope,
                key: String,
                owner: AggregateRef,
                attempt: ReservationAttempt,
                ttl: Duration,
                expired: Reservation,
            ): Reservation? = null.also { takeovers++ }
        }
        val kernel = Kernel(log, reservations = missing, options = KernelOptions(reservationTtl = TTL))

        val failure = runCatching {
            kernel.execute(model, Command("c-u2", "r-u2", user("u-2"), Register("ahoo")))
        }.exceptionOrNull()
        failure!!.javaClass.assert().isEqualTo(StorageBusyException::class.java)
        takeovers.assert().isEqualTo(8)
    }

    @Test
    fun `each attempt's hold is its own, and names its request and version as fields`() {
        listOf("r-1", " spaced out ", "中文/x?y#z").forEach { request ->
            Holds.of(request, 3).let {
                it.requestId.assert().isEqualTo(request)
                it.version.assert().isEqualTo(3)
            }
        }
        Holds.of("r-1", 1).assert().isNotEqualTo(Holds.of("r-1", 1))
    }

    private companion object {
        const val NAMES = "user.name"
        val TTL = 30.seconds
        val SCOPE = ReservationScope(AggregateType("test", "user"), "t", NAMES)
    }
}
