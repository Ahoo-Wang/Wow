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

package me.ahoo.wow.runtime.schedule

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import org.junit.jupiter.api.Test

/**
 * [JobExecutionGate] serializes the runs of an `@OnSchedule` job instance on a node: a regular tick's and a manual
 * run's. An instance is one per tenant for a `TENANT` job, so what the gate keeps per instance is what it keeps per
 * tenant that ever ran there: once no run holds an instance and none waits for it, the gate has nothing to serialize
 * and keeps no lock for it.
 */
class JobExecutionGateGrowthTest {
    private val scheduleType = AggregateType("shop", "schedule")

    private fun instance(n: Int): AggregateRef = scheduleType.ref("tenant-$n", "daily")

    /** How many job instances the gate keeps a lock for: the size of its private table. */
    private fun JobExecutionGate.locksHeld(): Int {
        val table = JobExecutionGate::class.java.getDeclaredField("locks")
        table.isAccessible = true
        return (table.get(this) as Map<*, *>).size
    }

    @Test
    fun `the gate keeps no lock for a job instance once its runs ended`(): Unit = runBlocking {
        val gate = JobExecutionGate()
        val instances = 1_000
        repeat(instances) { n ->
            gate.withLock(instance(n)) {}
            gate.tryWithLock(instance(n)) {}
        }
        gate.locksHeld().assert().isEqualTo(0)
    }

    @Test
    fun `a run that waits for an instance is serialized with the holder after the holder ended`(): Unit = runBlocking {
        val gate = JobExecutionGate()
        val ref = instance(1)
        val holderEntered = CompletableDeferred<Unit>()
        val holderRelease = CompletableDeferred<Unit>()
        val holder = async {
            gate.withLock(ref) {
                holderEntered.complete(Unit)
                holderRelease.await()
            }
        }
        holderEntered.await()
        gate.tryWithLock(ref) {}.assert().isNull()

        // A second run takes its share of the instance's lock and waits for the holder.
        val waiterEntered = CompletableDeferred<Unit>()
        val waiterRelease = CompletableDeferred<Unit>()
        val waiter = async {
            gate.withLock(ref) {
                waiterEntered.complete(Unit)
                waiterRelease.await()
            }
        }
        yield()
        // The waiter has run up to its lock: it waits there, it does not run beside the holder.
        waiterEntered.isCompleted.assert().isEqualTo(false)
        gate.locksHeld().assert().isEqualTo(1)

        // The holder ends. The waiter still runs under the same lock: a third run is answered in progress.
        holderRelease.complete(Unit)
        holder.await()
        waiterEntered.await()
        gate.tryWithLock(ref) {}.assert().isNull()
        gate.locksHeld().assert().isEqualTo(1)

        waiterRelease.complete(Unit)
        waiter.await()
        gate.locksHeld().assert().isEqualTo(0)
    }

    @Test
    fun `failing runs and cancelled waiters leave no lock behind`(): Unit = runBlocking {
        val gate = JobExecutionGate()
        val failedRef = instance(2)
        assertThrownBy<IllegalStateException> {
            runBlocking {
                gate.withLock(failedRef) { error("boom") }
            }
        }
        assertThrownBy<IllegalStateException> {
            runBlocking {
                gate.tryWithLock(failedRef) { error("boom") }
            }
        }
        gate.locksHeld().assert().isEqualTo(0)

        val cancelledRef = instance(3)
        val holderEntered = CompletableDeferred<Unit>()
        val holderRelease = CompletableDeferred<Unit>()
        val holder = launch {
            gate.withLock(cancelledRef) {
                holderEntered.complete(Unit)
                holderRelease.await()
            }
        }
        holderEntered.await()
        val waiter = launch {
            gate.withLock(cancelledRef) {}
        }
        yield()
        waiter.cancelAndJoin()
        gate.locksHeld().assert().isEqualTo(1)

        holderRelease.complete(Unit)
        holder.join()
        gate.locksHeld().assert().isEqualTo(0)
    }
}
