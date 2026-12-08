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

package me.ahoo.wow.runtime

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test

/**
 * What [LruStateCache] keeps of a state taken out for a command (#8427): an out entry, holding no state and no bytes,
 * which keeps the notices that land while the command holds the state, so that its put does not cache a state the
 * log has moved past.
 */
class LruStateCacheOutEntriesTest {
    private val type = AggregateType("test", "counter")
    private val a = type.ref("t", "a")

    private fun LruStateCache.seed(ref: AggregateRef, state: CachedState) {
        take(ref)
        put(ref, state)
    }

    @Test
    fun `a notice that lands while the state is out refuses its put`() {
        val cache = LruStateCache(capacity = 4)
        cache.seed(a, CachedState("a", 3))
        val taken = cache.take(a)!!
        cache.dropBefore(a, 4).assert().isTrue()
        // Told once: the state's metric counts one stale state.
        cache.dropBefore(a, 5).assert().isFalse()
        cache.put(a, taken)
        cache.take(a).assert().isNull()
        cache.size.assert().isZero()
        cache.bytes.assert().isZero()
    }

    @Test
    fun `a notice that lands while a miss loads refuses a put behind it, not one at it`() {
        val cache = LruStateCache(capacity = 4)
        cache.take(a).assert().isNull()
        // No state was cached: nothing counts as stale.
        cache.dropBefore(a, 5).assert().isFalse()
        cache.put(a, CachedState("a", 4))
        cache.take(a).assert().isNull()
        cache.dropBefore(a, 5)
        cache.put(a, CachedState("a", 5))
        cache.take(a)!!.version.assert().isEqualTo(5)
    }

    @Test
    fun `the node's own commit read back while the state is out refuses nothing`() {
        val cache = LruStateCache(capacity = 4)
        cache.seed(a, CachedState("a", 3))
        val taken = cache.take(a)!!
        cache.dropBefore(a, 3).assert().isFalse()
        cache.dropBefore(a, 2).assert().isFalse()
        cache.put(a, taken)
        cache.take(a)!!.version.assert().isEqualTo(3)
    }

    @Test
    fun `a put with no out entry is refused`() {
        val cache = LruStateCache(capacity = 4)
        cache.put(a, CachedState("a", 1))
        cache.take(a).assert().isNull()
        cache.size.assert().isZero()
    }

    @Test
    fun `an out entry holds no state, no bytes and no hit, and pushes no state out`() {
        val one = CachedState("x", 1).bytes
        var evicted = 0
        val cache = LruStateCache(capacity = 2) { evicted++ }
        cache.seed(type.ref("t", "x"), CachedState("x", 1))
        cache.seed(type.ref("t", "y"), CachedState("y", 1))
        // Commands that took a state, or missed, and ended without a put.
        repeat(100) { cache.take(type.ref("t", "gone-$it")).assert().isNull() }
        cache.take(type.ref("t", "x")).assert().isNotNull()
        cache.take(type.ref("t", "x")).assert().isNull()
        cache.outs.assert().isEqualTo(101)
        cache.size.assert().isEqualTo(1)
        cache.bytes.assert().isEqualTo(one)
        // A second state fills the capacity: the out entries take none of it.
        cache.seed(type.ref("t", "z"), CachedState("z", 1))
        evicted.assert().isZero()
        cache.size.assert().isEqualTo(2)
        cache.take(type.ref("t", "y"))!!.state.assert().isEqualTo("y")
        cache.take(type.ref("t", "z"))!!.state.assert().isEqualTo("z")
    }

    @Test
    fun `an out entry is evicted in its turn, and its put is refused then`() {
        var evicted = 0
        val cache = LruStateCache(capacity = 1) { evicted++ }
        cache.seed(a, CachedState("a", 1))
        val taken = cache.take(a)!!
        // Two states put after the take: the second evicts the first, passing the out entry, which is older.
        cache.seed(type.ref("t", "b"), CachedState("b", 1))
        cache.seed(type.ref("t", "c"), CachedState("c", 1))
        cache.outs.assert().isZero()
        // Only the state counts as evicted.
        evicted.assert().isEqualTo(1)
        cache.put(a, taken)
        cache.take(a).assert().isNull()
        cache.take(type.ref("t", "c"))!!.state.assert().isEqualTo("c")
    }

