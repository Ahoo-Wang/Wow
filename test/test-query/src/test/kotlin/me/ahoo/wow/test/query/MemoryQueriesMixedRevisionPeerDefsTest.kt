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
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.query.schema.QuerySchemaException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader

/**
 * Mixed schema generator revision 2 + revision 3 `$defs` isolation across local and peer contracts in [MemoryQueries]
 * (#11544), including colliding union/nested/recursive `$defs`, local prefix-collision avoidance, and fail-closed
 * isolation for dangling peer `$ref`s.
 */
class MemoryQueriesMixedRevisionPeerDefsTest {
    data class Rev3Money(val minorUnits: Int = 0)

    data class Rev2Money(val amount: String = "")

    data class Rev3Card(val kind: String = "card", val network: String = "")

    data class Rev2Card(val kind: String = "card", val legacyToken: String = "")

    data class Rev3OrderState(val money: Rev3Money = Rev3Money(), val payment: Rev3Card = Rev3Card())

    @StateView("billing.invoice")
    data class Rev2InvoiceView(val money: Rev2Money = Rev2Money(), val payment: Rev2Card = Rev2Card())

    data class Rev3ShipmentState(val money: Rev3Money = Rev3Money(), val payment: Rev3Card = Rev3Card())

    @StateView("billing.account")
    data class LegacyAccountView(val tag: LegacyTag = LegacyTag())

    data class LegacyTag(val oldCode: Int = 0)

    @StateView("broken.record")
    data class BrokenRecordView(val secret: Map<String, Any?> = emptyMap())

    class LocalRev3Models : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val context: String = "orders"
        override val fragment: String = "META-INF/wow/manifest/test-query-rev3-orders.json"

