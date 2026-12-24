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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds

/** #10976: a creation retried under another drawn id after 30 s must never lose its committed key. */
class RetriedCreationLosesKeyTest {
    data class Register(val name: String)
    data class Registered(val name: String)

    class User(val id: String) {
        var name: String? = null
    }

    private val model = aggregate<User>("test", "user") {
        initial { User(it.id) }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            when {
                reserve("names", body.name) -> Decision.events(Registered(body.name))
                else -> Decision.reject("taken", body.name)
            }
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

    @Test
    fun `the retry of a slow creation, under the id its attempt drew, frees the key the creation committed`(): Unit =
        runBlocking {
            val clock = TestClock()
            val store = InMemoryReservationStore()
            val memory = InMemoryEventLog(partitions = 1)
            val firstAtAppend = CompletableDeferred<Unit>()
            val retryAtAppend = CompletableDeferred<Unit>()
            val firstDone = CompletableDeferred<Unit>()
            val log = object : EventLog by memory {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                    if (stream.ref.id == "u-1") {
                        firstAtAppend.complete(Unit)
                        retryAtAppend.await()
                    }
                    if (stream.ref.id == "u-2") {
                        retryAtAppend.complete(Unit)
                        firstDone.await()
                    }
                    return memory.append(stream, transport)
                }
            }
            val options = KernelOptions(reservationTtl = 30.seconds)
            val kernel = Kernel(log, clock = clock::millis, reservations = store, options = options)
            fun user(id: String): AggregateRef = model.type.ref("t", id)
            suspend fun register(id: String, request: String) =
                kernel.execute(model, Command("c-$request-$id", request, user(id), Register("ahoo"), assigned = true))

            val scope = ReservationScope.of(model.type, "t", "names")

            val first = async { register("u-1", "r-1") }
            firstAtAppend.await()
            clock.now += 30_000
            val retry = async { register("u-2", "r-1") }
            first.await()
            // What the subscription does for the commit of u-1, which is the only one there is.
            val key = ReservationKey(scope.namespace, scope.digestOf("ahoo"))
            memory.read(user("u-1")).toList().forEach { stream ->
                KeyReservations(store, memory, clock::millis)
                    .confirm(scope, key, stream.ref, stream.version, stream.keyChanges!!.hold!!).lost.assert().isFalse()
            }
            firstDone.complete(Unit)
            retry.await()
            register("u-3", "r-2")

            val holders = listOf("u-1", "u-2", "u-3").filter { memory.positionOf(user(it), 1) != null }
            holders.assert().hasSize(1)
        }
}