    @Test
    fun `out entries past the room of a stripe are evicted, the eldest first`() {
        val cache = LruStateCache(capacity = 2)
        val kept = type.ref("t", "kept")
        cache.seed(kept, CachedState("kept", 1))
        cache.seed(a, CachedState("a", 1))
        val taken = cache.take(a)!!
        repeat(LruStateCache.OUT_ROOM) { cache.take(type.ref("t", "gone-$it")) }
        cache.outs.assert().isEqualTo(LruStateCache.OUT_ROOM)
        cache.put(a, taken)
        cache.take(a).assert().isNull()
        // A state older than every out entry is passed over: out entries hold no room of states.
        cache.size.assert().isEqualTo(1)
        // The youngest stays out: its put caches it.
        val young = type.ref("t", "gone-${LruStateCache.OUT_ROOM - 1}")
        cache.put(young, CachedState("young", 1))
        cache.take(young)!!.state.assert().isEqualTo("young")
    }

    @Test
    fun `a state that alone passes its stripe's bytes stays, the others evicted`() {
        val cache = LruStateCache(maxBytes = CachedState.STATE_BYTES, weigh = { 2 * CachedState.STATE_BYTES })
        cache.seed(a, CachedState("a", 1))
        val b = type.ref("t", "b")
        cache.seed(b, CachedState("b", 1))
        cache.size.assert().isEqualTo(1)
        cache.take(a).assert().isNull()
        cache.take(b)!!.state.assert().isEqualTo("b")
    }

    @Test
    fun `a partition invalidated between a take and its put is not cached by that put`() {
        val cache = LruStateCache(capacity = 4)
        val partition = Partitioner.partitionOf(a, PARTITIONS)
        cache.seed(a, CachedState("a", 1))
        val taken = cache.take(a)!!
        cache.invalidate(partition, PARTITIONS)
        cache.put(a, taken)
        cache.size.assert().isZero()
        // The next command loads anew after the invalidation, and caches what it loaded.
        cache.seed(a, CachedState("a", 1))
        cache.take(a)!!.version.assert().isEqualTo(1)
    }

    @Test
    fun `an out entry whose command ended without a put starts afresh with the next take`() {
        val cache = LruStateCache(capacity = 4)
        cache.seed(a, CachedState("a", 1))
        cache.take(a)
        // Its partition invalidated, and its command ended without a put.
        cache.invalidate(Partitioner.partitionOf(a, PARTITIONS), PARTITIONS)
        // The next command loads after its take: what it puts is cached.
        cache.take(a).assert().isNull()
        cache.put(a, CachedState("a", 1))
        cache.take(a)!!.version.assert().isEqualTo(1)
    }

    @Test
    fun `a dropped state keeps the notice for a later put of the same execution`() {
        val cache = LruStateCache(capacity = 4)
        cache.take(a)
        // A batch's first member cached; the node's tail reads its later commits back before the next member puts.
        cache.put(a, CachedState("a", 2))
        cache.dropBefore(a, 3).assert().isTrue()
        cache.size.assert().isZero()
        cache.put(a, CachedState("a", 3))
        cache.take(a)!!.version.assert().isEqualTo(3)
    }

    @Test
    fun `a refused put leaves the out entry for a later put of the same execution`() {
        val cache = LruStateCache(capacity = 4)
        cache.take(a)
        cache.dropBefore(a, 3)
        cache.put(a, CachedState("a", 2))
        cache.size.assert().isZero()
        cache.put(a, CachedState("a", 3))
        cache.take(a)!!.version.assert().isEqualTo(3)
    }

    @Test
    fun `a partition invalidated before a take lets that take's put cache what it loaded`() {
        val cache = LruStateCache(capacity = 4)
        cache.seed(a, CachedState("a", 1))
        cache.invalidate(Partitioner.partitionOf(a, PARTITIONS), PARTITIONS)
        cache.take(a).assert().isNull()
        cache.put(a, CachedState("a", 2))
        cache.take(a)!!.version.assert().isEqualTo(2)
    }

    @Test
    fun `a partition invalidated after a put drops what it put`() {
        val cache = LruStateCache(capacity = 4)
        cache.seed(a, CachedState("a", 1))
        cache.invalidate(Partitioner.partitionOf(a, PARTITIONS), PARTITIONS)
        cache.take(a).assert().isNull()
        cache.size.assert().isZero()
        cache.bytes.assert().isZero()
    }

    @Test
    fun `a batch's second put replaces its first, weighed once`() {
        val cache = LruStateCache(capacity = 4)
        cache.take(a)
        cache.put(a, CachedState("a", 2))
        cache.put(a, CachedState("a", 3))
        cache.size.assert().isEqualTo(1)
        cache.bytes.assert().isEqualTo(CachedState.STATE_BYTES)
        cache.take(a)!!.version.assert().isEqualTo(3)
    }

    private companion object {
        const val PARTITIONS = 16
    }
}
