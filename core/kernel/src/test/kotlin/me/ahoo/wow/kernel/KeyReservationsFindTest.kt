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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Issue #8490: a committed fact's key stays readable through [KeyReservations.find] while its expired pending
 * reservation waits for the `reservation` subscription; live and absent keys pay no log lookup; expired uncommitted
 * reservations read as absent without voiding their requests.
 */
class KeyReservationsFindTest {
    data class Register(val name: String, val system: Boolean = false)
    data class Rename(val name: String)
    data class Touch(val note: String)
    data class Registered(val name: String)

    class User {
        var name: String? = null
    }

    private val model = aggregate<User>("test", "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            val tenancy = if (body.system) ReservationTenancy.SYSTEM else ReservationTenancy.TENANT
            when {
                reserve(NAMES, body.name, tenancy) -> Decision.events(Registered(body.name))
                else -> Decision.reject("taken", body.name)
            }
        }
        decide<Touch>(Creation.ALLOWED) { _, body -> Decision.events(Registered(body.note)) }
        decideSuspending<Rename> { state, body ->
            if (!reserve(NAMES, body.name)) return@decideSuspending Decision.reject("taken", body.name)
            state.name?.let { release(NAMES, it) }
            Decision.events(Registered(body.name))
        }
        evolve<Registered> { name = it.name }
    }

    private class TestClock : Clock() {
        @Volatile
        var now = 1_700_000_000_000L

        override fun millis(): Long = now

        override fun instant(): Instant = Instant.ofEpochMilli(now)

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private class InstrumentedLog(private val delegate: EventLog) : EventLog by delegate {
        var nextUnknownCommits: Boolean? = null
        var beforeLookup: (suspend () -> Unit)? = null
        var lookups = 0
        var entryReads = 0
        var voids = 0

        /** Answers each stream a lookup finds with changed keys no version wrote. */
        var unreadable = false
        private var failNextRead = false

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            lookups++
            beforeLookup?.also { beforeLookup = null }?.invoke()
            val found = delegate.findByRequestId(ref, requestId)
            return if (unreadable && found is EventStreamRecord) {
                found.copyWith(keyChanges = KeyChanges.ofText("{not-json"))
            } else {
                found
            }
        }

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val commits = nextUnknownCommits ?: return delegate.append(stream, transport)
            nextUnknownCommits = null
            if (commits) {
                delegate.append(stream, transport).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
            failNextRead = true
            return AppendOutcome.Unknown(IOException("The reply was lost."))
        }

        override suspend fun voidRequest(ref: AggregateRef, requestId: String): RequestLookup {
            voids++
            return delegate.voidRequest(ref, requestId)
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            if (failNextRead) {
                failNextRead = false
                flow { throw IOException("The store did not answer.") }
            } else {
                entryReads++
                delegate.readEntries(ref, fromVersion, toVersion)
            }
    }

    private class CrashBeforeConfirm(private val delegate: ReservationStore) : ReservationStore by delegate {
        var crashing = true
        var releasing = true

        override suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): Boolean =
            if (releasing) delegate.release(scope, digest, owner, version) else throw IOException("crashed")

        override suspend fun confirm(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            version: Int,
        ): ConfirmOutcome =
            if (crashing) throw IOException("crashed") else delegate.confirm(scope, digest, owner, version)
    }

    private val clock = TestClock()
    private val store = InMemoryReservationStore(clock)
    private val crashing = CrashBeforeConfirm(store)
    private val log = InstrumentedLog(InMemoryEventLog(partitions = 1))
    private val kernel = Kernel(log, reservations = crashing, options = KernelOptions(reservationTtl = TTL))
    private val keys = KeyReservations(store, log, TTL)
    private var sequence = 0

    private fun user(id: String, tenant: String = "t"): AggregateRef = model.type.ref(tenant, id)

    private suspend fun register(
        id: String,
        name: String,
        system: Boolean = false,
        request: String = "r-${++sequence}",
    ): CommandOutcome = kernel.execute(model, Command("c-$request", request, user(id), Register(name, system)))

    private fun expire() {
        clock.now += TTL.inWholeMilliseconds
    }

    @Test
    fun `absent, live pending and live confirmed keys pay no log lookup`() = runTest {
        keys.find(SCOPE, SCOPE.digestOf("nobody")).assert().isNull()
        log.lookups.assert().isEqualTo(0)

        val pending = (store.reserve(SCOPE, ALICE, user("u-1"), Holds.of("r-1", 1), TTL) as ReserveOutcome.Reserved)
            .reservation
        keys.find(SCOPE, ALICE).assert().isEqualTo(pending)
        log.lookups.assert().isEqualTo(0)

        store.confirm(SCOPE, ALICE, user("u-1"), 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        expire()
        keys.find(SCOPE, ALICE).assert().isEqualTo(Reservation(SCOPE, ALICE, user("u-1"), null, version = 1))
        log.lookups.assert().isEqualTo(0)
    }

    @Test
    fun `an expired pending reservation whose fact committed reads as held and renews until confirmed`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        // Raw store find sees only live rows; KeyReservations.find checks the log and renews for u-1.
        store.find(SCOPE, AHOO).assert().isNull()
        log.lookups = 0

        val found = keys.find(SCOPE, AHOO)
        found!!.owner.assert().isEqualTo(user("u-1"))
        log.lookups.assert().isEqualTo(1)
        // Renewed in the store: subsequent reads within TTL pay no log lookup.
        keys.find(SCOPE, AHOO).assert().isEqualTo(found)
        log.lookups.assert().isEqualTo(1)
        // The reservation subscription catching up confirms it permanently.
        store.confirm(SCOPE, AHOO, user("u-1"), 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        keys.find(SCOPE, AHOO).assert().isEqualTo(Reservation(SCOPE, AHOO, user("u-1"), null, version = 1))
    }

    @Test
    fun `an expired pending reservation whose append returned unknown and committed reads as held`() = runTest {
        log.nextUnknownCommits = true
        register("u-1", "ahoo", request = "r-unknown").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        expire()
        store.find(SCOPE, AHOO).assert().isNull()

        keys.find(SCOPE, AHOO)?.owner.assert().isEqualTo(user("u-1"))
        store.find(SCOPE, AHOO)?.owner.assert().isEqualTo(user("u-1"))
    }

    @Test
    fun `an expired pending reservation whose holds did not commit reads as absent without voiding`() = runTest {
        // Append answered unknown and did not commit.
        log.nextUnknownCommits = false
        register("u-1", "ghost").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        // Request committed another key or no key at all.
        crashing.crashing = false
        register("u-1", "bob", request = "r-other").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        kernel.execute(model, Command("c-t", "r-touch", user("u-1"), Touch("note")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        listOf("r-other", "r-touch").forEach { req ->
            store.reserve(SCOPE, SCOPE.digestOf("wrong-key"), user("u-1"), Holds.of(req, 1), TTL)
        }
        // Request voided.
        store.reserve(SCOPE, SCOPE.digestOf("voided"), user("u-1"), Holds.of("r-voided", 1), TTL)
        log.voidRequest(user("u-1"), "r-voided")
        // Request committed by a different aggregate.
        register("u-9", "shared", request = "r-shared").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        store.release(SCOPE, SCOPE.digestOf("shared"), user("u-9"), ReservationStore.ANY_VERSION).assert().isTrue()
        store.reserve(SCOPE, SCOPE.digestOf("shared"), user("u-1"), Holds.of("r-shared", 1), TTL)
        expire()
        log.voids = 0

        listOf("ghost", "wrong-key", "voided", "shared").forEach { name ->
            keys.find(SCOPE, SCOPE.digestOf(name)).assert().describedAs(name).isNull()
        }
        // A read never voids an uncommitted holder's request.
        log.voids.assert().isEqualTo(0)
        log.findByRequestId(user("u-1"), "r-1").assert().isNull()
    }

    @Test
    fun `a concurrent release during lookup is never resurrected by renewal`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        // The reservation subscription catches up (confirms fact 1 and releases fact 2) during the log lookup.
        log.beforeLookup = {
            store.confirm(SCOPE, AHOO, user("u-1"), 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.release(SCOPE, AHOO, user("u-1"), 2).assert().isTrue()
        }

        keys.find(SCOPE, AHOO).assert().isNull()
        store.lookup(SCOPE, AHOO).assert().isEqualTo(ReservationLookup.Absent)
    }

    @Test
    fun `a concurrent confirmation during lookup returns the confirmed reservation`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        log.beforeLookup = {
            store.confirm(SCOPE, AHOO, user("u-1"), 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        }

        keys.find(SCOPE, AHOO).assert().isEqualTo(Reservation(SCOPE, AHOO, user("u-1"), null, version = 1))
    }

    @Test
    fun `a renewal by find keeps every hold of its owner so a replayed older release leaves a later fact's key`() =
        runTest {
            crashing.releasing = false
            register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            listOf("bob", "ahoo").forEach { name ->
                kernel.execute(model, Command("c-${++sequence}", "r-$sequence", user("u-1"), Rename(name)))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            expire()

            keys.find(SCOPE, AHOO)!!.holds.map { it.attempt.version }.assert().containsExactly(1, 3)
            // The subscription replays fact 1's confirmation and fact 2's release.
            store.confirm(SCOPE, AHOO, user("u-1"), 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.release(SCOPE, AHOO, user("u-1"), 2).assert().isTrue()
            // Fact 3 committed with the key: it is still held for u-1.
            keys.find(SCOPE, AHOO)?.owner.assert().isEqualTo(user("u-1"))
        }

    @Test
    fun `a system-scoped expired pending reservation whose fact committed reads as held`() = runTest {
        register("u-1", "root", system = true).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        store.find(SYSTEM_SCOPE, ROOT).assert().isNull()

        keys.find(SYSTEM_SCOPE, ROOT)?.owner.assert().isEqualTo(user("u-1"))
        store.find(SYSTEM_SCOPE, ROOT)?.owner.assert().isEqualTo(user("u-1"))
    }

    @Test
    fun `a log lookup failure fails closed, and the stream a lookup answers tells its keys with no second read`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()

        log.beforeLookup = { throw IOException("The log did not answer.") }
        runCatching { keys.find(SCOPE, AHOO) }.exceptionOrNull().assert().isInstanceOf(IOException::class.java)

        val lookups = log.lookups
        val entryReads = log.entryReads
        keys.find(SCOPE, AHOO)?.owner.assert().isEqualTo(user("u-1"))
        (log.lookups - lookups).assert().isEqualTo(1)
        (log.entryReads - entryReads).assert().isEqualTo(0)
    }

    @Test
    fun `an expired reservation whose attempt committed keys that cannot be read is given to no one`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        log.unreadable = true
        // Neither answered as free nor taken over, and the holder's request is not voided: it may hold the key.
        runCatching { keys.find(SCOPE, AHOO) }.exceptionOrNull().assert().isInstanceOf(JacksonException::class.java)
        runCatching { keys.reserve(SCOPE, ReservationKey(NAMES, AHOO), user("u-2"), Holds.of("r-taker", 1)) }
            .exceptionOrNull().assert().isInstanceOf(JacksonException::class.java)
        log.voids.assert().isEqualTo(0)

        log.unreadable = false
        keys.find(SCOPE, AHOO)?.owner.assert().isEqualTo(user("u-1"))
    }

    @Test
    fun `a find that keeps losing its renewal race fails as a busy store`() = runTest {
        register("u-1", "ahoo", request = "r-busy").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        val hold = ReservationHold(Holds.of("r-busy", 1), clock.now)
        val expired = Reservation(SCOPE, AHOO, user("u-1"), clock.now, listOf(hold))
        var takeovers = 0
        val racing = object : ReservationStore by store {
            override suspend fun lookup(scope: ReservationScope, digest: String): ReservationLookup =
                ReservationLookup.Expired.of(expired)

            override suspend fun takeOver(
                scope: ReservationScope,
                digest: String,
                owner: AggregateRef,
                attempt: ReservationAttempt,
                ttl: Duration,
                expired: Reservation,
            ): Reservation? = null.also { takeovers++ }
        }

        val failure = runCatching { KeyReservations(racing, log, TTL).find(SCOPE, AHOO) }.exceptionOrNull()
        failure!!.javaClass.assert().isEqualTo(StorageBusyException::class.java)
        takeovers.assert().isEqualTo(8)
    }

    private companion object {
        const val NAMES = "user.name"
        val TTL = 30.seconds
        val TYPE = AggregateType("test", "user")
        val SCOPE = ReservationScope(TYPE, "t", NAMES)
        val AHOO = SCOPE.digestOf("ahoo")
        val ALICE = SCOPE.digestOf("alice")
        val SYSTEM_SCOPE = ReservationScope(TYPE, ReservationScope.SYSTEM_TENANT, NAMES)
        val ROOT = SYSTEM_SCOPE.digestOf("root")
    }
}
