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

package me.ahoo.wow.test

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Collections
import java.util.Enumeration

class ManifestAssertionsTest {
    private val mapper = JsonMapper.builder().build()

    data class OrderState(val status: String = "")
    data class EmptyState(val id: String = "")

    private val orderModel: AggregateModel<OrderState> = aggregate("shop", "order") {
        initial { OrderState() }
    }
    private val emptyModel: AggregateModel<EmptyState> = aggregate("shop", "empty") {
        initial { EmptyState() }
    }

    @Test
    fun `DeclaredQueryIndex validates invariants and implements value semantics`() {
        val plain = DeclaredQueryIndex.of("ix_order_last_event_time", listOf("lastEventTime"))
        val plainSame = DeclaredQueryIndex.of("ix_order_last_event_time", mutableListOf("lastEventTime"))
        val withDesc = DeclaredQueryIndex.of(
            "ix_order_status_created_at_desc",
            listOf("state.status", "state.createdAt"),
            setOf("state.createdAt"),
        )

        plain.assert().isEqualTo(plain)
        plain.assert().isEqualTo(plainSame)
        plain.assert().isEqualTo(DeclaredQueryIndex("ix_order_last_event_time", listOf("lastEventTime")))
        plain.hashCode().assert().isEqualTo(plainSame.hashCode())
        plain.assert().isNotEqualTo(withDesc)
        plain.assert().isNotEqualTo(DeclaredQueryIndex.of("ix_order_last_event_time", listOf("state.status")))
        withDesc.assert().isNotEqualTo(
            DeclaredQueryIndex.of("ix_order_status_created_at_desc", listOf("state.status", "state.createdAt")),
        )
        plain.assert().isNotEqualTo("other")
        plain.toString().assert().isEqualTo("DeclaredQueryIndex(name=ix_order_last_event_time, keys=[lastEventTime])")
        withDesc.toString().assert().isEqualTo(
            "DeclaredQueryIndex(name=ix_order_status_created_at_desc, " +
                "keys=[state.status, state.createdAt], descending=[state.createdAt])",
        )

        assertThrownBy<IllegalArgumentException> {
            DeclaredQueryIndex.of(" ", listOf("lastEventTime"))
        }.hasMessageContaining("non-blank name")
        assertThrownBy<IllegalArgumentException> {
            DeclaredQueryIndex.of("ix_empty", emptyList())
        }.hasMessageContaining("at least one key")
        assertThrownBy<IllegalArgumentException> {
            DeclaredQueryIndex.of("ix_lead_desc", listOf("state.status"), setOf("state.status"))
        }.hasMessageContaining("cannot order its leading key")
        assertThrownBy<IllegalArgumentException> {
            DeclaredQueryIndex.of("ix_unknown_desc", listOf("state.status", "lastEventTime"), setOf("state.missing"))
        }.hasMessageContaining("not among its keys")
    }

    @Test
    fun `queryIndexesOf and queryIndexKeysOf read x-wow-index from completed Manifest fragments on a ClassLoader`() {
        val loader = classLoaderWithFragment(
            "META-INF/wow/manifest/shop-indexes.json",
            SHOP_MANIFEST_JSON,
            ShopIndexesProvider::class.java,
        )

        val expected = listOf(
            DeclaredQueryIndex.of("ix_order_last_event_time", listOf("lastEventTime")),
            DeclaredQueryIndex.of(
                "ix_order_status_created_at_desc",
                listOf("state.status", "state.createdAt"),
                setOf("state.createdAt"),
            ),
        )

        queryIndexesOf(AggregateType("shop", "order"), loader).assert().containsExactly(*expected.toTypedArray())
        queryIndexesOf("shop", "order", loader).assert().containsExactly(*expected.toTypedArray())
        queryIndexesOf(orderModel, loader).assert().containsExactly(*expected.toTypedArray())

        queryIndexKeysOf(AggregateType("shop", "order"), loader).assert().containsExactly(
            listOf("lastEventTime"),
            listOf("state.status", "state.createdAt"),
        )
        queryIndexKeysOf("shop", "order", loader).assert().containsExactly(
            listOf("lastEventTime"),
            listOf("state.status", "state.createdAt"),
        )
        queryIndexKeysOf(orderModel, loader).assert().containsExactly(
            listOf("lastEventTime"),
            listOf("state.status", "state.createdAt"),
        )

        queryIndexesOf(emptyModel, loader).assert().isEmpty()
        queryIndexKeysOf(emptyModel, loader).assert().isEmpty()
    }

