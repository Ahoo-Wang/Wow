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

package me.ahoo.wow.test.query

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.query.InventoryModels.Companion.CUSTOMER
import me.ahoo.wow.test.query.InventoryModels.Companion.SHELF
import me.ahoo.wow.test.query.InventoryModels.Companion.STOCK
import me.ahoo.wow.test.query.InventoryModels.Stock
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Collections
import java.util.Enumeration
import java.util.concurrent.TimeUnit

/** Public Manifest, peer contract, and compiled snapshot field descriptor fixtures in `wow-test-query` (#9721). */
class ManifestAndSnapshotFieldFixturesTest {
    @Test
    fun `serviceManifest loads classpath fragments and inspects aggregate schemas and properties`() {
        val manifest = serviceManifest(serviceName = "inventory-service", serviceVersion = "1.2.3")
        manifest.service?.name.assert().isEqualTo("inventory-service")
        manifest.service?.version.assert().isEqualTo("1.2.3")

        val stock = manifest.aggregateOf(STOCK)
        stock.assert().isNotNull()
        manifest.aggregateOf("inventory", "stock").assert().isEqualTo(stock)
        manifest.aggregateOf("inventory", "unknown").assert().isNull()

        manifest.stateSchemaOf(STOCK).assert().isNotNull()
        manifest.stateSchemaOf("inventory", "stock").assert().isEqualTo(manifest.stateSchemaOf(STOCK))
        manifest.stateSchemaOf("inventory", "unknown").assert().isNull()

        manifest.statePropertiesOf(STOCK).assert().containsExactly("available")
        manifest.statePropertiesOf("inventory", "customer").assert().containsExactly("phone")
        manifest.statePropertiesOf("inventory", "unknown").assert().isEmpty()

        assertThrownBy<IllegalStateException> {
            serviceManifest(classLoader = emptyClassLoader())
        }.hasMessageContaining("No ModelProvider bindings")
    }

    @Test
    fun `peerContracts and peerContractOf load classpath contracts and fail clearly when missing`() {
        val loader = classLoaderWithContract(PEER_CONTRACT_JSON)
        val contracts = peerContracts(loader)
        contracts.size.assert().isEqualTo(1)

        val catalog = peerContractOf("catalog", loader)
        catalog.aggregateOf("catalog", "sku")!!.snapshot.enabled.assert().isTrue()
        catalog.statePropertiesOf("catalog", "sku").assert().containsExactly("name", "price")

        assertThrownBy<IllegalStateException> {
            peerContractOf("billing", loader)
        }.hasMessageContaining("Found: catalog")

        val empty = emptyClassLoader()
        peerContracts(empty).assert().isEmpty()
        assertThrownBy<IllegalStateException> {
            peerContractOf("catalog", empty)
        }.hasMessageContaining("No peer contracts")
    }

    @Test
    fun `snapshotFieldsOf and snapshotFieldOf compile snapshot query descriptors without internal opt-in`() {
        val stockModel = aggregate<Stock>("inventory", "stock") { initial { Stock(0) } }

        val byType = snapshotFieldsOf(STOCK)
        val byNames = snapshotFieldsOf("inventory", "stock")
        val byModel = snapshotFieldsOf(stockModel)
        byNames.assert().isEqualTo(byType)
        byModel.assert().isEqualTo(byType)

        val available = snapshotFieldOf(STOCK, "state.available")
        available.assert().isNotNull()
        available!!.types.assert().containsExactly(QueryValueType.INTEGER)
        available.kind.assert().isEqualTo(QueryValueKind.SCALAR)
        available.sortable.assert().isTrue()
        available.aggregatable.assert().isTrue()
        available.groupable.assert().isTrue()

        // Governed aggregate compiles cleanly without supplying an AccessPolicy.
        val zone = snapshotFieldOf(SHELF, "state.zone")
        zone.assert().isNotNull()
        zone!!.types.assert().containsExactly(QueryValueType.STRING)

        // Sensitivity level is exposed on the public descriptor.
        val phone = snapshotFieldOf(CUSTOMER, "state.phone")
        phone.assert().isNotNull()
        phone!!.sensitivity.assert().isEqualTo(SensitivityLevel.DISPLAY)

        snapshotFieldOf(STOCK, "state.missing").assert().isNull()
    }

