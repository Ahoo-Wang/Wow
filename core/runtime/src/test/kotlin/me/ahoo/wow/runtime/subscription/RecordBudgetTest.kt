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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/**
 * The bytes the records of a sink subscription may hold ([RecordBudget], #10807): the slot an attempt reserves before
 * it builds a record, the weight that takes its place, and who is let in as they are given back. One thread runs each
 * of these but the last, coroutines in start order, so every step is certain.
 */
class RecordBudgetTest {
    /** Four slots of 100 bytes. */
    private val budget = RecordBudget(slots = 4) { 400 }

    /** A stop that never comes. */
    private val never = CompletableDeferred<Unit>()

    /** Starts to enter at once, waiting its turn before this returns when there is no room. */
    private fun CoroutineScope.entering(stop: Deferred<Unit> = never): Deferred<RecordBudget.Grant?> =
        async(start = CoroutineStart.UNDISPATCHED) { budget.enter(stop) }

    private fun entered(): RecordBudget.Grant = checkNotNull(budget.tryEnter()) { "There is no room." }

    /** A run that holds the whole budget with records no heavier than a slot, so a slot stays what it was. */
    private fun whole(): RecordBudget.Grant = entered().also { run ->
        repeat(3) {
            run.built(100)
            run.next().assert().isTrue()
        }
        run.built(100)
    }

    @Test
    fun `an attempt reserves a slot, holds its record's weight in its place, and gives back all it holds`() {
        val grant = entered()
        budget.heldBytes.assert().isEqualTo(100)
        grant.bytes.assert().isEqualTo(0)
        grant.built(30)
        budget.heldBytes.assert().isEqualTo(30)
        grant.bytes.assert().isEqualTo(30)
        // The run's next record: a slot beside what is built, then its weight, the two together.
        grant.next().assert().isTrue()
        budget.heldBytes.assert().isEqualTo(130)
        grant.built(50)
        budget.heldBytes.assert().isEqualTo(80)
        grant.bytes.assert().isEqualTo(80)
        grant.close()
        budget.heldBytes.assert().isEqualTo(0)
    }

    @Test
    fun `no more records are built at once than there are slots, whatever they come to weigh`(): Unit = runBlocking {
        val grants = List(4) { entered() }
        budget.tryEnter().assert().isNull()
        budget.heldBytes.assert().isEqualTo(400)
        // Every one outweighs its slot, so the limit is passed by what they outweigh it, and nobody enters.
        grants.forEach { it.built(150) }
        budget.heldBytes.assert().isEqualTo(600)
        val waiting = entering()
        // Two gone leaves 300, room for a slot as it was but not for a record as heavy as these; three leave it.
        grants[0].close()
        grants[1].close()
        budget.waiters.assert().isEqualTo(1)
        grants[2].close()
        budget.waiters.assert().isEqualTo(0)
        budget.heldBytes.assert().isEqualTo(300)
        waiting.await()!!.close()
        grants.forEach { it.close() }
        budget.heldBytes.assert().isEqualTo(0)
    }

    @Test
    fun `records heavier than a slot pass the limit in the first round alone, and none does after it`(): Unit =
        runBlocking {
            // No weight is known yet: every slot is taken, by records that hold half as much again.
            val first = List(4) { entered() }
            val waiting = List(8) { entering() }
            first.forEach { it.built(150) }
            budget.heldBytes.assert().isEqualTo(600)
            first.forEach { it.close() }
            waiting.chunked(2).forEachIndexed { index, round ->
                // Two at a time, all there is room for: what is reserved for a record is what it weighs.
                budget.waiters.assert().isEqualTo(6 - 2 * index)
                budget.heldBytes.assert().isEqualTo(300)
                val grants = round.awaitAll()
                grants.forEach { it!!.built(150) }
                budget.heldBytes.assert().isEqualTo(300)
                grants.forEach { it!!.close() }
            }
            budget.heldBytes.assert().isEqualTo(0)
        }

    @Test
    fun `light records after a heavy one make the slots smaller again, which lets in the attempts that wait`(): Unit =
        runBlocking {
            entered().use { it.built(10_000) }
            // The heaviest took the whole budget, so the next is taken to: one at a time.
            val light = entered()
            budget.heldBytes.assert().isEqualTo(400)
            val waiting = List(2) { entering() }
            budget.waiters.assert().isEqualTo(2)
            // An eighth of the 360 it is lighter comes off the slot: 355 fit beside its 40, though nobody left.
            light.built(40)
            budget.waiters.assert().isEqualTo(1)
            budget.heldBytes.assert().isEqualTo(40 + 355)
            val second = waiting[0].await()!!
            second.built(40)
            budget.waiters.assert().isEqualTo(0)
            budget.heldBytes.assert().isEqualTo(80 + 315)
            val third = waiting[1].await()!!
            listOf(light, second, third).forEach { it.close() }
            // Some twenty light ones, and as many are built at once as before the heavy one.
            repeat(20) { entered().use { it.built(40) } }
            val grants = List(4) { entered() }
            budget.tryEnter().assert().isNull()
            grants.forEach { it.close() }
            budget.heldBytes.assert().isEqualTo(0)
        }

