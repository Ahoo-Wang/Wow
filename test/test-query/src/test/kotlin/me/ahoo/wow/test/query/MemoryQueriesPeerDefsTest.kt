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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.ManifestConflictException
import me.ahoo.wow.manifest.PeerContracts
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader

/**
 * Per-peer `$defs` isolation and peer-context trimming in [MemoryQueries]: peer contracts carrying differing framework
 * schemas (such as `wow.schedule.EnableJob`) or colliding shared value-object `$defs` resolve their own `$defs`
 * independently of local fragments and other peer contracts without throwing [ManifestConflictException], while
 * local-to-local `$defs` conflicts still fail.
 */
class MemoryQueriesPeerDefsTest {
    data class Tag(val label: String = "")

    data class LegacyTag(val oldCode: Int = 0)

    data class BinState(val tag: Tag = Tag())

    data class Meta(val tier: String = "")

    data class LegacyMeta(val level: Int = 0)

    @StateView("billing.account")
    data class TaggedAccountView(val status: String = "", val tag: LegacyTag = LegacyTag())

    @StateView("billing.account")
    data class MetaAccountView(val meta: Meta = Meta())

    @StateView("shipping.shipment")
    data class MetaShipmentView(val meta: LegacyMeta = LegacyMeta())

    class LocalScheduledModels : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val context: String = "warehouse"
        override val fragment: String = "META-INF/wow/manifest/test-query-scheduled.json"

