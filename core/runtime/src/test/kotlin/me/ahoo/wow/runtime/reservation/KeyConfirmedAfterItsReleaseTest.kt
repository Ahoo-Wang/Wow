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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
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
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * #10577: the `reservation` subscription of a node that lost its partition still confirms a user's first commit, and that
 * write takes long: another node decides the user's next command and settles both commits meanwhile.
 */
class KeyConfirmedAfterItsReleaseTest {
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

    private val store = InMemoryReservationStore()
    private val asked = CompletableDeferred<Unit>()
    private val lands = CompletableDeferred<Unit>()

    private val log = InMemoryEventLog(partitions = 1)
    private val node = Kernel(log, reservations = store)
    private val slow = object : ReservationStore by store {
        override suspend fun replace(
            scope: ReservationScope,
            digest: String,
            before: String?,
            after: String?,
        ): Boolean {
            asked.complete(Unit)
            lands.await()
            return store.replace(scope, digest, before, after)
        }
    }
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()
    private val sequence = AtomicInteger()
    private val runtimes = CopyOnWriteArrayList<SubscriptionRuntime>()

    private suspend fun started(
        on: ReservationStore = store,
        checkpoints: InMemoryCheckpointStore = this.checkpoints,
    ) = SubscriptionRuntime(
        testGroup("shop"),
        log,
        checkpoints,
        ledger,
        listOf(ReservationSubscription("shop", KeyReservations(on, log)).subscription),
        testOptions(),
    ).also {
        runtimes += it
        it.start(setOf(0))
    }

    private suspend fun execute(id: String, body: Any): CommandOutcome {
        val n = sequence.incrementAndGet()
        return node.execute(model, Command("c-$n", "r-$n", model.type.ref("t", id), body))
    }

    private suspend fun handled(checkpoints: InMemoryCheckpointStore = this.checkpoints) {
        val last = "last-${sequence.get()}"
        execute("u-1", Rename(last)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        val head = log.head(0)!!
        eventually { checkpoints.list(testGroup("shop")).singleOrNull()?.position == head }
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        lands.complete(Unit)
        runtimes.forEach { it.stop() }
    }

    @ParameterizedTest(name = "late: {0}")
    @ValueSource(booleans = [false, true])
    fun `a key its holder released is free, however late its first commit is confirmed`(late: Boolean): Unit =
        runBlocking {
            val itsOwn = InMemoryCheckpointStore()
            val leaving = started(slow, itsOwn)
            execute("u-1", Register(KEY)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            asked.await()
            if (!late) {
                lands.complete(Unit)
                eventually { ReservationRows(store).read(SCOPE, SCOPE.digestOf(KEY))?.conf != null }
            }
            val runtime = started()
            execute("u-1", Rename("bob")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            handled()
            lands.complete(Unit)
            handled(itsOwn)
            leaving.stop()
            runtime.stop()
            started()
            handled()
            execute("u-2", Register(KEY)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            ledger.parked(SubscriptionId.of("shop", SystemSubscriptions.RESERVATION), model.type.ref("t", "u-1"))
                .assert().isNull()
        }

    private companion object {
        const val NAMES = "user.name"
        const val KEY = "ahoo"
        val SCOPE = ReservationScope(AggregateType("shop", "user"), "t", NAMES)
    }
}