        override fun models(dependencies: Dependencies): List<AggregateModel<*>> =
            listOf(aggregate<Rev3OrderState>("orders", "order") { initial { Rev3OrderState() } })
    }

    class LocalPeerPrefixModels : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val context: String = "ledger"
        override val fragment: String = "META-INF/wow/manifest/test-query-peer-prefix.json"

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
    fun `mixed schema generator revision 2 and 3 defs across local and two peers should resolve independently (#11544)`(
        @TempDir root: File,
    ): Unit = runBlocking {
        val local = localDir(
            root,
            "local-orders-rev3",
            mapOf("META-INF/wow/manifest/test-query-rev3-orders.json" to LOCAL_REV3_ORDERS_FRAGMENT),
            LocalRev3Models::class.java,
        )
        val peerRev2 = contractDir(root, "billing-peer-rev2", PEER_REV2_BILLING_CONTRACT)
        val peerRev3 = contractDir(
            root,
            "shipping-peer-rev3",
            peerRev3ShippingContract(Rev3ShipmentState::class.java.name),
        )

        val orderState = Rev3OrderState(Rev3Money(1500), Rev3Card("card", "visa"))
        val invoiceView = Rev2InvoiceView(Rev2Money("15.00"), Rev2Card("card", "tok-9"))
        val shipmentState = Rev3ShipmentState(Rev3Money(2500), Rev3Card("card", "mc"))

        val queries = MemoryQueries.of(loaderOf(local, peerRev2, peerRev3))
            .snapshot(ORDER, "o-1", orderState, tenantId = "acme")
            .snapshot(INVOICE, "inv-1", invoiceView, tenantId = "acme")
            .snapshot(SHIPMENT, "s-1", shipmentState, tenantId = "acme")

        val acme = queries.of(Caller.of(tenantId = "acme"))

        // Local rev 3 resolves its canonical shared.Money (`minorUnits`) and union with x-wow-type-id (`network`).
        val orders = acme.snapshots<Rev3OrderState>()
        orders.list(listQuery { filter { "state.money.minorUnits" eq 1500 } })
            .toList().map { it.ref.id }.assert().containsExactly("o-1")
        orders.list(listQuery { filter { "state.payment.network" eq "visa" } })
            .toList().map { it.ref.id }.assert().containsExactly("o-1")
        assertThrows<WowProblemException> {
            orders.list(listQuery { filter { "state.money.amount" eq "15.00" } }).toList()
        }

        // Peer 1 (rev 2) resolves its legacy shared.Money (`amount`) and legacy union (`legacyToken`).
        val invoices = acme.snapshots<Rev2InvoiceView>()
        invoices.list(listQuery { filter { "state.money.amount" eq "15.00" } })
            .toList().map { it.ref.id }.assert().containsExactly("inv-1")
        invoices.list(listQuery { filter { "state.payment.legacyToken" eq "tok-9" } })
            .toList().map { it.ref.id }.assert().containsExactly("inv-1")
        assertThrows<WowProblemException> {
            invoices.list(listQuery { filter { "state.money.minorUnits" eq 1500 } }).toList()
        }
        assertThrows<WowProblemException> {
            invoices.list(listQuery { filter { "state.payment.network" eq "visa" } }).toList()
        }

        // Peer 2 (rev 3) resolves its own shared.Money (`minorUnits`), union (`network`), AND x-wow-class state type.
        val shipments = acme.snapshots<Rev3ShipmentState>()
        shipments.list(listQuery { filter { "state.money.minorUnits" eq 2500 } })
            .toList().map { it.ref.id }.assert().containsExactly("s-1")
        shipments.list(listQuery { filter { "state.payment.network" eq "mc" } })
            .toList().map { it.ref.id }.assert().containsExactly("s-1")
        assertThrows<WowProblemException> {
            shipments.list(listQuery { filter { "state.money.amount" eq "15.00" } }).toList()
        }
        assertThrows<WowProblemException> {
            shipments.list(listQuery { filter { "state.payment.legacyToken" eq "tok-9" } }).toList()
        }
    }

    @Test
    fun `peer defs isolation should avoid local prefix collisions and never borrow local defs for dangling peer refs`(
        @TempDir root: File,
    ): Unit = runBlocking {
        val local = localDir(
            root,
            "local-prefix",
            mapOf("META-INF/wow/manifest/test-query-peer-prefix.json" to LOCAL_PEER_PREFIX_FRAGMENT),
            LocalPeerPrefixModels::class.java,
        )
        val validPeer = contractDir(root, "billing-peer", PEER_ACCOUNT_CONTRACT)
        val danglingPeer = contractDir(root, "broken-peer", PEER_WITH_DANGLING_REF_TO_LOCAL_KEY)

        val queries = MemoryQueries.of(loaderOf(local, validPeer, danglingPeer))
            .snapshot(ACCOUNT, "acc-1", LegacyAccountView(LegacyTag(7)), tenantId = "acme")
            .snapshot(BROKEN_RECORD, "br-1", BrokenRecordView(mapOf("code" to "x")), tenantId = "acme")

        val acme = queries.of(Caller.of(tenantId = "acme"))
        acme.snapshots<LegacyAccountView>()
            .list(listQuery { filter { "state.tag.oldCode" eq 7 } })
            .toList().map { it.ref.id }.assert().containsExactly("acc-1")

        // Dangling peer ref `#/$defs/shared.LocalOnly` must fail closed instead of resolving local's `shared.LocalOnly`.
        val failure = assertThrows<WowProblemException> {
            acme.snapshots<BrokenRecordView>()
                .list(listQuery { filter { "state.secret.code" eq "x" } })
                .toList()
        }
        failure.cause.assert().isInstanceOf(QuerySchemaException::class.java)
        failure.cause!!.message.assert().contains("shared.LocalOnly", "names no definition")
    }

    private companion object {
        val ORDER = AggregateType("orders", "order")
        val INVOICE = AggregateType("billing", "invoice")
        val SHIPMENT = AggregateType("shipping", "shipment")
        val ACCOUNT = AggregateType("billing", "account")
        val BROKEN_RECORD = AggregateType("broken", "record")

        val LOCAL_REV3_ORDERS_FRAGMENT =
            """
            {
              "format": 1,
              "contexts": [
                {
                  "name": "orders",
                  "aggregates": [
                    {
                      "name": "order",
                      "state": { "schema": "#/${'$'}defs/orders.order" },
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
                "orders.order": {
                  "type": "object",
                  "properties": {
                    "money": { "${'$'}ref": "#/${'$'}defs/shared.Money" },
                    "payment": { "${'$'}ref": "#/${'$'}defs/shared.PaymentMethod" }
                  }
                },
                "shared.Money": {
                  "type": "object",
                  "properties": {
                    "minorUnits": { "type": "integer" }
                  }
                },
                "shared.PaymentMethod": {
                  "x-wow-type-id": { "property": "kind" },
                  "oneOf": [
                    { "${'$'}ref": "#/${'$'}defs/shared.Card" }
                  ]
                },
                "shared.Card": {
                  "type": "object",
                  "properties": {
                    "kind": { "type": "string", "const": "card" },
                    "network": { "type": "string" }
                  }
                }
              }
            }
            """.trimIndent()

        val PEER_REV2_BILLING_CONTRACT =
            """
            {
              "format": 1,
              "service": { "name": "billing-service" },
              "contexts": [
                {
                  "name": "billing",
                  "aggregates": [
                    {
                      "name": "invoice",
                      "state": { "schema": "#/${'$'}defs/billing.invoice" },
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
                "billing.invoice": {
                  "type": "object",
                  "properties": {
                    "money": { "${'$'}ref": "#/${'$'}defs/shared.Money" },
                    "payment": { "${'$'}ref": "#/${'$'}defs/shared.PaymentMethod" },
                    "next": { "${'$'}ref": "#/${'$'}defs/shared.Node" }
                  }
                },
                "shared.Money": {
                  "type": "object",
                  "properties": {
                    "amount": { "type": "string" }
                  }
                },
                "shared.PaymentMethod": {
                  "oneOf": [
                    { "${'$'}ref": "#/${'$'}defs/shared.Card" }
                  ]
                },
                "shared.Card": {
                  "type": "object",
                  "properties": {
                    "kind": { "type": "string", "const": "card" },
                    "legacyToken": { "type": "string" }
                  }
                },
                "shared.Node": {
                  "type": "object",
                  "properties": {
                    "child": { "${'$'}ref": "#/${'$'}defs/shared.Node" }
                  }
                }
              }
            }
            """.trimIndent()

        fun peerRev3ShippingContract(stateClassName: String): String =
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
                  "errors": []
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "shipping.shipment": {
                  "type": "object",
                  "x-wow-class": "$stateClassName",
                  "properties": {
                    "money": { "${'$'}ref": "#/${'$'}defs/shared.Money" },
                    "payment": { "${'$'}ref": "#/${'$'}defs/shared.PaymentMethod" }
                  }
                },
                "shared.Money": {
                  "type": "object",
                  "properties": {
                    "minorUnits": { "type": "integer" }
                  }
                },
                "shared.PaymentMethod": {
                  "x-wow-type-id": { "property": "kind" },
                  "oneOf": [
                    { "${'$'}ref": "#/${'$'}defs/shared.Card" }
                  ]
                },
                "shared.Card": {
                  "type": "object",
                  "properties": {
                    "kind": { "type": "string", "const": "card" },
                    "network": { "type": "string" }
                  }
                }
              }
            }
            """.trimIndent()

        val LOCAL_PEER_PREFIX_FRAGMENT =
            """
            {
              "format": 1,
              "contexts": [
                {
                  "name": "ledger",
                  "aggregates": [
                    {
                      "name": "entry",
                      "state": { "schema": "#/${'$'}defs/${'$'}peer.0.billing.account" },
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
                "${'$'}peer.0.billing.account": {
                  "type": "object",
                  "properties": {
                    "localOnly": { "${'$'}ref": "#/${'$'}defs/shared.LocalOnly" }
                  }
                },
                "shared.LocalOnly": {
                  "type": "object",
                  "properties": {
                    "code": { "type": "string" }
                  }
                }
              }
            }
            """.trimIndent()

        val PEER_ACCOUNT_CONTRACT =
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
                  "errors": []
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "billing.account": {
                  "type": "object",
                  "properties": {
                    "tag": { "${'$'}ref": "#/${'$'}defs/shared.Tag" }
                  }
                },
                "shared.Tag": {
                  "type": "object",
                  "properties": {
                    "oldCode": { "type": "integer" }
                  }
                }
              }
            }
            """.trimIndent()

        val PEER_WITH_DANGLING_REF_TO_LOCAL_KEY =
            """
            {
              "format": 1,
              "service": { "name": "broken-service" },
              "contexts": [
                {
                  "name": "broken",
                  "aggregates": [
                    {
                      "name": "record",
                      "state": { "schema": "#/${'$'}defs/broken.record" },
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
                "broken.record": {
                  "type": "object",
                  "properties": {
                    "secret": { "${'$'}ref": "#/${'$'}defs/shared.LocalOnly" }
                  }
                }
              }
            }
            """.trimIndent()
    }
}
