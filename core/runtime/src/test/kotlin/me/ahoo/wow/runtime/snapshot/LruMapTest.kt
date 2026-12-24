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

package me.ahoo.wow.runtime.snapshot

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class LruMapTest {
    @Test
    fun `small capacity stays one exact LRU and rejects non-positive capacity`() {
        assertThrownBy<IllegalArgumentException> { LruMap<String, Int>(0) }

        val map = LruMap<String, Int>(2)
        map["a"] = 1
        map["b"] = 2
        map["a"].assert().isEqualTo(1) // touches "a", making "b" eldest
        map["c"] = 3
        map.size.assert().isEqualTo(2)
        map["b"].assert().isNull()
        map["a"].assert().isEqualTo(1)
        map["c"].assert().isEqualTo(3)

        map.removeIf("a") { it == 99 }.assert().isNull()
        map["a"].assert().isEqualTo(1)
        map.removeIf("a") { it == 1 }.assert().isEqualTo(1)
        map["a"].assert().isNull()
        map.remove("c").assert().isEqualTo(3)
        map.size.assert().isEqualTo(0)
    }

    @Test
    fun `large capacity stripes locks across shards while bounding total entries and supporting removals`() {
        val capacity = 256
        val map = LruMap<String, Int>(capacity)
        repeat(1_000) { i -> map["key-$i"] = i }
        (map.size in 1..capacity).assert().isTrue()

        map["target"] = 42
        map["target"].assert().isEqualTo(42)
        map.removeIf("target") { it == 42 }.assert().isEqualTo(42)
        map["target"].assert().isNull()

        map["keep"] = 1
        map["drop-1"] = 2
        map["drop-2"] = 3
        map.remove("drop-1").assert().isEqualTo(2)
        map.removeAll { it.startsWith("drop-") || it.startsWith("key-") }
        map.size.assert().isEqualTo(1)
        map["keep"].assert().isEqualTo(1)
    }

    @Test
    fun `a clear removes every entry, and keeps out what is put by a generation read before it`() {
        listOf(2, 256).forEach { capacity ->
            val map = LruMap<String, Int>(capacity)
            map["a"] = 1
            val before = map.generation
            map.putIn(before, "b", 2).assert().isTrue()
            map["b"].assert().isEqualTo(2)

            map.clear()
            map.size.assert().isZero()
            map.putIn(before, "a", 3).assert().isFalse()
            map["a"].assert().isNull()
            map.putIn(map.generation, "a", 4).assert().isTrue()
            map["a"].assert().isEqualTo(4)
        }
    }

    @Test
    fun `a put by a generation read before a clear never outlives the clear, whichever takes the lock first`() {
        val map = LruMap<Int, Int>(512)
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(2_000) { round ->
                // Certain in either order, the generation being read before both start: the put is in its stripe before
                // the clear empties it, or finds the generation raised.
                val before = map.generation
                val start = CountDownLatch(1)
                val put = pool.submit { start.await().also { map.putIn(before, round, round) } }
                val clear = pool.submit { start.await().also { map.clear() } }
                start.countDown()
                put.get()
                clear.get()
                map[round].assert().isNull()
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `concurrent striped reads, writes, and removals remain bounded and thread-safe`() {
        val capacity = 512
        val map = LruMap<Int, Int>(capacity)
        val workers = 8
        val pool = Executors.newFixedThreadPool(workers)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until workers).map { worker ->
                pool.submit {
                    start.await()
                    val base = worker * 200
                    for (i in 0 until 200) {
                        val key = base + i
                        map[key] = i
                        map[key]
                        if (i % 10 == 0) {
                            map.removeIf(key) { it == i }
                        }
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        (map.size in 0..capacity).assert().isTrue()
    }
}
