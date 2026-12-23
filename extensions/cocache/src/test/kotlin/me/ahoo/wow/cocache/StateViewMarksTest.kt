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

package me.ahoo.wow.cocache

import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.api.SuspendingVersionedCache
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.clock.ManualClock
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.policy.ReadFailureMode
import me.ahoo.cocache.test.HookedBackend
import me.ahoo.test.asserts.assert
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.sink.CommitMark
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import java.time.Duration

/** The commits the shared cache of a type names, one for each partition of the log (#10449). */
class StateViewMarksTest {
    private val clock = ManualClock()
    private val backend = InMemoryBackend(clock)

    private fun <T> sinkOn(runtime: CacheRuntime, use: suspend (StateViewSink<OrderView>) -> T): T = runtime.use {
        val caches = StateViewCaches(CoCacheFactory(it)) { mockk() }
        runBlocking { use(StateViewSink(OrderView::class.java, caches.writerOf(OrderView::class.java), null)) }
    }

    private fun markAt(sequence: Long, partition: Int = 0, id: String = "o-1") = CommitMark(
        ORDER.ref("t", id),
        version = sequence.toInt(),
        commitTime = 1_000 + sequence,
        commandId = "c-$sequence",
        position = LogPosition(partition, sequence),
    )

    @Test
    fun `another node should read each partition's mark, which an earlier commit never takes back`() {
        sinkOn(runtimeOn(backend)) { sink ->
            sink.marks(listOf(0, 1, 2, 3)).assert().isEmpty()
            sink.mark(markAt(5))
            sink.mark(markAt(7, partition = 2))
            sinkOn(runtimeOn(backend)) { late -> late.mark(markAt(4)) }
            sink.marks(listOf(0, 1, 2, 3)).assert().isEqualTo(mapOf(0 to markAt(5), 2 to markAt(7, partition = 2)))
            sink.mark(markAt(6))
            sink.marks(listOf(0)).assert().isEqualTo(mapOf(0 to markAt(6)))
        }
    }

    @Test
    fun `a mark should outlive the states, a replayed one of an earlier commit too`() {
        sinkOn(runtimeOn(backend)) { sink ->
            sink.mark(markAt(5))
            clock.advance(Duration.ofDays(3_650))
            sink.mark(markAt(1))
            sink.write(listOf(recordOf(ORDER.ref("t", "o-1"), 1, """{"item":"book"}""")))
            sink.marks(listOf(0)).assert().isEqualTo(mapOf(0 to markAt(5)))
        }
    }

    @Test
    fun `a mark of the longest ids should be read whole`() {
        val long = markAt(5, id = "o".repeat(256)).copy(commandId = "c".repeat(256))
        sinkOn(runtimeOn(backend)) { sink ->
            sink.mark(long)
            sink.marks(listOf(0)).assert().isEqualTo(mapOf(0 to long))
        }
    }

    @Test
    fun `a cache that cannot be read should never answer that it holds no mark`() {
        val down = HookedBackend(backend)
        sinkOn(CacheRuntime.builder().backend(down).build()) { sink ->
            sink.mark(markAt(5))
            down.failReads = true
            assertThrows<StorageUnavailableException> { runBlocking { sink.marks(listOf(0)) } }
                .message.assert().contains("commit:0", "wow.shop.order")
            assertThrows<StorageUnavailableException> { runBlocking { sink.marks(listOf(1)) } }
        }
    }

    /** Under `read-failure: throw`, CoCache throws where it otherwise asks the loader. */
    @Test
    fun `a cache lost between the two reads of a mark should be one that cannot be read, whatever read-failure says`() {
        listOf(ReadFailureMode.DEGRADE, ReadFailureMode.THROW).forEach { mode ->
            val down = HookedBackend(InMemoryBackend())
            CacheRuntime.builder().backend(down).build().use { runtime ->
                val spec = StateViewCaches.rawSpecOf(ORDER) { mockk() }.toBuilder()
                    .policy { readFailure = mode }.build()
                val cache = runtime.create(spec)

                @Suppress("UNCHECKED_CAST")
                val marks = StateViewMarks(
                    cache.suspending() as SuspendingVersionedCache<MarkKey, JsonNode>,
                    checkNotNull(runtime.admin(cache.name)),
                )
                runBlocking { marks.put(markAt(5)) }
                down.afterRead = { _, read -> read.also { down.failReads = true } }
                assertThrows<StorageUnavailableException> { runBlocking { marks.of(listOf(0)) } }
            }
        }
    }

    @Test
    fun `an entry this version cannot read should be no missing mark either`() {
        sinkOn(runtimeOn(backend)) { sink ->
            // What a later version might keep there: written through the same cache, under the mark's key.
            val runtime = runtimeOn(backend)
            runtime.use {
                val spec = StateViewCaches.rawSpecOf(ORDER) { mockk() }
                CoCacheFactory(it).create(spec).putIfNewer(MarkKey(0), RawStateCodec.decode("{}".toByteArray()), 9)
            }
            assertThrows<StorageUnavailableException> { runBlocking { sink.marks(listOf(0)) } }
        }
    }

    @Test
    fun `the key of a mark should lie under the type's prefix and be no aggregate's`() {
        MarkKey(3).text.assert().isEqualTo("commit:3").doesNotContain("/")
        StateViewCaches.textOf(StateKey("commit:3", "x")).assert().contains("/")
        sinkOn(runtimeOn(backend)) { sink ->
            sink.remedy.assert().contains("cocache:wow.shop.order:*", "DELETE /actuator/cocache/wow.shop.order")
        }
    }
}
