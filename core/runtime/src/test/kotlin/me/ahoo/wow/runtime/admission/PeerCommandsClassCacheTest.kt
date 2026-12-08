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

package me.ahoo.wow.runtime.admission

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.contract.ContractDirectory
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Caching of peer command class lookups, both present and absent (#7535). */
class PeerCommandsClassCacheTest {
    data class Reserve(val sku: String)

    private val aggregate = AggregateManifest(
        name = "item",
        state = StateManifest(Manifest.schemaRef("stock.item")),
        commands = listOf(
            CommandManifest(
                "Reserve",
                schema = Manifest.schemaRef("stock.item.Reserve"),
                creation = Creation.ALLOWED,
            ),
            CommandManifest("Missing", schema = Manifest.schemaRef("stock.item.Missing"), creation = Creation.NONE),
            CommandManifest("Broken", schema = Manifest.schemaRef("stock.item.Broken"), creation = Creation.NONE),
        ),
    )

    private val contracts = ContractDirectory(
        Manifest(),
        peers = listOf(
            ManifestFragment(
                source = "stock-api",
                manifest = Manifest(
                    contexts = listOf(ContextManifest("stock", aggregates = listOf(aggregate))),
                    defs = mapOf(
                        "stock.item" to mapOf("type" to "object", CLASS_KEYWORD to "sample.ItemState"),
                        "stock.item.Reserve" to mapOf("type" to "object", CLASS_KEYWORD to Reserve::class.java.name),
                        "stock.item.Missing" to mapOf("type" to "object", CLASS_KEYWORD to MISSING_CLASS),
                        "stock.item.Broken" to mapOf("type" to "object", CLASS_KEYWORD to BROKEN_CLASS),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `a missing command class is looked up once across repeated resolutions`() {
        val loader = CountingClassLoader(PeerCommandsClassCacheTest::class.java.classLoader)
        val commands = PeerCommands(contracts, classLoader = loader)
        repeat(3) {
            val resolved = commands.resolve(STOCK_ITEM, aggregate, "Missing")
            resolved.assert().isNotNull()
            resolved!!.type.assert().isNull()
            resolved.commandType.assert().isNull()
        }
        loader.count(MISSING_CLASS).assert().isEqualTo(1)
    }

    @Test
    fun `a command class that fails to link is cached as absent and looked up once`() {
        val loader = CountingClassLoader(
            PeerCommandsClassCacheTest::class.java.classLoader,
            broken = setOf(BROKEN_CLASS),
        )
        val commands = PeerCommands(contracts, classLoader = loader)
        repeat(3) {
            val resolved = commands.resolve(STOCK_ITEM, aggregate, "Broken")
            resolved.assert().isNotNull()
            resolved!!.type.assert().isNull()
            resolved.commandType.assert().isNull()
        }
        loader.count(BROKEN_CLASS).assert().isEqualTo(1)
    }

    @Test
    fun `a present command class is looked up once across repeated resolutions`() {
        val loader = CountingClassLoader(PeerCommandsClassCacheTest::class.java.classLoader)
        val commands = PeerCommands(contracts, classLoader = loader)
        repeat(3) {
            val resolved = commands.resolve(STOCK_ITEM, aggregate, "Reserve")
            resolved.assert().isNotNull()
            resolved!!.type.assert().isEqualTo(Reserve::class.java)
            resolved.commandType.assert().isNotNull()
        }
        loader.count(Reserve::class.java.name).assert().isEqualTo(1)
    }

    private class CountingClassLoader(
        parent: ClassLoader,
        private val broken: Set<String> = emptySet(),
    ) : ClassLoader(parent) {
        private val counts = ConcurrentHashMap<String, AtomicInteger>()

        fun count(binary: String): Int = counts[binary]?.get() ?: 0

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            counts.computeIfAbsent(name) { AtomicInteger() }.incrementAndGet()
            if (name in broken) {
                throw NoClassDefFoundError(name)
            }
            return super.loadClass(name, resolve)
        }
    }

    private companion object {
        val STOCK_ITEM = AggregateType("stock", "item")
        const val MISSING_CLASS = "sample.MissingPeerCommand"
        const val BROKEN_CLASS = "sample.BrokenPeerCommand"
    }
}