    @Test
    fun `an entry without a record tells nothing of what the next one weighs`() {
        entered().use { it.built(150) }
        repeat(20) { entered().use { it.built(0) } }
        entered().use { budget.heldBytes.assert().isEqualTo(150) }
        budget.heldBytes.assert().isEqualTo(0)
    }

    @Test
    fun `records being built are no pressure, those built that leave no room for one more are, and it is told`(): Unit =
        runBlocking {
            val told = AtomicInteger()
            budget.onPressure { told.incrementAndGet() }
            val grants = List(4) { entered() }
            val waiting = entering()
            // Every slot is taken and an attempt waits, and next to nothing is built: a write would give nothing back.
            grants[0].built(10)
            budget.waiters.assert().isEqualTo(1)
            budget.pressured.assert().isFalse()
            told.get().assert().isEqualTo(0)
            // A heavy one leaves no room for another like it, and is told of as an attempt waits.
            grants[1].built(290)
            budget.pressured.assert().isTrue()
            told.get().assert().isEqualTo(1)
            // So is each attempt that comes to wait.
            val later = entering()
            told.get().assert().isEqualTo(2)
            grants[1].close()
            budget.pressured.assert().isFalse()
            grants.forEach { it.close() }
            listOf(waiting, later).forEach { it.await()!!.close() }
            budget.heldBytes.assert().isEqualTo(0)
            // Nobody waits: the records may stay for more to join them, though none fits.
            entered().use {
                it.built(400)
                budget.pressured.assert().isTrue()
            }
            told.get().assert().isEqualTo(2)
        }

