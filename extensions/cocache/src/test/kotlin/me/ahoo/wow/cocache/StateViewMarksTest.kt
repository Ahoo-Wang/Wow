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
import me.ahoo.cocache.api.Versioned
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
import tools.jackson.databind.node.ObjectNode
import java.time.Duration

/** The commits the shared cache of a type names, one for each partition of the log (#10449). */
class StateViewMarksTest {
    private val clock = ManualClock()
    private val backend = InMemoryBackend(clock)

    private fun <T> sinkOn(runtime: CacheRuntime, use: suspend (StateViewSink<OrderView>) -> T): T = runtime.use {
        val caches = StateViewCaches(CoCacheFactory(it)) { mockk() }
        runBlocking {
            use(StateViewSink(OrderView::class.java, caches.writerOf(OrderView::class.java), null, EPOCH_CLOCK))
        }
    }

    private fun markAt(sequence: Long, partition: Int = 0, id: String = "o-1") = CommitMark(
        ORDER.ref("t", id),
        version = sequence.toInt(),
        appendId = "append-$sequence",
        position = LogPosition(partition, sequence),
        commandId = "c-$sequence",
    )

    @Test
    fun `another node should read each partition's mark, which an earlier commit never takes back`() {
        sinkOn(runtimeOn(backend)) { sink ->
            (0..3).mapNotNull { sink.markIn(it) }.assert().isEmpty()
            sink.mark(markAt(5))
            sink.mark(markAt(7, partition = 2))
            sinkOn(runtimeOn(backend)) { late -> late.mark(markAt(4)) }
            (0..3).map { sink.markIn(it) }.assert().isEqualTo(listOf(markAt(5), null, markAt(7, partition = 2), null))
            sink.mark(markAt(6))
            sink.markIn(0).assert().isEqualTo(markAt(6))
        }
    }

    @Test
    fun `a mark should outlive the states, a replayed one of an earlier commit too`() {
        sinkOn(runtimeOn(backend)) { sink ->
            sink.mark(markAt(5))
            clock.advance(Duration.ofDays(3_650))
            sink.mark(markAt(1))
            sink.write(listOf(recordOf(ORDER.ref("t", "o-1"), 1, """{"item":"book"}""")))
            sink.markIn(0).assert().isEqualTo(markAt(5))
        }
    }

    @Test
    fun `a mark of the longest ids should be read whole`() {
        val long = markAt(5, id = "o".repeat(256)).copy(commandId = "c".repeat(256))
        sinkOn(runtimeOn(backend)) { sink ->
            sink.mark(long)
            sink.markIn(0).assert().isEqualTo(long)
        }
    }

    @Test
    fun `a cache that cannot be read should never answer that it holds no mark`() {
        val down = HookedBackend(backend)
        sinkOn(CacheRuntime.builder().backend(down).build()) { sink ->
            sink.mark(markAt(5))
            down.failReads = true
            assertThrows<StorageUnavailableException> { runBlocking { sink.markIn(0) } }
                .message.assert().contains("commit:0", "wow.shop.order")
            assertThrows<StorageUnavailableException> { runBlocking { sink.markIn(1) } }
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
                    cache.suspending() as SuspendingVersionedCache<MetadataKey, JsonNode>,
                    checkNotNull(runtime.admin(cache.name)),
                )
                runBlocking { marks.put(markAt(5)) }
                down.afterRead = { _, read -> read.also { down.failReads = true } }
                assertThrows<StorageUnavailableException> { runBlocking { marks.of(0) } }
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
            assertThrows<StorageUnavailableException> { runBlocking { sink.markIn(0) } }
        }
    }

    /** One of a release candidate, by the commit's time, and one whose append is no name. */
    @Test
    fun `a mark that names no append should be refused by that name, with what clears it`() {
        val named = StateViewMarks.treeOf(markAt(5)) as ObjectNode
        StateViewMarks.markOf(MarkKey(0), Versioned(named, 5)).assert().isEqualTo(markAt(5))
        val unnamed = listOf(
            named.deepCopy().apply { remove("appendId") }.put("commitTime", 1_005L),
            named.deepCopy().putNull("appendId"),
            named.deepCopy().put("appendId", 5),
            named.deepCopy().put("appendId", " "),
        )
        unnamed.forEachIndexed { index, held ->
            StateViewMarks.markOf(MarkKey(0), Versioned(held, 5)).assert().isNull()
            runtimeOn(backend).use {
                val spec = StateViewCaches.rawSpecOf(ORDER) { mockk() }
                CoCacheFactory(it).create(spec).putIfNewer(MarkKey(index), held, 5)
            }
            sinkOn(runtimeOn(backend)) { sink ->
                assertThrows<StorageUnavailableException> { runBlocking { sink.markIn(index) } }.message.assert()
                    .contains("commit:$index", "appendId", "delete the keys cocache:wow.shop.order:*")
            }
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
