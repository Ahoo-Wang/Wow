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

package me.ahoo.wow.spi.snapshot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The steps of a scan for the pending snapshots along a table's key ([PendingSnapshots.scan]). */
class PendingSnapshotsTest {
    private val type = AggregateType("shop", "order")

    /** Where each step started (the index of the key after which it read, null from the first) and what it asked for. */
    private val steps = mutableListOf<Pair<Int?, Int>>()

    private fun ref(index: Int): AggregateRef = type.ref("tenant", "%06d".format(index))

    private fun tag(index: Int): SnapshotTag = SnapshotTag(1, 0, "fp-$index")

    /** Scans a table of [size] keys, those [pending] says pending, recording the [steps]. */
    private suspend fun scan(
        size: Int,
        limit: Int,
        after: AggregateRef? = null,
        pending: (Int) -> Boolean,
    ): List<Int> = PendingSnapshots.scan(after, limit) { last, keys ->
        val from = last?.id?.toInt()
        steps += from to keys
        val next = (0 until size).drop(from?.plus(1) ?: 0).take(keys)
        next.map { PendingSnapshots.Key(ref(it), if (pending(it)) tag(it) else null) }
    }.map { it.ref.id.toInt() }

    @Test
    fun `a table whose every snapshot is pending takes one step of the page's size`(): Unit = runBlocking {
        scan(10_000, limit = 100) { true }.assert().isEqualTo((0 until 100).toList())
        steps.assert().containsExactly(null to 100)
    }

    @Test
    fun `a step goes on after the last key read, pending or not, until one reads fewer than it asked for`(): Unit =
        runBlocking {
            scan(4_300, limit = 100) { it == 4_299 }.assert().containsExactly(4_299)
            steps.assert().containsExactly(null to 100, 99 to STEP, 2_099 to STEP, 4_099 to STEP)
        }

    @Test
    fun `a table that ends with a step takes one more, which reads nothing`(): Unit = runBlocking {
        scan(100 + STEP, limit = 100) { false }.assert().isEmpty()
        steps.assert().containsExactly(null to 100, 99 to STEP, STEP + 99 to STEP)
    }

    @Test
    fun `a step that finds more than the page still wants gives the first of them alone`(): Unit = runBlocking {
        scan(10_000, limit = 10) { it >= 5 }.assert().isEqualTo((5 until 15).toList())
        steps.assert().containsExactly(null to 10, 9 to STEP)
        // The next page goes on after the last ref given, not after the last key read.
        scan(10_000, limit = 10, after = ref(14)) { it >= 5 }.assert().isEqualTo((15 until 25).toList())
    }

    @Test
    fun `a page larger than a step asks for itself first, then for a step at a time`(): Unit = runBlocking {
        scan(12_000, limit = 5_000) { it % 2 == 0 }.assert().isEqualTo((0 until 10_000 step 2).toList())
        steps.assert().containsExactly(null to 5_000, 4_999 to STEP, 6_999 to STEP, 8_999 to STEP)
    }

    @Test
    fun `the largest page asks for the whole table once`(): Unit = runBlocking {
        scan(50, limit = Int.MAX_VALUE) { true }.assert().hasSize(50)
        steps.assert().containsExactly(null to Int.MAX_VALUE)
    }

    @Test
    fun `a table found removed by a later step lists none of what the steps before found`(): Unit = runBlocking {
        PendingSnapshots.scan(null, 2) { last, keys ->
            steps += last?.id?.toInt() to keys
            if (last == null) {
                listOf(PendingSnapshots.Key(ref(0), tag(0)), PendingSnapshots.Key(ref(1), null))
            } else {
                null
            }
        }.assert().isEmpty()
        steps.assert().containsExactly(null to 2, 1 to STEP)
    }

    @Test
    fun `a page holds at least one ref`() {
        assertThrows<IllegalArgumentException> { runBlocking { scan(1, limit = 0) { true } } }
        steps.assert().isEmpty()
    }

    @Test
    fun `a scan cancelled during a step ends with it, taking no other`(): Unit = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var taken = 0
        val scan = launch(Dispatchers.Default) {
            PendingSnapshots.scan(null, 1) { _, keys ->
                // As a store's step: a dispatcher call, which ends a cancelled caller at its return.
                withContext(Dispatchers.IO) {
                    taken++
                    reading.complete(Unit)
                    runBlocking { release.await() }
                    List(keys) { PendingSnapshots.Key(ref(it), null) }
                }
            }
        }
        reading.await()
        scan.cancel()
        release.complete(Unit)
        scan.cancelAndJoin()
        taken.assert().isEqualTo(1)
    }

    private companion object {
        const val STEP = PendingSnapshots.STEP
    }
}
