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

package me.ahoo.wow.runtime.timer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A manual `@OnSchedule` job run's claim of its job instance's tick timer, renewed while the run lasts
 * ([me.ahoo.wow.runtime.timer.ManualJobClaims.withClaim], #8948), on a clock the test moves and the loops' virtual time: the owner of the
 * partition never sends a slot whose run is still in it; a claim held by another ends the run; a renewal whose answer
 * was lost is taken up again; a schedule cancelled under the run ends the renewals, not the run.
 */
class ManualClaimRenewalTest : TimerRunnerFixtures() {
    /**
     * A store whose next write either fails before it writes ([failing]) or writes and loses its answer ([losing]), and
     * whose next read fails ([unreadable]).
     */
    private inner class Faulty : TimerStore by store {
        val failing = AtomicBoolean()
        val losing = AtomicBoolean()
        val unreadable = AtomicBoolean()

        /** Each write first yields: a write made from a cancelled coroutine that is not shielded fails there. */
        val yielding = AtomicBoolean()
        val settles = AtomicInteger()

        override suspend fun find(owner: AggregateRef, key: String): Timer? {
            check(!unreadable.getAndSet(false)) { "The store cannot be read." }
            return store.find(owner, key)
        }

        override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
            if (yielding.get()) {
                yield()
            }
            settles.incrementAndGet()
            check(!failing.getAndSet(false)) { "The store is down." }
            return store.settle(changes).also { check(!losing.getAndSet(false)) { "The answer is lost." } }
        }
    }

    /** A second of the clock, and a renewal's time of the loops' virtual time. */
    private fun TestScope.step() {
        clock.advance(1.seconds)
        testScheduler.advanceTimeBy(CLAIM / 3 + 10.milliseconds)
        testScheduler.runCurrent()
    }

    private suspend fun claim(runner: TimerRunner): ManualTimerClaim.Held =
        runner.manualJobs.claim(order("o-1"), "tick") as ManualTimerClaim.Held

    @Test
    fun `a renewed claim outlives several claims' time and the owner's loop never sends its slot meanwhile`() =
        runTimerTest {
            store.put(timer("tick", dueIn = (-1).seconds))
            val manual = runner(loop = loop())
            val held = claim(manual)
            val ownerLoop = loop()
            runner(loop = ownerLoop).startPartition(0)
            val gate = CompletableDeferred<Unit>()
            val run = async { runCatching { manual.manualJobs.withClaim(held) { gate.await() } } }
            // Six seconds of the clock in the run: three claims' time.
            repeat(6) { step() }
            advanceRounds(3, ownerLoop)
            fired.assert().isEmpty()
            status("tick").status.assert().isEqualTo(TimerStatus.FIRING)
            (status("tick").dueAt > clock.millis()).assert().isTrue()
            gate.complete(Unit)
            run.await().isSuccess.assert().isTrue()
            manual.manualJobs.release(held, advance = false, realNow = clock.millis()).assert().isTrue()
            status("tick").status.assert().isEqualTo(TimerStatus.PENDING)
            awaitUntil { status("tick").status == TimerStatus.FIRED }
            fired.assert().containsExactly(timer("tick").id)
        }

    @Test
    fun `a claim found held by another ends the run where it stands, and its release writes nothing`() =
        runTimerTest {
            store.put(timer("tick", dueIn = (-1).seconds))
            val manual = runner(loop = loop())
            val held = claim(manual)
            val gate = CompletableDeferred<Unit>()
            val cancelled = AtomicBoolean()
            val run = async {
                runCatching {
                    manual.manualJobs.withClaim(held) {
                        try {
                            gate.await()
                        } catch (stopped: CancellationException) {
                            cancelled.set(true)
                            throw stopped
                        }
                    }
                }
            }
            testScheduler.runCurrent()
            // The owner of the partition claimed it after a lapse (the run's node paused for longer than the claim).
            val current = status("tick")
            val other = current.copyWith(dueAt = clock.millis() + 10_000)
            store.settle(listOf(TimerChange(current, other))).single().assert().isTrue()
            step()
            run.await().exceptionOrNull().assert().isInstanceOf(ManualClaimLostException::class.java)
            cancelled.get().assert().isTrue()
            manual.manualJobs.release(held, advance = false, realNow = clock.millis()).assert().isFalse()
            status("tick").dueAt.assert().isEqualTo(other.dueAt)
            status("tick").status.assert().isEqualTo(TimerStatus.FIRING)
        }

    @Test
    fun `a renewal whose answer was lost is taken up by the next one, and the release writes from it`() =
        runTimerTest {
            store.put(timer("tick", dueIn = (-1).seconds))
            val faulty = Faulty()
            val manual = runner(timers = faulty, loop = loop())
            val held = claim(manual)
            val gate = CompletableDeferred<Unit>()
            val run = async { runCatching { manual.manualJobs.withClaim(held) { gate.await() } } }
            faulty.losing.set(true)
            step()
            // Written, its answer lost: the run goes on.
            status("tick").dueAt.assert().isEqualTo(clock.millis() + CLAIM.inWholeMilliseconds)
            step()
            // Renewed from the row it wrote, found by a read after the write from the confirmed row did not take.
            status("tick").dueAt.assert().isEqualTo(clock.millis() + CLAIM.inWholeMilliseconds)
            faulty.losing.set(true)
            step()
            gate.complete(Unit)
            run.await().isSuccess.assert().isTrue()
            manual.manualJobs.release(held, advance = false, realNow = clock.millis()).assert().isTrue()
            status("tick").status.assert().isEqualTo(TimerStatus.PENDING)
        }

    @Test
    fun `a renewal the store fails ends nothing, and the next one renews the claim`() = runTimerTest {
        store.put(timer("tick", dueIn = (-1).seconds))
        val faulty = Faulty()
        val manual = runner(timers = faulty, loop = loop())
        val held = claim(manual)
        val gate = CompletableDeferred<Unit>()
        val run = async { runCatching { manual.manualJobs.withClaim(held) { gate.await() } } }
        val claimedUntil = status("tick").dueAt
        faulty.failing.set(true)
        step()
        status("tick").dueAt.assert().isEqualTo(claimedUntil)
        run.isActive.assert().isTrue()
        step()
        status("tick").dueAt.assert().isEqualTo(clock.millis() + CLAIM.inWholeMilliseconds)
        gate.complete(Unit)
        run.await().isSuccess.assert().isTrue()
    }

    @Test
    fun `a schedule cancelled under the run ends the renewals, not the run, and is not revived`() = runTimerTest {
        store.put(timer("tick", dueIn = (-1).seconds))
        val faulty = Faulty()
        val manual = runner(timers = faulty, loop = loop())
        val held = claim(manual)
        val gate = CompletableDeferred<Unit>()
        val run = async { runCatching { manual.manualJobs.withClaim(held) { gate.await() } } }
        store.cancel(order("o-1"), "tick", status("tick").version).assert().isTrue()
        step()
        val writes = faulty.settles.get()
        step()
        step()
        faulty.settles.get().assert().isEqualTo(writes)
        run.isActive.assert().isTrue()
        gate.complete(Unit)
        run.await().isSuccess.assert().isTrue()
        manual.manualJobs.release(held, advance = false, realNow = clock.millis()).assert().isTrue()
        status("tick").status.assert().isEqualTo(TimerStatus.CANCELLED)
    }

    @Test
    fun `a refused renewal whose read fails ends nothing, and the next one finds the claim lost`() = runTimerTest {
        store.put(timer("tick", dueIn = (-1).seconds))
        val faulty = Faulty()
        val manual = runner(timers = faulty, loop = loop())
        val held = claim(manual)
        val gate = CompletableDeferred<Unit>()
        val run = async { runCatching { manual.manualJobs.withClaim(held) { gate.await() } } }
        testScheduler.runCurrent()
        val current = status("tick")
        store.settle(listOf(TimerChange(current, current.copyWith(dueAt = clock.millis() + 10_000)))).single()
            .assert().isTrue()
        faulty.unreadable.set(true)
        step()
        // Refused, and the read that would tell why failed: nothing is known, so nothing ends.
        run.isActive.assert().isTrue()
        step()
        run.await().exceptionOrNull().assert().isInstanceOf(ManualClaimLostException::class.java)
    }

    @Test
    fun `a schedule replaced under the run by a new version ends the renewals and is left to the new version`() =
        runTimerTest {
            store.put(timer("tick", dueIn = (-1).seconds))
            val faulty = Faulty()
            val manual = runner(timers = faulty, loop = loop())
            val held = claim(manual)
            val gate = CompletableDeferred<Unit>()
            val run = async { runCatching { manual.manualJobs.withClaim(held) { gate.await() } } }
            val first = timer("tick")
            val replaced = Timer(
                id = first.id.replace("@1", "@2"),
                owner = first.owner,
                key = first.key,
                version = 2,
                partition = first.partition,
                rule = first.rule,
                dueAt = first.dueAt,
                target = first.target,
                commandType = first.commandType,
                body = first.body,
                sourceRequestId = "req-1",
                sourceAppendId = "append-1",
            )
            store.put(replaced).assert().isTrue()
            step()
            val writes = faulty.settles.get()
            step()
            faulty.settles.get().assert().isEqualTo(writes)
            run.isActive.assert().isTrue()
            gate.complete(Unit)
            run.await().isSuccess.assert().isTrue()
            manual.manualJobs.release(held, advance = false, realNow = clock.millis()).assert().isTrue()
            status("tick").id.assert().isEqualTo(replaced.id)
            status("tick").status.assert().isEqualTo(TimerStatus.PENDING)
        }

    @Test
    fun `a claim the owner put back while its slot was not due is taken again by the run, which goes on`() =
        runTimerTest {
            store.put(timer("tick", dueIn = 2.hours))
            val slotDueAt = status("tick").slotDueAt
            val manual = runner(loop = loop())
            val held = claim(manual)
            val gate = CompletableDeferred<Unit>()
            val run = async { runCatching { manual.manualJobs.withClaim(held) { gate.await() } } }
            val ownerLoop = loop()
            runner(loop = ownerLoop).startPartition(0)
            // The run's node paused past its claim, with no renewal: the owner puts the slot back, not due.
            clock.advance(CLAIM + 1.milliseconds)
            advanceRounds(4, ownerLoop)
            status("tick").status.assert().isEqualTo(TimerStatus.PENDING)
            step()
            run.isActive.assert().isTrue()
            status("tick").status.assert().isEqualTo(TimerStatus.FIRING)
            status("tick").dueAt.assert().isEqualTo(clock.millis() + CLAIM.inWholeMilliseconds)
            gate.complete(Unit)
            run.await().isSuccess.assert().isTrue()
            manual.manualJobs.release(held, advance = false, realNow = clock.millis()).assert().isTrue()
            status("tick").status.assert().isEqualTo(TimerStatus.PENDING)
            status("tick").dueAt.assert().isEqualTo(slotDueAt)
            fired.assert().isEmpty()
        }

    @Test
    fun `a run cancelled while it holds its claim still gives the claim back`() = runTimerTest {
        store.put(timer("tick", dueIn = (-1).seconds))
        val faulty = Faulty()
        val manual = runner(timers = faulty, loop = loop())
        val held = claim(manual)
        val gate = CompletableDeferred<Unit>()
        // As ScheduleOps runs it: the release in the run's finally.
        val run = launch {
            try {
                manual.manualJobs.withClaim(held) { gate.await() }
            } finally {
                manual.manualJobs.release(held, advance = false, realNow = clock.millis())
            }
        }
        testScheduler.runCurrent()
        faulty.yielding.set(true)
        run.cancelAndJoin()
        status("tick").status.assert().isEqualTo(TimerStatus.PENDING)
    }

    /** The store's calls a runner makes, by kind. */
    private inner class Counting : TimerStore by store {
        val dues = AtomicInteger()
        val settles = AtomicInteger()
        val finds = AtomicInteger()

        override suspend fun due(partitions: Set<Int>, until: Long, perPartition: Int) =
            store.due(partitions, until, perPartition).also { dues.incrementAndGet() }

        override suspend fun settle(changes: List<TimerChange>): List<Boolean> =
            store.settle(changes).also { settles.incrementAndGet() }

        override suspend fun find(owner: AggregateRef, key: String): Timer? =
            store.find(owner, key).also { finds.incrementAndGet() }
    }

    @Test
    fun `a lapsed claim of a slot not due adds no read to a round, and is put back by one write`() = runTimerTest {
        // #8971 on the loop's path: every round reads the store once, with such a timer or without; the timer itself
        // costs one conditional write, where a send would have taken a claim's write and an outcome's.
        store.put(timer("later", dueIn = 2.hours))
        val counting = Counting()
        val ownerLoop = loop()
        runner(timers = counting, loop = ownerLoop).startPartition(0)
        advanceRounds(2, ownerLoop)

        fun counts() = listOf(
            ownerLoop.rounds,
            counting.dues.get().toLong(),
            counting.settles.get().toLong(),
            counting.finds.get().toLong()
        )
        val before = counts()
        advanceRounds(5, ownerLoop)
        val without = counts().zip(before) { now, then -> now - then }

        store.put(timer("tick", dueIn = 2.hours))
        claim(runner(loop = loop()))
        clock.advance(CLAIM + 1.milliseconds)
        val from = counts()
        advanceRounds(5, ownerLoop)
        val with = counts().zip(from) { now, then -> now - then }

        // Rounds, reads, writes, finds.
        without.assert().containsExactly(5L, 5L, 0L, 0L)
        with.assert().containsExactly(5L, 5L, 1L, 0L)
        fired.assert().isEmpty()
        status("tick").status.assert().isEqualTo(TimerStatus.PENDING)
        status("tick").attempts.assert().isEqualTo(0)
    }

    @Test
    fun `a store error from the release write does not escape and leaves the claim for the loop to recover (#9414)`() =
        runTimerTest {
            store.put(timer("tick", dueIn = 2.hours))
            val slotDueAt = status("tick").slotDueAt
            val releaseDown = AtomicBoolean()
            val downAtRelease = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (changes.single().loaded.status == TimerStatus.FIRING && releaseDown.getAndSet(false)) {
                        throw StorageUnavailableException("The timer store is unavailable; retry later.")
                    }
                    return store.settle(changes)
                }
            }
            val ownerLoop = loop()
            val manual = runner(timers = downAtRelease, loop = ownerLoop)
            manual.startPartition(0)
            val held = claim(manual)
            releaseDown.set(true)
            manual.manualJobs.release(held, advance = false, realNow = clock.millis()).assert().isTrue()
            status("tick").status.assert().isEqualTo(TimerStatus.FIRING)

            // Local sending reservation was cleared in finally, so once the claim lapses the owner loop puts it back.
            clock.advance(CLAIM + 1.milliseconds)
            advanceRounds(4, ownerLoop)
            status("tick").status.assert().isEqualTo(TimerStatus.PENDING)
            status("tick").dueAt.assert().isEqualTo(slotDueAt)
            fired.assert().isEmpty()
        }

    @Test
    fun `a refused release whose store read fails returns true without throwing (#9414)`() = runTimerTest {
        store.put(timer("tick", dueIn = 2.hours))
        val faulty = Faulty()
        val manual = runner(timers = faulty, loop = loop())
        val held = claim(manual)
        val current = status("tick")
        store.settle(listOf(TimerChange(current, current.copyWith(dueAt = clock.millis() + 10_000)))).single()
            .assert().isTrue()
        faulty.unreadable.set(true)
        manual.manualJobs.release(held, advance = false, realNow = clock.millis()).assert().isTrue()
        status("tick").status.assert().isEqualTo(TimerStatus.FIRING)
    }

    @Test
    fun `a lapsed claim of a slot that comes due as the owner finds it is sent as a due slot`() = runTimerTest {
        // The boundary of the put-back: a slot due at the very time it is found is not put back first.
        store.put(timer("tick", dueIn = CLAIM + 1.milliseconds))
        claim(runner(loop = loop()))
        clock.advance(CLAIM + 1.milliseconds)
        status("tick").slotDueAt.assert().isEqualTo(clock.millis())
        val counting = Counting()
        val ownerLoop = loop()
        runner(timers = counting, loop = ownerLoop).startPartition(0)
        awaitUntil { status("tick").status == TimerStatus.FIRED }
        advanceRounds(3, ownerLoop)
        fired.assert().containsExactly(timer("tick").id)
        // A claim's write and an outcome's, with no put-back before them.
        counting.settles.get().assert().isEqualTo(2)
    }
}