    @Test
    fun `snapshotFieldsOf exposes temporal semantics, titles, deprecation, and refuses disabled snapshots`() {
        val tree = WowJson.mapper.readValue(RICH_MANIFEST_JSON, Map::class.java)
        val manifest = ManifestTree.read(tree, ManifestTree.REFUSE)
        val orderType = AggregateType("sales", "order")

        val createdAt = snapshotFieldOf(manifest, orderType, "state.createdAt")
        createdAt.assert().isNotNull()
        createdAt!!.semantic.assert().isEqualTo(Temporal.Epoch.of(TimeUnit.SECONDS))
        createdAt.title.assert().isEqualTo("Created time")
        createdAt.description.assert().isEqualTo("Epoch seconds when the order was created.")

        val legacyCode = snapshotFieldOf(manifest, orderType, "state.legacyCode")
        legacyCode.assert().isNotNull()
        legacyCode!!.deprecated.assert().isTrue()
        legacyCode.deprecationMessage.assert().isNull()

        val first = SnapshotFieldDescriptor(
            path = createdAt.path,
            types = createdAt.types,
            kind = createdAt.kind,
            nullable = createdAt.nullable,
            semantic = createdAt.semantic,
            title = createdAt.title,
            description = createdAt.description,
            scope = createdAt.scope,
            role = createdAt.role,
            filterOperators = createdAt.filterOperators,
            sortable = createdAt.sortable,
            cursorSortable = createdAt.cursorSortable,
            aggregatable = createdAt.aggregatable,
            groupable = createdAt.groupable,
            sensitivity = createdAt.sensitivity,
            deprecated = createdAt.deprecated,
            deprecationMessage = createdAt.deprecationMessage,
            aliases = createdAt.aliases,
            exactNumber = createdAt.exactNumber,
            group = createdAt.group,
        )
        createdAt.assert().isEqualTo(first)
        createdAt.hashCode().assert().isEqualTo(first.hashCode())
        createdAt.assert().isNotEqualTo(legacyCode)
        createdAt.assert().isNotEqualTo("other")
        createdAt.toString().assert().contains("path=state.createdAt")

        assertThrownBy<IllegalStateException> {
            snapshotFieldsOf(manifest, AggregateType("sales", "ephemeral"))
        }.hasMessageContaining("does not enable snapshots")

        assertThrownBy<IllegalStateException> {
            snapshotFieldsOf(manifest, AggregateType("sales", "missing"))
        }.hasMessageContaining("Found: sales.ephemeral, sales.order")
    }

    @Test
    fun `peerContracts, peerContractOf, and defaultTestClassLoader honor context ClassLoader and fallback`() {
        val thread = Thread.currentThread()
        val original = thread.contextClassLoader
        try {
            thread.contextClassLoader = classLoaderWithContract(PEER_CONTRACT_JSON)
            peerContracts().size.assert().isEqualTo(1)
            peerContractOf("catalog").aggregateOf("catalog", "sku").assert().isNotNull()

            thread.contextClassLoader = null
            defaultTestClassLoader().assert().isNotNull()
        } finally {
            thread.contextClassLoader = original
        }
    }

