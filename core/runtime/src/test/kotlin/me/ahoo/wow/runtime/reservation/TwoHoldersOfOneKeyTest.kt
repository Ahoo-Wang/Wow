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
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** #10576: `first` gave the key up, `next` committed with it and its node died: nobody else may take it. */
class TwoHoldersOfOneKeyTest {
    data class Register(val name: String)
    data class Registered(val name: String)
    data class Rename(val name: String)
    data class Renamed(val name: String)

    class User {
        var name = ""
    }

    private val model = aggregate<User>("shop", "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            when {
                reserve(NAMES, body.name) -> Decision.events(Registered(body.name))
                else -> Decision.reject("taken", body.name)
            }
        }
        decideSuspending<Rename> { state, body ->
            check(reserve(NAMES, body.name))
            release(NAMES, state.name)
            Decision.events(Renamed(body.name))
        }
        evolve<Registered> { name = it.name }
        evolve<Renamed> { name = it.name }
    }

    private class TestClock : Clock() {
        @Volatile
        var now = 1_700_000_000_000L

        override fun millis(): Long = now
        override fun instant(): Instant = Instant.ofEpochMilli(now)
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }

    /** The store of a node that dies as it commits: it reserved its free keys, and nothing it writes to a row lands. */
    private class Dying(private val delegate: ReservationStore) : ReservationStore by delegate {
        override suspend fun replace(
            scope: ReservationScope,
            digest: String,
            before: String?,
            after: String?,
        ): Boolean =
            before != null || delegate.replace(scope, digest, null, after)
    }

    private val clock = TestClock()
    private val store = InMemoryReservationStore()
    private val log = InMemoryEventLog(partitions = 2)
    private val node = Kernel(log, clock = clock::millis, reservations = store)
    private val dying = Kernel(log, clock = clock::millis, reservations = Dying(store))
    private val sequence = AtomicInteger()
    private val lost = AtomicInteger()
    private val runtimes = CopyOnWriteArrayList<SubscriptionRuntime>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is ObservedEvent.ReservationLost) lost.incrementAndGet()
        }
    }

    private fun runtime() = SubscriptionRuntime(
        testGroup("shop"),
        log,
        InMemoryCheckpointStore(),
        InMemoryFailureLedger(),
        listOf(ReservationSubscription("shop", KeyReservations(store, log, clock::millis), observer).subscription),
        testOptions(),
    ).also { runtimes += it }

    private suspend fun execute(on: Kernel, user: AggregateRef, body: Any): CommandOutcome {
        val n = sequence.incrementAndGet()
        return on.execute(model, Command("c-$n", "r-$n", user, body))
    }

    private fun user(name: String, partition: Int): AggregateRef =
        (1..100).map { model.type.ref("t", "$name-$it") }.first { Partitioner.partitionOf(it, 2) == partition }

    private suspend fun handled(user: AggregateRef) {
        val last = "last-${sequence.get()}"
        execute(dying, user, Rename(last)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        eventually { ReservationRows(store).read(SCOPE, SCOPE.digestOf(last))?.conf != null }
    }

    @AfterEach
    fun stop(): Unit = runBlocking { runtimes.forEach { it.stop() } }

    @ParameterizedTest(name = "the service is down for {0} s")
    @ValueSource(longs = [29, 30])
    fun `a key its committed holder's node died with is refused to others`(down: Long): Unit = runBlocking {
        val (first, next, third) = listOf(user("first", 0), user("next", 1), user("third", 1))
        val before = runtime()
        before.start(setOf(0, 1))
        execute(node, first, Register(KEY))
        execute(node, first, Rename("bob"))
        handled(first)
        before.stop()
        execute(dying, next, Register(KEY)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        clock.now += down * 1_000

        val after = runtime()
        after.start(setOf(0))
        handled(first)
        val taker = execute(node, third, Register(KEY))
        after.startPartition(1)
        handled(next)
        taker.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
    }

    private companion object {
        const val NAMES = "user.name"
        const val KEY = "ahoo"
        val SCOPE = ReservationScope(AggregateType("shop", "user"), "t", NAMES)
    }
}
