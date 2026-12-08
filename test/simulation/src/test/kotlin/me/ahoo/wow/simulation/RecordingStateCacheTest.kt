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

package me.ahoo.wow.simulation

import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.runtime.LruStateCache
import org.junit.jupiter.api.Test

class RecordingStateCacheTest {
    private val sim = Sim(Tape(intArrayOf()))
    private val ref = SimModel.TYPE.ref(SimRun.TENANT, "tank-0")
    private val cache = RecordingStateCache(LruStateCache(capacity = 4), 2, 0, sim)

    @Test
    fun `each call is recorded with what it gave, and the cache does what it does`() {
        cache.take(ref).assert().isNull()
        cache.put(ref, CachedState(Tank(), 3))
        cache.dropBefore(ref, 3).assert().isFalse()
        cache.take(ref)?.version.assert().isEqualTo(3)
        cache.put(ref, CachedState(Tank(), 3))
        cache.dropBefore(ref, 5).assert().isTrue()
        cache.invalidate(0, 1)
        cache.take(ref).assert().isNull()
        sim.history.all.assert().containsExactly(
            Take(0, 0, 2, "tank-0", null, 0, null),
            Put(1, 0, 2, "tank-0", 3, 0),
            Notice(2, 0, 2, "tank-0", 3, 0),
            Take(3, 0, 2, "tank-0", 3, 0, null),
            Put(4, 0, 2, "tank-0", 3, 0),
            Notice(5, 0, 2, "tank-0", 5, 0),
            Invalidate(6, 0, 2, 0, 0),
            Take(7, 0, 2, "tank-0", null, 0, null),
        )
    }
}