    @Test
    fun `stateSchemaOf and statePropertiesOf inspect compiled Manifest state schemas on a ClassLoader`() {
        val loader = classLoaderWithFragment(
            "META-INF/wow/manifest/shop-indexes.json",
            SHOP_MANIFEST_JSON,
            ShopIndexesProvider::class.java,
        )

        val byType = stateSchemaOf(AggregateType("shop", "order"), loader)
        val byNames = stateSchemaOf("shop", "order", loader)
        val byModel = stateSchemaOf(orderModel, loader)
        byType.get("type").asString().assert().isEqualTo("object")
        byNames.assert().isEqualTo(byType)
        byModel.assert().isEqualTo(byType)

        statePropertiesOf(AggregateType("shop", "order"), loader).assert().containsExactly("status", "createdAt")
        statePropertiesOf("shop", "order", loader).assert().containsExactly("status", "createdAt")
        statePropertiesOf(orderModel, loader).assert().containsExactly("status", "createdAt")
        statePropertiesOf(emptyModel, loader).assert().isEmpty()

        assertThrownBy<IllegalStateException> {
            stateSchemaOf("shop", "missing", loader)
        }.hasMessageContaining("Found: shop.empty, shop.order")
    }

    @Test
    fun `stateSchemaOf and statePropertiesOf use the thread context ClassLoader by default`() {
        val thread = Thread.currentThread()
        val original = thread.contextClassLoader
        try {
            thread.contextClassLoader = classLoaderWithFragment(
                "META-INF/wow/manifest/shop-indexes.json",
                SHOP_MANIFEST_JSON,
                ShopIndexesProvider::class.java,
            )
            val expectedSchema = stateSchemaOf(AggregateType("shop", "order"))
            expectedSchema.get("type").asString().assert().isEqualTo("object")
            stateSchemaOf("shop", "order").assert().isEqualTo(expectedSchema)
            stateSchemaOf(orderModel).assert().isEqualTo(expectedSchema)

            statePropertiesOf(AggregateType("shop", "order")).assert().containsExactly("status", "createdAt")
            statePropertiesOf("shop", "order").assert().containsExactly("status", "createdAt")
            statePropertiesOf(orderModel).assert().containsExactly("status", "createdAt")

            val nonObjectProps = mapper.readTree("""{"type":"object","properties":"not-an-object"}""")
            statePropertiesOf(nonObjectProps).assert().isEmpty()
        } finally {
            thread.contextClassLoader = original
        }
    }

    @Test
    fun `expectQueryIndexKeys asserts declared key lists in any order and reports diffs clearly`() {
        val loader = classLoaderWithFragment(
            "META-INF/wow/manifest/shop-indexes.json",
            SHOP_MANIFEST_JSON,
            ShopIndexesProvider::class.java,
        )

        val declared = expectQueryIndexKeys(
            "shop",
            "order",
            listOf("state.status", "state.createdAt"),
            listOf("lastEventTime"),
            classLoader = loader,
        )
        declared.map { it.name }.assert().containsExactly(
            "ix_order_last_event_time",
            "ix_order_status_created_at_desc",
        )
        expectQueryIndexKeys(
            orderModel,
            listOf("lastEventTime"),
            listOf("state.status", "state.createdAt"),
            classLoader = loader,
        )
        expectQueryIndexKeys(emptyModel, classLoader = loader).assert().isEmpty()

        assertThrownBy<AssertionError> {
            expectQueryIndexKeys(
                AggregateType("shop", "order"),
                listOf("lastEventTime"),
                listOf("state.customerId", "lastEventTime"),
                classLoader = loader,
            )
        }.hasMessageContaining("Missing: [[state.customerId, lastEventTime]]")
            .hasMessageContaining("Unexpected: [[state.status, state.createdAt]]")

        assertThrownBy<AssertionError> {
            expectQueryIndexKeys(
                AggregateType("shop", "order"),
                listOf("lastEventTime"),
                classLoader = loader,
            )
        }.hasMessageContaining("Unexpected: [[state.status, state.createdAt]]")

        assertThrownBy<AssertionError> {
            expectQueryIndexKeys(
                AggregateType("shop", "order"),
                listOf("lastEventTime"),
                listOf("lastEventTime"),
                listOf("state.status", "state.createdAt"),
                classLoader = loader,
            )
        }.hasMessageContaining("Missing: [[lastEventTime]]")
    }