    @Test
    fun `attempts waiting for room are let in first come, first served, as many as there is room for`(): Unit =
        runBlocking {
            val holding = whole()
            val order = CopyOnWriteArrayList<Int>()
            val waiting = List(6) { index ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    budget.enter(never).also { order += index }
                }
            }
            budget.waiters.assert().isEqualTo(6)
            holding.close()
            // Handed over as it was given back: nobody coming now finds the room those let in were given.
            budget.heldBytes.assert().isEqualTo(400)
            budget.waiters.assert().isEqualTo(2)
            budget.tryEnter().assert().isNull()
            val first = waiting.take(4).awaitAll()
            order.assert().containsExactly(0, 1, 2, 3)
            // A record lighter than its slot makes room before its attempt ends.
            first[2]!!.built(0)
            waiting[4].await()
            order.assert().containsExactly(0, 1, 2, 3, 4)
            first.forEach { it!!.close() }
            waiting.awaitAll().forEach { it!!.close() }
            order.assert().containsExactly(0, 1, 2, 3, 4, 5)
            budget.heldBytes.assert().isEqualTo(0)
            budget.waiters.assert().isEqualTo(0)
        }

    @Test
    fun `an attempt whose record outweighs the whole budget goes through, alone`(): Unit = runBlocking {
        val huge = entered().also { it.built(10_000) }
        budget.tryEnter().assert().isNull()
        val waiting = entering()
        huge.next().assert().isFalse()
        huge.close()
        waiting.await()!!.close()
        budget.heldBytes.assert().isEqualTo(0)
    }

    @Test
    fun `a budget of no bytes lets one attempt through at a time, and one of no slot is refused`(): Unit = runBlocking {
        listOf(0L, -1L, 1L).forEach { limit ->
            val least = RecordBudget { limit }
            least.limit.assert().isEqualTo(1)
            val grant = checkNotNull(least.tryEnter())
            least.tryEnter().assert().isNull()
            grant.built(1_024)
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { least.enter(never) }
            grant.close()
            waiting.await()!!.close()
            least.heldBytes.assert().isEqualTo(0)
        }
        assertThrows<IllegalArgumentException> { RecordBudget(slots = 0) { 400 } }
            .message.assert().contains("at least one slot")
    }

    @Test
    fun `the limit is read anew, so what a budget lets in follows it`() {
        val share = AtomicLong(1_600)
        val sharing = RecordBudget { share.get() }
        sharing.tryEnter()!!.close()
        val grant = checkNotNull(sharing.tryEnter())
        sharing.heldBytes.assert().isEqualTo(100)
        // Another sink takes half: a slot is half as large from now on, the one reserved given back as it was.
        share.set(800)
        sharing.limit.assert().isEqualTo(800)
        val second = checkNotNull(sharing.tryEnter())
        sharing.heldBytes.assert().isEqualTo(150)
        grant.close()
        second.close()
        sharing.heldBytes.assert().isEqualTo(0)
    }

    @Test
    fun `a run's next record never waits for room`() {
        val run = entered().also { it.built(100) }
        val others = List(3) { entered().also { it.built(100) } }
        run.next().assert().isFalse()
        // Refused, it holds what it held: its records are written, then given back.
        budget.heldBytes.assert().isEqualTo(400)
        budget.waiters.assert().isEqualTo(0)
        run.bytes.assert().isEqualTo(100)
        others[0].close()
        run.next().assert().isTrue()
        run.close()
        others.forEach { it.close() }
        budget.heldBytes.assert().isEqualTo(0)
    }

    @Test
    fun `closed twice, a grant gives back once, and what it is told after changes nothing`() {
        val grant = entered()
        val other = entered().also { it.built(70) }
        grant.close()
        grant.close()
        budget.heldBytes.assert().isEqualTo(70)
        grant.built(40)
        grant.next().assert().isFalse()
        budget.heldBytes.assert().isEqualTo(70)
        grant.bytes.assert().isEqualTo(0)
        other.close()
        budget.heldBytes.assert().isEqualTo(0)
    }

    @Test
    fun `a stop gives up a wait for room, holding nothing`(): Unit = runBlocking {
        val holding = entered().also { it.built(400) }
        val stop = CompletableDeferred<Unit>()
        val stopping = entering(stop)
        val staying = entering()
        stop.complete(Unit)
        stopping.await().assert().isNull()
        budget.waiters.assert().isEqualTo(1)
        budget.heldBytes.assert().isEqualTo(400)
        holding.close()
        staying.await()!!.close()
        budget.heldBytes.assert().isEqualTo(0)
    }

    @Test
    fun `a cancellation gives up a wait for room, holding nothing`(): Unit = runBlocking {
        val holding = entered().also { it.built(400) }
        val cancelled = entering()
        val staying = entering()
        cancelled.cancelAndJoin()
        budget.waiters.assert().isEqualTo(1)
        budget.heldBytes.assert().isEqualTo(400)
        holding.close()
        staying.await()!!.close()
        budget.heldBytes.assert().isEqualTo(0)
    }

    @Test
    fun `room handed to an attempt that is stopped or cancelled before it goes on is passed to the next`(): Unit =
        runBlocking {
            listOf(true, false).forEach { stops ->
                // One slot holds everything, so the room is one attempt's at a time.
                val single = RecordBudget(slots = 1) { 400 }
                val stop = CompletableDeferred<Unit>()
                val holding = checkNotNull(single.tryEnter())
                val leaving = async(start = CoroutineStart.UNDISPATCHED) { single.enter(stop) }
                val next = async(start = CoroutineStart.UNDISPATCHED) { single.enter(never) }
                // The stop or the cancellation first, then the room, before the attempt that leaves runs again.
                if (stops) stop.complete(Unit) else leaving.cancel()
                holding.close()
                single.waiters.assert().isEqualTo(1)
                single.heldBytes.assert().isEqualTo(400)
                leaving.join()
                single.waiters.assert().isEqualTo(0)
                next.await()!!.close()
                single.heldBytes.assert().isEqualTo(0)
            }
        }

    @Test
    fun `attempts racing for room never hold more than the slots, and give back all of it`(): Unit = runBlocking {
        val inside = AtomicInteger()
        val most = AtomicInteger()
        val done = AtomicInteger()
        // Room lost on the way would leave one waiting for ever: the limit makes that a failure.
        withTimeout(30.seconds) {
            withContext(Dispatchers.Default) { race(inside, most, done) }
        }
        done.get().assert().isEqualTo(RACERS * ROUNDS)
        most.get().assert().isLessThanOrEqualTo(4)
        budget.waiters.assert().isEqualTo(0)
        budget.heldBytes.assert().isEqualTo(0)
    }

    /** Each racer enters round after round, some stopped as they wait, its record lighter or heavier than a slot. */
    private suspend fun race(inside: AtomicInteger, most: AtomicInteger, done: AtomicInteger): Unit =
        coroutineScope {
            repeat(RACERS) { index ->
                launch {
                    repeat(ROUNDS) { round ->
                        val stop = CompletableDeferred<Unit>()
                        val attempt = async {
                            budget.enter(stop)?.use { grant ->
                                most.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
                                yield()
                                inside.decrementAndGet()
                                grant.built(index % WEIGHTS * 60L)
                                grant.next()
                                yield()
                            }
                            done.incrementAndGet()
                        }
                        when ((index + round) % ENDINGS) {
                            0 -> stop.complete(Unit)
                            1 -> yield()
                        }
                        attempt.join()
                    }
                }
            }
        }

    private companion object {
        const val RACERS = 16
        const val ROUNDS = 200
        const val WEIGHTS = 4
        const val ENDINGS = 3
    }
}
