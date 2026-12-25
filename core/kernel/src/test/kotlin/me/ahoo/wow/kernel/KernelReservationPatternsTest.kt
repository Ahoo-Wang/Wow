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

import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow.Conf
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test

/**
 * How services reserve keys in one decision: trying one candidate after another, several keys at once, or as many as are
 * free. Whatever the decision comes to, its stream names the keys it keeps, and every other is as it was before.
 */
class KernelReservationPatternsTest {
    /** Books [car] into the first of [slots] where both the slot and the car are free. */
    data class Book(val car: String, val slots: List<String>)

    /** Takes every one of [codes] or is refused; releases [drop]. */
    data class Assign(val codes: List<String>, val drop: List<String> = emptyList())

    /** Takes those of [codes] that are free. */
    data class Collect(val codes: List<String>)
    data class Changed(val what: String)

    class Booking

    private val model = aggregate<Booking>("test", "booking") {
        initial { Booking() }
        decideSuspending<Book>(Creation.ALLOWED) { _, body ->
            val booked = body.slots.firstOrNull { slot ->
                reserve(SLOTS, slot) && reserve(CARS, "${body.car}@$slot").also { free ->
                    if (!free) release(SLOTS, slot)
                }
            }
            if (booked == null) Decision.reject("full", body.car) else Decision.events(Changed(booked))
        }
        decideSuspending<Assign>(Creation.ALLOWED) { _, body ->
            for (code in body.codes) {
                if (!reserve(CODES, code)) return@decideSuspending Decision.reject("taken", code)
            }
            body.drop.forEach { release(CODES, it) }
            Decision.events(Changed("assigned"))
        }
        decideSuspending<Collect>(Creation.ALLOWED) { _, body ->
            Decision.events(Changed(body.codes.filter { reserve(CODES, it) }.joinToString()))
        }
        evolve<Changed> { }
    }

    private val reservations = InMemoryReservationStore()
    private val log = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log, reservations = reservations)
    private val keys = TestKeys(reservations, log)
    private var sequence = 0

    private fun booking(id: String) = model.type.ref("t", id)

    private fun scope(namespace: String) = ReservationScope(model.type, "t", namespace)

    private fun key(namespace: String, name: String) = ReservationKey(namespace, scope(namespace).digestOf(name))

    private suspend fun execute(id: String, body: Any): CommandOutcome {
        val n = ++sequence
        return kernel.execute(model, Command("c-$n", "r-$n", booking(id), body))
    }

    private suspend fun committed(id: String, body: Any) =
        execute(id, body).assert().isInstanceOf(CommandOutcome.Committed::class.java)

    private suspend fun changes(id: String): KeyChanges? = log.read(booking(id)).last().keyChanges

    private suspend fun holder(namespace: String, name: String) = keys.holder(scope(namespace), name)?.id

    private suspend fun code(name: String) = keys.row(scope(CODES), name)

    private suspend fun settle(id: String, versions: IntRange = 1..Int.MAX_VALUE) =
        keys.settle(booking(id), versions).assert().isEmpty()

    @Test
    fun `a slot tried and given back because its other key was taken is free for the next, at once`(): Unit = runBlocking {
        committed("b-1", Book("bike", listOf("mon")))
        // Another slot of the same car is taken by hand, the slot itself being free.
        keys.reserve(scope(CARS), "bike@tue", booking("b-0"), "r-0")

        committed("b-2", Book("bike", listOf("mon", "tue", "wed")))
        changes("b-2")!!.reserved.assert().containsExactly(key(SLOTS, "wed"), key(CARS, "bike@wed"))
        changes("b-2")!!.released.assert().isEmpty()
        keys.row(scope(SLOTS), "tue").assert().isNull()
        committed("b-3", Book("car", listOf("tue")))
        listOf("b-1", "b-2", "b-3").forEach { settle(it) }
        listOf("mon" to "b-1", "tue" to "b-3", "wed" to "b-2").forEach { (slot, id) ->
            holder(SLOTS, slot).assert().describedAs(slot).isEqualTo(id)
        }

        // None is free: nothing of the probing is left.
        execute("b-4", Book("bike", listOf("mon", "wed"))).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        holder(CARS, "bike@mon").assert().isEqualTo("b-1")
        holder(CARS, "bike@wed").assert().isEqualTo("b-2")
    }

    @Test
    fun `one decision keeps a confirmed key and one not confirmed yet, takes a new one and releases another`(): Unit =
        runBlocking {
            committed("b-1", Assign(listOf("confirmed", "dropped")))
            settle("b-1")
            committed("b-1", Assign(listOf("unconfirmed")))
            committed("b-1", Assign(listOf("confirmed", "unconfirmed", "new"), drop = listOf("dropped")))

            val changes = changes("b-1")!!
            changes.reserved.assert()
                .containsExactly(key(CODES, "confirmed"), key(CODES, "unconfirmed"), key(CODES, "new"))
            changes.released.assert().containsExactly(key(CODES, "dropped"))
            // Each earlier fact still holds its key while the third's confirmation is on its way.
            code("confirmed")!!.conf.assert().isEqualTo(Conf(booking("b-1"), 1))
            code("unconfirmed")!!.conf.assert().isEqualTo(Conf(booking("b-1"), 2))
            code("new")!!.conf.assert().isNull()
            code("dropped").assert().isNull()

            settle("b-1", 2..3)
            // The first two entries come again, late.
            settle("b-1", 1..2)
            listOf("confirmed", "unconfirmed", "new").forEach { name ->
                code(name)!!.conf.assert().describedAs(name).isEqualTo(Conf(booking("b-1"), 3))
                code(name)!!.holds.assert().describedAs(name).isEmpty()
            }
            code("dropped").assert().isNull()
        }

    @Test
    fun `a decision refused half-way through its keys gives back what it took, and keeps what it had`(): Unit =
        runBlocking {
            committed("b-1", Assign(listOf("mine", "unsettled")))
            committed("b-2", Assign(listOf("theirs")))
            settle("b-2")
            keys.rule.confirm(scope(CODES), key(CODES, "mine"), booking("b-1"), 1, changes("b-1")!!.hold!!)
                .lost.assert().isFalse()

            execute("b-1", Assign(listOf("mine", "unsettled", "free", "theirs", "never")))
                .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            for (own in listOf("mine", "unsettled")) {
                code(own)!!.conf.assert().describedAs(own).isEqualTo(Conf(booking("b-1"), 1))
                code(own)!!.holds.assert().describedAs(own).isEmpty()
            }
            code("free").assert().isNull()
            code("theirs")!!.conf.assert().isEqualTo(Conf(booking("b-2"), 1))
            code("never").assert().isNull()
        }

    @Test
    fun `a decision that goes on without a key it was refused names only those it has`(): Unit = runBlocking {
        committed("b-1", Assign(listOf("taken")))
        committed("b-2", Collect(listOf("free", "taken", "also-free")))
        changes("b-2")!!.reserved.assert().containsExactly(key(CODES, "free"), key(CODES, "also-free"))
        settle("b-2")
        settle("b-1")
        holder(CODES, "taken").assert().isEqualTo("b-1")

        // Refused every one, it commits all the same, and changed no key.
        committed("b-3", Collect(listOf("free", "taken")))
        changes("b-3").assert().isNull()
    }

    private companion object {
        const val SLOTS = "booking.slot"
        const val CARS = "booking.car"
        const val CODES = "booking.code"
    }
}