    @Test
    fun `queryIndexesOf reports missing fragments, unknown aggregates, and missing state schemas`() {
        val emptyLoader = emptyModelProviderClassLoader()
        assertThrownBy<IllegalStateException> {
            queryIndexesOf("shop", "order", emptyLoader)
        }.hasMessageContaining("generateWowManifestFragment")

        val loader = classLoaderWithFragment(
            "META-INF/wow/manifest/shop-indexes.json",
            SHOP_MANIFEST_JSON,
            ShopIndexesProvider::class.java,
        )
        assertThrownBy<IllegalStateException> {
            queryIndexesOf("shop", "missing", loader)
        }.hasMessageContaining("Found: shop.empty, shop.order")

        val noStateSchemas = ClassPathSchemas.of(
            mapper.readTree(
                """
                {
                  "contexts": [{"name": "shop", "aggregates": [
                    {"name": "no_ref"},
                    {"name": "dangling", "state": {"schema": "#/${'$'}defs/MissingState"}}
                  ]}],
                  "${'$'}defs": {"Other": {"type": "object"}}
                }
                """.trimIndent(),
            ),
        )
        assertThrownBy<IllegalStateException> {
            queryIndexesOf(noStateSchemas, AggregateType("shop", "no_ref"))
        }.hasMessageContaining("does not define a state schema")
        assertThrownBy<IllegalStateException> {
            queryIndexesOf(noStateSchemas, AggregateType("shop", "dangling"))
        }.hasMessageContaining("does not define a state schema")
    }

    @Test
    fun `queryIndexesOf uses the thread context ClassLoader by default and falls back when it is null`() {
        val thread = Thread.currentThread()
        val original = thread.contextClassLoader
        try {
            thread.contextClassLoader = classLoaderWithFragment(
                "META-INF/wow/manifest/shop-indexes.json",
                SHOP_MANIFEST_JSON,
                ShopIndexesProvider::class.java,
            )
            val expectedKeys = arrayOf(
                listOf("lastEventTime"),
                listOf("state.status", "state.createdAt"),
            )
            queryIndexesOf(AggregateType("shop", "order")).map { it.keys }.assert().containsExactly(*expectedKeys)
            queryIndexesOf("shop", "order").map { it.keys }.assert().containsExactly(*expectedKeys)
            queryIndexesOf(orderModel).map { it.keys }.assert().containsExactly(*expectedKeys)
            queryIndexKeysOf(AggregateType("shop", "order")).assert().containsExactly(*expectedKeys)
            queryIndexKeysOf("shop", "order").assert().containsExactly(*expectedKeys)
            queryIndexKeysOf(orderModel).assert().containsExactly(*expectedKeys)
            expectQueryIndexKeys(AggregateType("shop", "order"), *expectedKeys).assert().hasSize(2)
            expectQueryIndexKeys("shop", "order", *expectedKeys).assert().hasSize(2)
            expectQueryIndexKeys(orderModel, *expectedKeys).assert().hasSize(2)

            thread.contextClassLoader = null
            assertThrownBy<IllegalStateException> {
                queryIndexesOf("shop", "nonexistent")
            }
        } finally {
            thread.contextClassLoader = original
        }
    }

