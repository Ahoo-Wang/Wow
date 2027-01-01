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

package me.ahoo.wow.kernel.memory

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Test

/** Unit contract for [InMemorySnapshotStore] `retract` and `committedAfter` (L95). */
class InMemorySnapshotRetractTest {
    private val type = AggregateType("shop", "order")
    private val other = AggregateType("shop", "cart")

    private fun record(
        id: String,
        version: Int,
        tenant: String = "t1",
        aggregate: AggregateType = type,
        epoch: Int = 2,
        lastEventTime: Long = 1_000L + version,
        fingerprint: String = "fp-$version",
    ) = SnapshotRecord(
        ref = aggregate.ref(tenant, id),
        version = version,
        schemaFingerprint = fingerprint,
        state = """{"id":"$id","v":$version}""",
        firstEventTime = 1_000L,
        lastEventTime = lastEventTime,
        epoch = epoch,
        appendId = "append-$version",
    )

    @Test
    fun `retract lowers version and keeps row stale at the lower version only when stale tag matches`(): Unit =
        runBlocking {
            val store = InMemorySnapshotStore()
            val ahead = record("a", version = 10, epoch = 2)
            store.save(ahead).assert().isEqualTo(SnapshotSaveOutcome.Written)

            // Unmarked row (before.staleVersion == null) is refused even when tag matches.
            val cleanTag = checkNotNull(store.load(ahead.ref)).tag
            cleanTag.staleVersion.assert().isNull()
            store.rebuilds.retract(ahead.ref, cleanTag, record("a", version = 5, epoch = 2)).assert().isFalse()
            store.rebuilds.retract(ahead.ref, cleanTag, null).assert().isFalse()
            store.load(ahead.ref).assert().isEqualTo(ahead)

            // Mark stale; mismatched tags or non-lower version or lower epoch are refused.
            store.rebuilds.markStale(ahead.ref).assert().isTrue()
            val staleTag = checkNotNull(store.load(ahead.ref)).tag
            staleTag.staleVersion.assert().isEqualTo(10)

            val lower = record("a", version = 5, epoch = 2)
            store.rebuilds.retract(ahead.ref, SnapshotTag(9, 2, ahead.schemaFingerprint, 10), lower).assert().isFalse()
            store.rebuilds.retract(ahead.ref, SnapshotTag(10, 1, ahead.schemaFingerprint, 10), lower).assert().isFalse()
            store.rebuilds.retract(ahead.ref, SnapshotTag(10, 2, "other", 10), lower).assert().isFalse()
            store.rebuilds.retract(ahead.ref, SnapshotTag(10, 2, ahead.schemaFingerprint, 9), lower).assert().isFalse()
            store.rebuilds.retract(ahead.ref, staleTag, record("a", version = 10, epoch = 2)).assert().isFalse()
            store.rebuilds.retract(ahead.ref, staleTag, record("a", version = 11, epoch = 2)).assert().isFalse()
            store.rebuilds.retract(ahead.ref, staleTag, record("a", version = 5, epoch = 1)).assert().isFalse()
            store.load(ahead.ref).assert().isEqualTo(ahead.copyWith(staleVersion = 10))

            // Matching stale tag lowers version and leaves row stale at the lower version so rebuild revisits it.
            store.rebuilds.retract(ahead.ref, staleTag, lower).assert().isTrue()
            store.load(ahead.ref).assert().isEqualTo(lower.copyWith(staleVersion = 5))
            val pending = store.rebuilds.pending(type, epoch = 2, limit = 10).single()
            pending.ref.assert().isEqualTo(ahead.ref)
            pending.tag.assert().isEqualTo(SnapshotTag(5, 2, lower.schemaFingerprint, 5))

            // Second visit confirms via rewrite and clears the stale mark.
            store.rebuilds.rewrite(lower, pending.tag).assert().isTrue()
            store.load(ahead.ref).assert().isEqualTo(lower)
            store.rebuilds.pending(type, epoch = 2, limit = 10).assert().isEmpty()
        }

    @Test
    fun `retract with null snapshot deletes row only when stale tag matches`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val ahead = record("gone", version = 4, epoch = 1)
        store.save(ahead).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.rebuilds.markStale(ahead.ref).assert().isTrue()
        val staleTag = checkNotNull(store.load(ahead.ref)).tag

        // Mismatched tag leaves row intact.
        store.rebuilds.retract(ahead.ref, SnapshotTag(4, 1, "wrong", 4), null).assert().isFalse()
        store.load(ahead.ref).assert().isNotNull()

        // Matching stale tag deletes row; repeating fails.
        store.rebuilds.retract(ahead.ref, staleTag, null).assert().isTrue()
        store.load(ahead.ref).assert().isNull()
        store.rebuilds.pending(type, epoch = 1, limit = 10).assert().isEmpty()
        store.rebuilds.retract(ahead.ref, staleTag, null).assert().isFalse()
    }

    @Test
    fun `retract rejects mismatched ref between parameter and snapshot`() {
        val store = InMemorySnapshotStore()
        val refA = type.ref("t1", "a")
        val snapB = record("b", version = 1)
        assertThrownBy<IllegalArgumentException> {
            runBlocking {
                store.rebuilds.retract(refA, SnapshotTag(2, 2, "fp-2", 2), snapB)
            }
        }
    }

    @Test
    fun `committedAfter pages strictly after commitTime in key order for one type`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val cutoff = 5_000L
        store.save(record("before", 1, tenant = "t1", lastEventTime = 4_999L))
        store.save(record("equal", 1, tenant = "t1", lastEventTime = cutoff))
        store.save(record("b", 1, tenant = "t1", lastEventTime = 5_001L))
        store.save(record("a", 1, tenant = "t1", lastEventTime = 9_000L))
        store.save(record("a", 1, tenant = "t2", lastEventTime = 5_002L))
        store.save(record("other", 1, tenant = "t1", aggregate = other, lastEventTime = 9_999L))

        val expected = listOf(type.ref("t1", "a"), type.ref("t1", "b"), type.ref("t2", "a"))
        store.rebuilds.committedAfter(type, cutoff, limit = 10).assert().isEqualTo(expected)

        val page1 = store.rebuilds.committedAfter(type, cutoff, limit = 2)
        page1.assert().isEqualTo(expected.take(2))
        val page2 = store.rebuilds.committedAfter(type, cutoff, after = page1.last(), limit = 2)
        page2.assert().isEqualTo(expected.drop(2))
        store.rebuilds.committedAfter(type, cutoff, after = page2.last(), limit = 2).assert().isEmpty()
        store.rebuilds.committedAfter(type, Long.MAX_VALUE, limit = 10).assert().isEmpty()
        assertThrownBy<IllegalArgumentException> {
            runBlocking { store.rebuilds.committedAfter(type, cutoff, limit = 0) }
        }
    }
}