    @Test
    fun `fixtures handle missing fragments, missing contexts, non-ref schemas, and descriptor defaults`() {
        val missingFragmentLoader = classLoaderWithProvider(MissingFragmentProvider::class.java)
        assertThrownBy<IllegalStateException> {
            serviceManifest(classLoader = missingFragmentLoader)
        }.hasMessageContaining("is not on the class path")

        val custom = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "edge",
                    aggregates = listOf(
                        AggregateManifest(name = "plain", state = StateManifest("plain-ref")),
                        AggregateManifest(name = "dangling", state = StateManifest("#/\$defs/Missing")),
                        AggregateManifest(name = "noprops", state = StateManifest("#/\$defs/NoProps")),
                    ),
                ),
            ),
            defs = mapOf("NoProps" to mapOf("type" to "object")),
        )
        custom.aggregateOf("missing-ctx", "plain").assert().isNull()
        custom.stateSchemaOf("edge", "plain").assert().isNull()
        custom.stateSchemaOf("edge", "dangling").assert().isNull()
        custom.statePropertiesOf("edge", "noprops").assert().isEmpty()

        val minimal = SnapshotFieldDescriptor(
            path = "state.code",
            types = setOf(QueryValueType.STRING),
            kind = QueryValueKind.SCALAR,
            nullable = false,
        )
        minimal.assert().isEqualTo(minimal)
        minimal.deprecated.assert().isFalse()
        minimal.toString().assert().contains("path=state.code")

        assertThrownBy<IllegalStateException> {
            snapshotFieldsOf(Manifest(), AggregateType("sales", "order"))
        }.hasMessageContaining("Manifest defines no aggregates")
    }

    private fun classLoaderWithProvider(providerClass: Class<out ModelProvider>): ClassLoader {
        val serviceUrl = memoryUrl("META-INF/services/${ModelProvider::class.java.name}", "${providerClass.name}\n")
        return object : ClassLoader(javaClass.classLoader) {
            override fun getResources(name: String): Enumeration<URL> = when (name) {
                "META-INF/services/${ModelProvider::class.java.name}" -> Collections.enumeration(listOf(serviceUrl))
                else -> super.getResources(name)
            }
        }
    }

    class MissingFragmentProvider : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val context: String = "missing"
        override val fragment: String = "META-INF/wow/manifest/does-not-exist.json"
        override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
    }

    private fun emptyClassLoader(): ClassLoader {
        val emptyService = memoryUrl("META-INF/services/${ModelProvider::class.java.name}", "")
        return object : ClassLoader(javaClass.classLoader) {
            override fun getResources(name: String): Enumeration<URL> = when (name) {
                "META-INF/services/${ModelProvider::class.java.name}" -> Collections.enumeration(listOf(emptyService))
                PeerContracts.RESOURCE -> Collections.emptyEnumeration()
                else -> super.getResources(name)
            }
        }
    }

    private fun classLoaderWithContract(json: String): ClassLoader {
        val contractUrl = memoryUrl(PeerContracts.RESOURCE, json)
        return object : ClassLoader(javaClass.classLoader) {
            override fun getResources(name: String): Enumeration<URL> = when (name) {
                PeerContracts.RESOURCE -> Collections.enumeration(listOf(contractUrl))
                else -> super.getResources(name)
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

    companion object {
        private val PEER_CONTRACT_JSON = """
            {
              "format": 1,
              "contexts": [
                {
                  "name": "catalog",
                  "aggregates": [
                    {
                      "name": "sku",
                      "state": { "schema": "#/${'$'}defs/SkuState" },
                      "snapshot": { "enabled": true },
                      "commands": [],
                      "events": [],
                      "lifecycle": [],
                      "queries": [{ "model": "snapshot", "routes": [] }]
                    }
                  ],
                  "subscriptions": [],
                  "published": [],
                  "errors": []
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "SkuState": {
                  "type": "object",
                  "properties": {
                    "name": { "type": "string" },
                    "price": { "type": "integer" }
                  }
                }
              }
            }
        """.trimIndent()

        private val RICH_MANIFEST_JSON = """
            {
              "format": 1,
              "contexts": [
                {
                  "name": "sales",
                  "aggregates": [
                    {
                      "name": "order",
                      "state": { "schema": "#/${'$'}defs/OrderState" },
                      "snapshot": { "enabled": true },
                      "commands": [],
                      "events": [],
                      "lifecycle": [],
                      "queries": [{ "model": "snapshot", "routes": [] }]
                    },
                    {
                      "name": "ephemeral",
                      "state": { "schema": "#/${'$'}defs/EphemeralState" },
                      "snapshot": { "enabled": false },
                      "commands": [],
                      "events": [],
                      "lifecycle": [],
                      "queries": []
                    }
                  ],
                  "subscriptions": [],
                  "published": [],
                  "errors": []
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "OrderState": {
                  "type": "object",
                  "properties": {
                    "createdAt": {
                      "type": "integer",
                      "format": "int64",
                      "title": "Created time",
                      "description": "Epoch seconds when the order was created.",
                      "x-wow-temporal": { "unit": "seconds" }
                    },
                    "legacyCode": {
                      "type": "string",
                      "deprecated": true
                    }
                  }
                },
                "EphemeralState": {
                  "type": "object",
                  "properties": {
                    "note": { "type": "string" }
                  }
                }
              }
            }
        """.trimIndent()
    }
}