        override fun models(dependencies: Dependencies): List<AggregateModel<*>> =
            listOf(aggregate<BinState>("warehouse", "bin") { initial { BinState() } })
    }

    class LocalAlphaModels : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val context: String = "alpha"
        override val fragment: String = "META-INF/wow/manifest/test-query-alpha.json"

        override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
    }

    class LocalBetaModels : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val context: String = "beta"
        override val fragment: String = "META-INF/wow/manifest/test-query-beta.json"

        override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
    }

    private fun contractDir(root: File, name: String, json: String): File =
        root.resolve(name).apply {
            resolve(PeerContracts.RESOURCE).apply {
                parentFile.mkdirs()
                writeText(json)
            }
        }

    private fun localDir(
        root: File,
        name: String,
        fragments: Map<String, String>,
        vararg providers: Class<out ModelProvider>,
    ): File = root.resolve(name).apply {
        fragments.forEach { (resource, json) ->
            resolve(resource).apply {
                parentFile.mkdirs()
                writeText(json)
            }
        }
        resolve("META-INF/services/${ModelProvider::class.java.name}").apply {
            parentFile.mkdirs()
            writeText(providers.joinToString("\n") { it.name })
        }
    }

    private fun loaderOf(vararg dirs: File): ClassLoader =
        URLClassLoader(dirs.map { it.toURI().toURL() }.toTypedArray(), javaClass.classLoader)

    @Test
    fun `peer contract with differing framework and shared state defs should isolate peer defs from local defs`(
        @TempDir root: File,
    ): Unit = runBlocking {
        val local = localDir(
            root,
            "local-warehouse",
            mapOf("META-INF/wow/manifest/test-query-scheduled.json" to LOCAL_SCHEDULED_FRAGMENT),
            LocalScheduledModels::class.java,
        )
        val peer = contractDir(root, "billing-peer", PEER_BILLING_WITH_CONFLICTING_DEFS)

        val queries = MemoryQueries.of(loaderOf(local, peer))
            .snapshot(BIN, "b-1", BinState(Tag("vip")), tenantId = "acme")
            .snapshot(ACCOUNT, "acc-1", TaggedAccountView("ACTIVE", LegacyTag(42)), tenantId = "acme")

        val acme = queries.of(Caller.of(tenantId = "acme"))
        val bins = acme.snapshots<BinState>()
        bins.list(listQuery { filter { "state.tag.label" eq "vip" } })
            .toList()
            .map { it.ref.id }
            .assert()
            .containsExactly("b-1")
        assertThrows<WowProblemException> {
            bins.list(listQuery { filter { "state.tag.oldCode" eq 42 } }).toList()
        }

        // Peer resolves its own shared.Tag (`oldCode`) instead of being overwritten by local shared.Tag (`label`).
        val accounts = acme.snapshots<TaggedAccountView>()
        accounts.list(listQuery { filter { "state.tag.oldCode" eq 42 } })
            .toList()
            .map { it.ref.id }
            .assert()
            .containsExactly("acc-1")
        assertThrows<WowProblemException> {
            accounts.list(listQuery { filter { "state.tag.label" eq "vip" } }).toList()
        }
    }

    @Test
    fun `two peer contracts with colliding shared defs should each resolve their own defs`(
        @TempDir root: File,
    ): Unit = runBlocking {
        val peerOne = contractDir(root, "billing-peer", PEER_ONE_WITH_SHARED_META)
        val peerTwo = contractDir(root, "shipping-peer", PEER_TWO_WITH_DIFFERING_META)

        val queries = MemoryQueries.of(loaderOf(peerOne, peerTwo))
            .snapshot(ACCOUNT, "acc-1", MetaAccountView(Meta("gold")), tenantId = "acme")
            .snapshot(SHIPMENT, "s-1", MetaShipmentView(LegacyMeta(3)), tenantId = "acme")

        val acme = queries.of(Caller.of(tenantId = "acme"))
        val accounts = acme.snapshots<MetaAccountView>()
        accounts.list(listQuery { filter { "state.meta.tier" eq "gold" } })
            .toList()
            .map { it.ref.id }
            .assert()
            .containsExactly("acc-1")
        assertThrows<WowProblemException> {
            accounts.list(listQuery { filter { "state.meta.level" eq 3 } }).toList()
        }

        // Second peer resolves its own shared.Meta (`level`) instead of inheriting first peer's shared.Meta (`tier`).
        val shipments = acme.snapshots<MetaShipmentView>()
        shipments.list(listQuery { filter { "state.meta.level" eq 3 } })
            .toList()
            .map { it.ref.id }
            .assert()
            .containsExactly("s-1")
        assertThrows<WowProblemException> {
            shipments.list(listQuery { filter { "state.meta.tier" eq "gold" } }).toList()
        }
    }

    @Test
    fun `conflicting defs between two local ModelProvider fragments should still fail with ManifestConflictException`(
        @TempDir root: File,
    ) {
        val local = localDir(
            root,
            "local-conflict",
            mapOf(
                "META-INF/wow/manifest/test-query-alpha.json" to LOCAL_ALPHA_FRAGMENT,
                "META-INF/wow/manifest/test-query-beta.json" to LOCAL_BETA_FRAGMENT,
            ),
            LocalAlphaModels::class.java,
            LocalBetaModels::class.java,
        )
        assertThrows<ManifestConflictException> {
            MemoryQueries.of(loaderOf(local))
        }.message.assert().contains("shared.Conflict")
    }

    private companion object {
        val BIN = AggregateType("warehouse", "bin")
        val ACCOUNT = AggregateType("billing", "account")
        val SHIPMENT = AggregateType("shipping", "shipment")

        val LOCAL_SCHEDULED_FRAGMENT =
            """
            {
              "format": 1,
              "contexts": [
                {
                  "name": "warehouse",
                  "aggregates": [
                    {
                      "name": "bin",
                      "state": { "schema": "#/${'$'}defs/warehouse.bin" },
                      "commands": [],
                      "events": [],
                      "lifecycle": [],
                      "queries": [{ "model": "snapshot", "routes": [] }],
                      "ownership": "tenant"
                    }
                  ],
                  "subscriptions": [],
                  "published": [],
                  "errors": [],
                  "commands": [
                    {
                      "name": "wow.schedule.EnableJob",
                      "aliases": [],
                      "schema": "#/${'$'}defs/wow.schedule.EnableJob",
                      "creation": "none",
                      "routes": [
                        { "method": "POST", "path": "/warehouse/schedule/{id}/wow.schedule.enable-job" }
                      ],
                      "system": true
                    }
                  ]
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "warehouse.bin": {
                  "type": "object",
                  "properties": {
                    "tag": { "${'$'}ref": "#/${'$'}defs/shared.Tag" }
                  }
                },
                "shared.Tag": {
                  "type": "object",
                  "properties": {
                    "label": { "type": "string" }
                  }
                },
                "wow.schedule.EnableJob": {
                  "type": "object",
                  "properties": {
                    "reason": { "type": "string" }
                  }
                }
              }
            }
            """.trimIndent()

        val PEER_BILLING_WITH_CONFLICTING_DEFS =
            """
            {
              "format": 1,
              "service": { "name": "billing-service" },
              "contexts": [
                {
                  "name": "billing",
                  "aggregates": [
                    {
                      "name": "account",
                      "state": { "schema": "#/${'$'}defs/billing.account" },
                      "commands": [
                        {
                          "name": "Activate",
                          "aliases": [],
                          "schema": "#/${'$'}defs/billing.account.Activate",
                          "creation": "none",
                          "routes": [{ "method": "PUT", "path": "/billing/account/{id}/activate" }]
                        }
                      ],
                      "events": [
                        {
                          "name": "Activated",
                          "aliases": [],
                          "revision": 1,
                          "schema": "#/${'$'}defs/billing.account.Activated"
                        }
                      ],
                      "lifecycle": [],
                      "queries": [
                        {
                          "model": "snapshot",
                          "routes": [{ "method": "POST", "path": "/billing/account/snapshot/list" }]
                        }
                      ],
                      "ownership": "tenant"
                    }
                  ],
                  "subscriptions": [],
                  "published": [
                    {
                      "aggregate": "account",
                      "topic": "wow.billing.account.state",
                      "includeState": true
                    }
                  ],
                  "errors": [],
                  "commands": [
                    {
                      "name": "wow.schedule.EnableJob",
                      "aliases": [],
                      "schema": "#/${'$'}defs/wow.schedule.EnableJob",
                      "creation": "none",
                      "routes": [
                        { "method": "POST", "path": "/billing/schedule/{id}/wow.schedule.enable-job" }
                      ],
                      "system": true
                    }
                  ]
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "billing.account": {
                  "type": "object",
                  "properties": {
                    "status": { "type": "string" },
                    "tag": { "${'$'}ref": "#/${'$'}defs/shared.Tag" }
                  }
                },
                "billing.account.Activate": {
                  "type": "object",
                  "properties": { "note": { "type": "string" } }
                },
                "billing.account.Activated": {
                  "type": "object",
                  "properties": { "note": { "type": "string" } }
                },
                "shared.Tag": {
                  "type": "object",
                  "properties": {
                    "oldCode": { "type": "integer" }
                  }
                },
                "wow.schedule.EnableJob": {
                  "type": "object",
                  "properties": {
                    "legacyFlag": { "type": "boolean" }
                  }
                }
              }
            }
            """.trimIndent()

        val PEER_ONE_WITH_SHARED_META =
            """
            {
              "format": 1,
              "service": { "name": "billing-service" },
              "contexts": [
                {
                  "name": "billing",
                  "aggregates": [
                    {
                      "name": "account",
                      "state": { "schema": "#/${'$'}defs/billing.account" },
                      "commands": [],
                      "events": [],
                      "lifecycle": [],
                      "queries": [{ "model": "snapshot", "routes": [] }],
                      "ownership": "tenant"
                    }
                  ],
                  "subscriptions": [],
                  "published": [],
                  "errors": [],
                  "commands": [
                    {
                      "name": "wow.schedule.EnableJob",
                      "aliases": [],
                      "schema": "#/${'$'}defs/wow.schedule.EnableJob",
                      "creation": "none",
                      "routes": [
                        { "method": "POST", "path": "/billing/schedule/{id}/wow.schedule.enable-job" }
                      ],
                      "system": true
                    }
                  ]
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "billing.account": {
                  "type": "object",
                  "properties": {
                    "meta": { "${'$'}ref": "#/${'$'}defs/shared.Meta" }
                  }
                },
                "shared.Meta": {
                  "type": "object",
                  "properties": {
                    "tier": { "type": "string" }
                  }
                },
                "wow.schedule.EnableJob": {
                  "type": "object",
                  "properties": {
                    "v1": { "type": "string" }
                  }
                }
              }
            }
            """.trimIndent()

        val PEER_TWO_WITH_DIFFERING_META =
            """
            {
              "format": 1,
              "service": { "name": "shipping-service" },
              "contexts": [
                {
                  "name": "shipping",
                  "aggregates": [
                    {
                      "name": "shipment",
                      "state": { "schema": "#/${'$'}defs/shipping.shipment" },
                      "commands": [],
                      "events": [],
                      "lifecycle": [],
                      "queries": [{ "model": "snapshot", "routes": [] }],
                      "ownership": "tenant"
                    }
                  ],
                  "subscriptions": [],
                  "published": [],
                  "errors": [],
                  "commands": [
                    {
                      "name": "wow.schedule.EnableJob",
                      "aliases": [],
                      "schema": "#/${'$'}defs/wow.schedule.EnableJob",
                      "creation": "none",
                      "routes": [
                        { "method": "POST", "path": "/shipping/schedule/{id}/wow.schedule.enable-job" }
                      ],
                      "system": true
                    }
                  ]
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "shipping.shipment": {
                  "type": "object",
                  "properties": {
                    "meta": { "${'$'}ref": "#/${'$'}defs/shared.Meta" }
                  }
                },
                "shared.Meta": {
                  "type": "object",
                  "properties": {
                    "level": { "type": "integer" }
                  }
                },
                "wow.schedule.EnableJob": {
                  "type": "object",
                  "properties": {
                    "v2": { "type": "boolean" }
                  }
                }
              }
            }
            """.trimIndent()

        val LOCAL_ALPHA_FRAGMENT =
            """
            {
              "format": 1,
              "contexts": [
                {
                  "name": "alpha",
                  "aggregates": [
                    {
                      "name": "item",
                      "state": { "schema": "#/${'$'}defs/alpha.item" },
                      "commands": [],
                      "events": [],
                      "lifecycle": [],
                      "queries": [{ "model": "snapshot", "routes": [] }],
                      "ownership": "tenant"
                    }
                  ],
                  "subscriptions": [],
                  "published": [],
                  "errors": []
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "alpha.item": {
                  "type": "object",
                  "properties": {
                    "shared": { "${'$'}ref": "#/${'$'}defs/shared.Conflict" }
                  }
                },
                "shared.Conflict": {
                  "type": "object",
                  "properties": { "a": { "type": "string" } }
                }
              }
            }
            """.trimIndent()

        val LOCAL_BETA_FRAGMENT =
            """
            {
              "format": 1,
              "contexts": [
                {
                  "name": "beta",
                  "aggregates": [
                    {
                      "name": "item",
                      "state": { "schema": "#/${'$'}defs/beta.item" },
                      "commands": [],
                      "events": [],
                      "lifecycle": [],
                      "queries": [{ "model": "snapshot", "routes": [] }],
                      "ownership": "tenant"
                    }
                  ],
                  "subscriptions": [],
                  "published": [],
                  "errors": []
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "beta.item": {
                  "type": "object",
                  "properties": {
                    "shared": { "${'$'}ref": "#/${'$'}defs/shared.Conflict" }
                  }
                },
                "shared.Conflict": {
                  "type": "object",
                  "properties": { "b": { "type": "integer" } }
                }
              }
            }
            """.trimIndent()
    }
}
