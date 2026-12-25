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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.subscribe.SystemSubscriptions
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
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/** #10328: a key released since is not lost; a true loss parks the aggregate without leaking the key value. */
class ReservationLossParkingTest {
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

    @Test
    fun `a key A released before B took it reports no loss and parks nothing when the subscription starts`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val store = InMemoryReservationStore()
            val kernel = Kernel(log, reservations = store)
            val a = model.type.ref("t", "user-a")
            val b = model.type.ref("t", "user-b")
            kernel.execute(model, Command("c-1", "r-1", a, Register(SECRET_KEY)))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            kernel.execute(model, Command("c-2", "r-2", a, Rename("bob")))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            kernel.execute(model, Command("c-3", "r-3", b, Register(SECRET_KEY)))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)

            val losses = AtomicInteger()
            val ledger = InMemoryFailureLedger()
            val checkpoints = InMemoryCheckpointStore()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is ObservedEvent.ReservationLost) losses.incrementAndGet()
                }
            }
            val runtime = SubscriptionRuntime(
                testGroup("shop"),
                log,
                checkpoints,
                ledger,
                listOf(ReservationSubscription("shop", KeyReservations(store, log), observer).subscription),
                testOptions(),
            )
            try {
                runtime.start(setOf(0))
                val head = log.head(0)!!
                eventually { checkpoints.list(testGroup("shop")).singleOrNull()?.position == head }
                losses.get().assert().isEqualTo(0)
                ledger.parked(SUBSCRIPTION_ID, a).assert().isNull()
                ledger.parked(SUBSCRIPTION_ID, b).assert().isNull()
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `two committed facts of one key park the later aggregate without leaking the key value`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val store = InMemoryReservationStore()
        val kernel = Kernel(log, reservations = store)
        val first = model.type.ref("t", "user-1")
        val second = model.type.ref("t", "user-2")
        kernel.execute(model, Command("c-1", "r-1", first, Register(SECRET_KEY)))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // Simulate a second committed fact with the same key (e.g. two-fault loss).
        val otherStore = InMemoryReservationStore()
        Kernel(log, reservations = otherStore).execute(model, Command("c-2", "r-2", second, Register(SECRET_KEY)))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)

        val losses = AtomicInteger()
        val ledger = InMemoryFailureLedger()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.ReservationLost) losses.incrementAndGet()
            }
        }
        val runtime = SubscriptionRuntime(
            testGroup("shop"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(ReservationSubscription("shop", KeyReservations(store, log), observer).subscription),
            testOptions(),
        )
        try {
            runtime.start(setOf(0))
            eventually { ledger.parked(SUBSCRIPTION_ID, second) != null }
            val parked = ledger.parked(SUBSCRIPTION_ID, second)!!
            val digest = ReservationScope.of(model.type, "t", NAMES).digestOf(SECRET_KEY)
            parked.reason.assert().doesNotContain(SECRET_KEY).doesNotContain(digest)
                .contains(NAMES).contains("user-1").contains("user-2").contains("release")
            losses.get().assert().isEqualTo(1)
        } finally {
            runtime.stop()
        }
    }

    private companion object {
        const val NAMES = "user.name"
        const val SECRET_KEY = "alice@secret.example"
        val SUBSCRIPTION_ID = SubscriptionId.of("shop", SystemSubscriptions.RESERVATION)
    }
}
