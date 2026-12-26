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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Nothing correct depends on an entry's transport: a log that gives every entry back without it (a copy, an import, a
 * store that dropped it) still keeps each key its facts reserved, and still frees each key they released.
 */
class ReservationsWithoutTransportTest {
    data class Register(val name: String)
    data class Registered(val name: String)
    data class Move(val name: String)
    data class Moved(val name: String)

    class User {
        var name: String? = null
    }

    private val model = aggregate<User>("shop", "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            if (reserve(NAMES, body.name)) {
                Decision.events(Registered(body.name))
            } else {
                Decision.reject("taken", body.name)
            }
        }
        decideSuspending<Move> { state, body ->
            if (!reserve(NAMES, body.name)) return@decideSuspending Decision.reject("taken", body.name)
            state.name?.let { release(NAMES, it) }
            Decision.events(Moved(body.name))
        }
        evolve<Registered> { name = it.name }
        evolve<Moved> { name = it.name }
    }

    /** The log, its transports gone: neither an append's entry nor a read's holds one. */
    private class WithoutTransport(private val delegate: EventLog) : EventLog by delegate {
        override fun tail(partition: Int, after: Long?): Flow<LogEntry> = delegate.tail(partition, after).map(::bare)

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            delegate.readEntries(ref, fromVersion, toVersion).map(::bare)

        override suspend fun appendAll(streams: List<Append>) = delegate.appendAll(streams)

        private fun bare(entry: LogEntry): LogEntry = LogEntry.of(entry.position, entry.stream)
    }

    private val clock = MutableClock()
    private val reservations = InMemoryReservationStore()
    private val log = WithoutTransport(InMemoryEventLog(partitions = 2))
    private val kernel = Kernel(
        log,
        clock = clock::millis,
        reservations = CrashingAfterAppend(reservations),
        options = KernelOptions(reservationTtl = TTL),
    )
    private val sequence = AtomicInteger()
    private val runtimes = CopyOnWriteArrayList<SubscriptionRuntime>()

    private fun user(id: String): AggregateRef = model.type.ref("t", id)

    private suspend fun execute(id: String, body: Any): CommandOutcome {
        val n = sequence.incrementAndGet()
        return kernel.execute(model, Command("c-$n", "r-$n", user(id), body))
    }

    private suspend fun committed(id: String, body: Any) {
        execute(id, body).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    private suspend fun refused(id: String, body: Any) {
        val outcome = execute(id, body)
        outcome.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        (outcome as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("shop.user.taken")
    }

    private val keys = KeyReservations(reservations, log, clock::millis, TTL)

    @AfterEach
    fun stop(): Unit = runBlocking {
        runtimes.forEach { it.stop() }
    }

    @Test
    fun `a committed key whose hold expired before its confirmation is refused to another aggregate`(): Unit =
        runBlocking {
            committed("u-1", Register("ahoo"))
            log.readEntries(user("u-1")).toList().map { it.transport }.assert().containsExactly(null)
            clock.advance(TTL * 2)
            reservations.row(SCOPE, "ahoo")!!.isLive(clock.millis()).assert().isFalse()

            refused("u-2", Register("ahoo"))
            val hold = log.read(user("u-1")).toList().single().keyChanges!!.hold!!
            keys.confirm(SCOPE, SCOPE.key("ahoo"), user("u-1"), 1, hold).lost.assert().isFalse()
            reservations.confirmedBy(SCOPE, "ahoo", user("u-1")).assert().isTrue()
        }

    @Test
    fun `the reservation subscription confirms the keys an entry reserved and frees those it released`(): Unit =
        runBlocking {
            committed("u-1", Register("old"))
            committed("u-1", Move("new"))
            clock.advance(TTL * 2)

            SubscriptionRuntime(
                testGroup("shop"),
                log,
                InMemoryCheckpointStore(),
                InMemoryFailureLedger(),
                listOf(ReservationSubscription("shop", keys).subscription),
                testOptions(),
            ).also { runtimes += it }.start(setOf(0, 1))

            eventually {
                reservations.confirmedBy(SCOPE, "new", user("u-1")) && reservations.row(SCOPE, "old") == null
            }
            committed("u-2", Register("old"))
            refused("u-2", Move("new"))
        }

    private companion object {
        const val NAMES = "user.name"
        val SCOPE = ReservationScope(AggregateType("shop", "user"), "t", NAMES)
        val TTL = 1.seconds
    }
}
