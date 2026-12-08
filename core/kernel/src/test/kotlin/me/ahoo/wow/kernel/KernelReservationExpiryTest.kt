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
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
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
 * confirmed it; a key is another owner's only once the attempts that held it are known not to have committed it.
 */
class KernelReservationExpiryTest {
    data class Register(val name: String)
    data class Registered(val name: String)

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
     * The log, with one-shot gates: the next append commits ([commits]) or not, and is answered unknown either way;
     * and the read that would settle it fails, so the outcome stays unknown, as after a lost reply.
     */
    private class UnknownAppends(private val delegate: EventLog) : EventLog by delegate {
        var next: Boolean? = null
        private var failNextRead = false

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val commits = next ?: return delegate.append(stream, transport)
            next = null
            if (commits) {
                delegate.append(stream, transport).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
            failNextRead = true
            return AppendOutcome.Unknown(IOException("The reply was lost."))
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            if (failNextRead) {
                failNextRead = false
                flow { throw IOException("The store did not answer.") }
            } else {
                delegate.readEntries(ref, fromVersion, toVersion)
            }
    }

    /** The kernel's view of the store: its confirmations never happen, as when the node crashed after the append. */
    private class CrashBeforeConfirm(private val delegate: ReservationStore) : ReservationStore by delegate {
        var crashing = true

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

    @Test
    fun `a key whose fact committed but was never confirmed stays the fact's after its pending reservation expired`() =
        runTest {
            register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            expire()
            find("ahoo").assert().isNull()
            crashing.crashing = false

            (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.taken")
            find("ahoo").assert().isEqualTo(Reservation(SCOPE, "ahoo", user("u-1"), null, version = 1))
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

            (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.taken")
            find("ahoo").assert().isEqualTo(Reservation(SCOPE, "ahoo", user("u-1"), null, version = 1))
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
    fun `a key whose holder's request committed without it is another owner's once it expired`() = runTest {
        crashing.crashing = false
        register("u-1", "bob", request = "r-x").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // An earlier attempt of the same request reserved the key, and was decided again without it.
        reservations.reserve(SCOPE, "ahoo", user("u-1"), Holds.of("r-x"), TTL)
            .assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
        expire()

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo").assert().isEqualTo(Reservation(SCOPE, "ahoo", user("u-2"), null, version = 1))
    }

    @Test
    fun `a key whose holder committed with it but lost it meanwhile is refused and reported lost`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        val thief = Reservation(SCOPE, "ahoo", user("u-3"), clock.now + TTL.inWholeMilliseconds, setOf("h"))
        val raced = object : ReservationStore by reservations {
            override suspend fun confirm(scope: ReservationScope, key: String, owner: AggregateRef, version: Int) =
                ConfirmOutcome.Taken.of(thief)
        }
        val lost = mutableListOf<String>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.ReservationLost) lost += event.context
            }
        }
        val kernel =
            Kernel(log, reservations = raced, observer = observer, options = KernelOptions(reservationTtl = TTL))

        val refused = kernel.execute(model, Command("c-u2", "r-u2", user("u-2"), Register("ahoo")))
        (refused as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.taken")
        lost.assert().containsExactly("test")
    }

    @Test
    fun `a takeover that keeps missing its expired reservation fails as a busy store`() = runTest {
        val expired = Reservation(SCOPE, "ahoo", user("u-1"), clock.now, setOf(Holds.of("r-never")))
        var takeovers = 0
        val missing = object : ReservationStore by reservations {
            override suspend fun reserve(
                scope: ReservationScope,
                key: String,
                owner: AggregateRef,
                hold: String,
                ttl: Duration,
            ): ReserveOutcome = ReserveOutcome.Expired.of(expired)

            override suspend fun takeOver(
                scope: ReservationScope,
                key: String,
                owner: AggregateRef,
                hold: String,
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
    fun `a hold names its request whatever characters the request id holds, and each attempt's hold is its own`() {
        listOf("r-1", " spaced out ", "00000000-0000-0000-0000-000000000000", "中文/x?y#z", "-").forEach { request ->
            Holds.requestOf(Holds.of(request)).assert().isEqualTo(request)
        }
        Holds.of("r-1").assert().isNotEqualTo(Holds.of("r-1"))
    }

    private companion object {
        const val NAMES = "user.name"
        val TTL = 30.seconds
        val SCOPE = ReservationScope(AggregateType("test", "user"), "t", NAMES)
    }
}
