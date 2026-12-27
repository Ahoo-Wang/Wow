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

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.api.CacheWriteException
import me.ahoo.cocache.api.SuspendingVersionedCache
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.core.CacheAdmin
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.KeyInspection
import me.ahoo.cocache.core.KeyInspection.RemoteState
import me.ahoo.cocache.core.clock.ManualClock
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.test.HookedBackend
import me.ahoo.test.asserts.assert
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** What the owners that write a type's shared cache tell each other of the values they declare sensitive. */
class StateViewSensitivitiesTest {
    private val clock = ManualClock()
    private val writes = AtomicInteger()
    private val backend = HookedBackend(InMemoryBackend(clock)).also {
        it.afterVersionedWrite = { _, _ -> writes.incrementAndGet() }
    }

    /** Two nodes that share the cache: [use] is given each one's marks. */
    private fun nodes(use: suspend (StateViewMarks, StateViewMarks) -> Unit) = runtime().use { first ->
        runtime().use { second -> runBlocking { use(marksOn(first), marksOn(second)) } }
    }

    private fun runtime(): CacheRuntime = CacheRuntime.builder().backend(backend).build()

    private fun marksOn(runtime: CacheRuntime): StateViewMarks =
        StateViewCaches(CoCacheFactory(runtime)) { mockk() }.writerOf(OrderView::class.java).marks

    private val lease = StateViewSensitivities.LEASE.toMillis()
    private val refresh = StateViewSensitivities.REFRESH.toMillis()

    @Test
    fun `an owner sees another release's until its lease ends, and its own release never as another`() =
        nodes { one, two ->
            one.hasForeignSensitivity("n", 0).assert().isFalse()
            two.hasForeignSensitivity("n", 0).assert().isFalse()
            two.hasForeignSensitivity("n+1", 1).assert().isTrue()
            one.hasForeignSensitivity("n", 2).assert().isTrue()
            // The first release stopped: it is live for the lease it last announced, and no longer.
            two.hasForeignSensitivity("n+1", lease - 1).assert().isTrue()
            two.hasForeignSensitivity("n+1", lease).assert().isFalse()
        }

    @Test
    fun `a release renews its lease once a refresh passed, whichever of its nodes does`() = nodes { one, two ->
        one.hasForeignSensitivity("n", 0)
        writes.get().assert().isEqualTo(1)
        two.hasForeignSensitivity("n", refresh - 1)
        one.hasForeignSensitivity("n", refresh - 1)
        writes.get().assert().isEqualTo(1)
        two.hasForeignSensitivity("n", refresh)
        writes.get().assert().isEqualTo(2)
        one.hasForeignSensitivity("n", refresh)
        writes.get().assert().isEqualTo(2)
    }

    @Test
    fun `owners that announce at once keep each other's`() = nodes { one, two ->
        coroutineScope {
            launch(Dispatchers.Default) { one.hasForeignSensitivity("n", 0) }
            launch(Dispatchers.Default) { two.hasForeignSensitivity("n+1", 0) }
        }
        one.hasForeignSensitivity("n", 1).assert().isTrue()
        two.hasForeignSensitivity("n+1", 1).assert().isTrue()
    }

    @Test
    fun `an entry of a form this version does not know, or one others keep writing, counts as another release's`() {
        listOf("""{}""", """{"fingerprints":[]}""", """{"fingerprints":{"n":"soon"}}""").forEach { form ->
            StateViewSensitivities.leasesOf(WowJson.mapper.readTree(form)).assert().isNull()
            val entries = mockk<MetadataEntries> {
                coEvery { held(SensitivityKey) } returns Versioned(WowJson.mapper.readTree(form), 9)
            }
            runBlocking { StateViewSensitivities(entries).hasForeign("n", 0) }.assert().isTrue()
        }
        val contended = mockk<MetadataEntries> {
            coEvery { held(SensitivityKey) } returns Versioned(StateViewSensitivities.treeOf(emptyMap()), 1)
            coEvery { put(SensitivityKey, any(), any(), any()) } returns false
        }
        runBlocking { StateViewSensitivities(contended).hasForeign("n", 0) }.assert().isTrue()
    }

    @Test
    fun `leases are written by fingerprint, and read back`() {
        val leases = mapOf("n" to 1L, "n+1" to 1_766_400_000_000L)
        val entry = StateViewSensitivities.treeOf(leases)
        entry.toString().assert().isEqualTo("""{"fingerprints":{"n":1,"n+1":1766400000000}}""")
        StateViewSensitivities.leasesOf(RawStateCodec.decode(RawStateCodec.encode(entry))).assert().isEqualTo(leases)
    }

    @Test
    fun `a cache that cannot be read or written is unavailable, never one without another release`() {
        nodes { one, _ ->
            one.hasForeignSensitivity("n", 0)
            backend.failReads = true
            assertThrows<StorageUnavailableException> { runBlocking { one.hasForeignSensitivity("n", refresh) } }
                .message.assert().contains("sensitivity", "wow.shop.order", "cannot be read")
            backend.failReads = false
        }
        val cache = mockk<SuspendingVersionedCache<MetadataKey, JsonNode>> {
            coEvery { putIfNewer(SensitivityKey, any(), any(), any()) } throws
                CacheWriteException("wow.shop.order", "putIfNewer", IOException("down"))
        }
        val nothing = mockk<KeyInspection.RemoteCopy> { every { state } returns RemoteState.MISS }
        val inspected = mockk<KeyInspection> { every { remote } returns nothing }
        val admin = mockk<CacheAdmin> {
            every { name } returns "wow.shop.order"
            every { inspect(any()) } returns inspected
        }
        val marks = StateViewMarks(cache, admin)
        assertThrows<StorageUnavailableException> { runBlocking { marks.hasForeignSensitivity("n", 0) } }
            .message.assert().contains("sensitivity", "cannot be written")
        MetadataEntries(cache, admin).let { entries ->
            entries.toString().assert().isEqualTo("wow.shop.order")
            StateViewSensitivities(entries).toString().assert().contains("wow.shop.order")
        }
    }

    @Test
    fun `the key lies under the type's prefix, and is no aggregate's nor a mark's`() {
        val encoder = StateViewCaches.rawSpecOf(ORDER) { mockk() }.keyEncoder
        encoder.encode(SensitivityKey).assert().isEqualTo("sensitivity").doesNotContain("/")
        encoder.encode(StateKey("sensitivity", "x")).assert().isEqualTo("sensitivity/x")
        encoder.encode(MarkKey(0)).assert().isEqualTo("commit:0")
    }
}