    @Test
    fun `queryIndexesOf rejects malformed x-wow-index entries`() {
        val badCases = listOf(
            """"x-wow-index": "not-an-array"""" to "must be a JSON array",
            """"x-wow-index": ["not-an-object"]""" to "must be a JSON object",
            """"x-wow-index": [{"keys": ["lastEventTime"]}]""" to "needs a string name and a keys array",
            """"x-wow-index": [{"name": 123, "keys": ["lastEventTime"]}]""" to "needs a string name and a keys array",
            """"x-wow-index": [{"name": "ix_a"}]""" to "needs a string name and a keys array",
            """"x-wow-index": [{"name": "ix_a", "keys": "not-array"}]""" to "needs a string name and a keys array",
            """"x-wow-index": [{"name": "ix_a", "keys": [123]}]""" to "must be a string",
            """"x-wow-index": [{"name": "ix_a", "keys": ["a", "b"], "descending": "b"}]""" to "JSON array of strings",
            """"x-wow-index": [{"name": "ix_a", "keys": ["a", "b"], "descending": [1]}]""" to
                "Every descending key",
            """"x-wow-index": [{"name": "ix_a", "keys": ["a", "b"], "descending": ["b", "b"]}]""" to
                "repeats key [b]",
        )
        val nullDescendingManifest = mapper.readTree(
            """
            {
              "contexts": [{"name": "shop", "aggregates": [{"name": "ok", "state": {"schema": "#/${'$'}defs/OkState"}}]}],
              "${'$'}defs": {"OkState": {"type": "object", "x-wow-index": [{"name": "ix_ok", "keys": ["lastEventTime"], "descending": null}]}}
            }
            """.trimIndent(),
        )
        queryIndexesOf(ClassPathSchemas.of(nullDescendingManifest), AggregateType("shop", "ok")).assert()
            .containsExactly(DeclaredQueryIndex.of("ix_ok", listOf("lastEventTime")))
        badCases.forEach { (indexField, expectedMessage) ->
            val manifest = mapper.readTree(
                """
                {
                  "contexts": [{"name": "shop", "aggregates": [{"name": "bad", "state": {"schema": "#/${'$'}defs/BadState"}}]}],
                  "${'$'}defs": {"BadState": {"type": "object", $indexField}}
                }
                """.trimIndent(),
            )
            val schemas = ClassPathSchemas.of(manifest)
            assertThrownBy<IllegalStateException> {
                queryIndexesOf(schemas, AggregateType("shop", "bad"))
            }.hasMessageContaining(expectedMessage)
        }
    }

    private fun emptyModelProviderClassLoader(): ClassLoader {
        val serviceUrl = memoryUrl("META-INF/services/${ModelProvider::class.java.name}", "")
        return object : ClassLoader(javaClass.classLoader) {
            override fun getResources(name: String): Enumeration<URL> = when (name) {
                "META-INF/services/${ModelProvider::class.java.name}" -> Collections.enumeration(listOf(serviceUrl))
                else -> super.getResources(name)
            }
        }
    }

    private fun classLoaderWithFragment(
        fragmentPath: String,
        content: String,
        providerClass: Class<out ModelProvider>,
    ): ClassLoader {
        val fragmentUrl = memoryUrl(fragmentPath, content)
        val serviceUrl = memoryUrl("META-INF/services/${ModelProvider::class.java.name}", "${providerClass.name}\n")
        return object : ClassLoader(javaClass.classLoader) {
            override fun getResources(name: String): Enumeration<URL> = when (name) {
                "META-INF/services/${ModelProvider::class.java.name}" -> Collections.enumeration(listOf(serviceUrl))
                else -> super.getResources(name)
            }

            override fun getResource(name: String): URL? = when (name) {
                fragmentPath -> fragmentUrl
                else -> super.getResource(name)
            }
        }
    }

    private fun memoryUrl(path: String, content: String): URL = URL.of(
        URI("memory", path, null),
        object : URLStreamHandler() {
            override fun openConnection(u: URL): URLConnection = object : URLConnection(u) {
                override fun connect() = Unit
                override fun getInputStream() = ByteArrayInputStream(content.toByteArray())
            }
        },
    )

    class ShopIndexesProvider : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val context: String = "shop"
        override val fragment: String = "META-INF/wow/manifest/shop-indexes.json"
        override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
    }

    companion object {
        private val SHOP_MANIFEST_JSON = """
            {
              "format": 1,
              "contexts": [
                {
                  "name": "shop",
                  "aggregates": [
                    {
                      "name": "order",
                      "state": {"schema": "#/${'$'}defs/OrderState"}
                    },
                    {
                      "name": "empty",
                      "state": {"schema": "#/${'$'}defs/EmptyState"}
                    }
                  ]
                }
              ],
              "${'$'}defs": {
                "OrderState": {
                  "type": "object",
                  "properties": {
                    "status": {"type": "string"},
                    "createdAt": {"type": "integer"}
                  },
                  "x-wow-index": [
                    {
                      "name": "ix_order_last_event_time",
                      "keys": ["lastEventTime"]
                    },
                    {
                      "name": "ix_order_status_created_at_desc",
                      "keys": ["state.status", "state.createdAt"],
                      "descending": ["state.createdAt"]
                    }
                  ]
                },
                "EmptyState": {
                  "type": "object",
                  "x-wow-index": null
                }
              }
            }
        """.trimIndent()
    }
}
