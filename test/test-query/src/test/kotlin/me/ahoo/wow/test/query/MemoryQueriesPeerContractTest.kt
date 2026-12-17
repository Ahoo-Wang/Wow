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
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.query.dsl.countQuery
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.query.dsl.singleQuery
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.test.query.InventoryModels.Companion.STOCK
import me.ahoo.wow.test.query.InventoryModels.Stock
import me.ahoo.wow.test.sagaSpec
import me.ahoo.wow.test.stateEvent
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader

/**
 * Classpath peer contracts (`META-INF/wow/contract.json`) in [MemoryQueries]: peer contexts merge alongside local
 * `ModelProvider` fragments without colliding, and peer aggregates can be seeded and queried through their `@StateView`
 * classes via [NodeQueryApi].
 */
class MemoryQueriesPeerContractTest {
    @StateView("billing.account")
    data class AccountStateView(val status: String = "", val balance: Int = 0)

    @StateView("billing.wallet")
    data class WalletStateView(val ownerLabel: String = "", val limit: Int = 0)

    @StateView("shipping.shipment")
    data class ShipmentStateView(val region: String = "")

    class OrderPlaced(val accountId: String)

    data class ChargeAccount(val accountId: String, val balance: Int)

    private fun contractDir(root: File, name: String, json: String): File =
        root.resolve(name).apply {
            resolve(PeerContracts.RESOURCE).apply {
                parentFile.mkdirs()
                writeText(json)
            }
        }

    private fun loaderOf(vararg dirs: File): ClassLoader =
        URLClassLoader(dirs.map { it.toURI().toURL() }.toTypedArray(), javaClass.classLoader)

    @Test
    fun `classpath peer contracts should seed and query StateView snapshots with tenant and scope isolation`(
        @TempDir root: File,
    ): Unit = runBlocking {
        val billingDir = contractDir(root, "billing-api", BILLING_CONTRACT)
        val queries = MemoryQueries.of(loaderOf(billingDir))
        val nodeApi: NodeQueryApi = queries

        // Queryable before any snapshot is seeded.
        val emptyAcme = nodeApi.of(Caller.of(tenantId = "acme")).snapshots<AccountStateView>()
        emptyAcme.state("acc-1").assert().isNull()
        emptyAcme.list(listQuery { }).toList().assert().isEmpty()
        emptyAcme.count(countQuery { }).count.assert().isEqualTo(0L)

        queries.snapshot(ACCOUNT, "acc-1", AccountStateView("ACTIVE", 500), tenantId = "acme")
            .snapshots(
                ACCOUNT,
                "acc-2" to AccountStateView("FROZEN", 10),
                "acc-3" to AccountStateView("ACTIVE", 250),
                tenantId = "acme",
            )
            .snapshot(ACCOUNT, "acc-4", AccountStateView("ACTIVE", 900), tenantId = "other")
            .snapshot(WALLET, "w-1", WalletStateView("alice", 100), tenantId = "acme", owner = Scope("alice"))
            .snapshot(WALLET, "w-2", WalletStateView("bob", 200), tenantId = "acme", owner = Scope("bob"))

        val acme = nodeApi.of(Caller.of(tenantId = "acme")).snapshots<AccountStateView>()
        acme.state("acc-1")!!.state.assert().isEqualTo(AccountStateView("ACTIVE", 500))
        acme.state("acc-4").assert().isNull()
        acme.list(listQuery { filter { "state.balance" gt 100 } }).toList().map { it.ref.id to it.state }
            .assert().containsExactlyInAnyOrder(
                "acc-1" to AccountStateView("ACTIVE", 500),
                "acc-3" to AccountStateView("ACTIVE", 250),
            )
        acme.single(singleQuery { filter { "state.status" eq "FROZEN" } })!!.state
            .assert().isEqualTo(AccountStateView("FROZEN", 10))
        acme.count(countQuery { }).count.assert().isEqualTo(3L)

        val other = nodeApi.of(Caller.of(tenantId = "other")).snapshots<AccountStateView>()
        other.count(countQuery { }).count.assert().isEqualTo(1L)
        other.state("acc-4")!!.state.assert().isEqualTo(AccountStateView("ACTIVE", 900))

        // Owner-scoped peer aggregate enforces scope policies.
        val alice = nodeApi.of(Caller.of(tenantId = "acme", scope = Scope("alice"), subject = "alice"))
            .snapshots<WalletStateView>()
        alice.list(listQuery { }).toList().map { it.ref.id }.assert().containsExactly("w-1")
        alice.state("w-2").assert().isNull()

        // Trusted reads see across tenants.
        queries.trusted().snapshots<AccountStateView>().count(countQuery { }).count.assert().isEqualTo(4L)
    }

    @Test
    fun `sagaSpec should read seeded peer StateView snapshots within the event tenant`(@TempDir root: File) {
        val billingDir = contractDir(root, "billing-api", BILLING_CONTRACT)
        val queries = MemoryQueries.of(loaderOf(billingDir))
            .snapshot(ACCOUNT, "acc-1", AccountStateView("ACTIVE", 500), tenantId = "acme")
            .snapshot(ACCOUNT, "acc-1", AccountStateView("ACTIVE", 900), tenantId = "other")
        val saga = ProcessorBinding.saga(
            "BillingSaga",
            "onOrderPlaced",
            OrderPlaced::class.java,
            derives = listOf(ChargeAccount::class.java),
        ) { event: StateEvent<OrderPlaced>, context ->
            val balance = context.queries.snapshots<AccountStateView>().state(event.state.accountId)?.state?.balance
                ?: 0
            listOf(
                CommandRequest.to(
                    ACCOUNT.ref(context.queries.tenantId, event.state.accountId),
                    ChargeAccount(event.state.accountId, balance),
                ),
            )
        }
        sagaSpec(listOf(saga)) {
            givenQueries(queries)
            whenEvent(
                stateEvent(
                    AggregateType("shop", "order").ref("acme", "o-1"),
                    OrderPlaced("acc-1"),
                    ChargeAccount("acc-1", 500),
                ),
            ) {
                expectCommand(ChargeAccount("acc-1", 500), to = ACCOUNT.ref("acme", "acc-1"))
            }
        }
    }

    @Test
    fun `peer contracts colliding with local ModelProvider contexts or repeated contracts should merge cleanly`(
        @TempDir root: File,
    ): Unit = runBlocking {
        // Pure local-context contract (e.g., own *-api jar) is skipped without colliding with InventoryModels.
        val ownApiDir = contractDir(root, "inventory-api", LOCAL_COLLIDING_CONTRACT)
        // Multi-context contract carrying both colliding local context (different/withheld schema) and peer shipping.
        val mixedDir = contractDir(root, "mixed-api", MIXED_LOCAL_AND_SHIPPING_CONTRACT)
        // Two peer jars carrying billing + a future framework error code in top-level errors.
        val billingOne = contractDir(root, "billing-api-1", BILLING_CONTRACT_WITH_FUTURE_ERROR)
        val billingTwo = contractDir(root, "billing-api-2", BILLING_CONTRACT)

        val region = AccessAttribute.single<ShipmentStateView, String>("region", String::class.java)
        val usOnly = accessPolicy<ShipmentStateView> {
            read { region eq "us" }
            write { denyAll() }
        }

        val queries = MemoryQueries.of(
            classLoader = loaderOf(ownApiDir, mixedDir, billingOne, billingTwo),
            access = listOf(usOnly),
        )

        // Local ModelProvider context keeps its full local state class and schema.
        queries.snapshot(STOCK, "mug", Stock(7), tenantId = "acme")
        queries.of(Caller.of(tenantId = "acme")).snapshots<Stock>().state("mug")!!.state.assert().isEqualTo(Stock(7))

        // Peer shipping context survives trimming and enforces AccessPolicy<ShipmentStateView>.
        queries.snapshot(SHIPMENT, "s-us", ShipmentStateView("us"), tenantId = "acme", access = mapOf("region" to "us"))
        queries.snapshot(SHIPMENT, "s-eu", ShipmentStateView("eu"), tenantId = "acme", access = mapOf("region" to "eu"))
        val shipments = queries.of(Caller.of(tenantId = "acme")).snapshots<ShipmentStateView>()
        shipments.list(listQuery { }).toList().map { it.ref.id }.assert().containsExactly("s-us")
        shipments.state("s-eu").assert().isNull()

        // Duplicate peer billing contract is deduplicated cleanly.
        queries.snapshot(ACCOUNT, "acc-1", AccountStateView("ACTIVE", 42), tenantId = "acme")
        queries.of(Caller.of(tenantId = "acme")).snapshots<AccountStateView>().state("acc-1")!!.state
            .assert().isEqualTo(AccountStateView("ACTIVE", 42))
    }

    @Test
    fun `seeding a StateView under a mismatched AggregateType should fail clearly`(@TempDir root: File) {
        val billingDir = contractDir(root, "billing-api", BILLING_CONTRACT)
        val queries = MemoryQueries.of(loaderOf(billingDir))
        assertThrows<IllegalArgumentException> {
            queries.snapshot(WALLET, "w-1", AccountStateView("ACTIVE", 10))
        }.message.assert().contains("billing.account", "billing.wallet")
        assertThrows<IllegalArgumentException> {
            queries.snapshot(AggregateType("billing", "unknown"), "x", AccountStateView("ACTIVE", 10))
        }.message.assert().contains("billing.unknown", PeerContracts.RESOURCE)
    }

    private companion object {
        val ACCOUNT = AggregateType("billing", "account")
        val WALLET = AggregateType("billing", "wallet")
        val SHIPMENT = AggregateType("shipping", "shipment")

        val BILLING_CONTRACT =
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
                    },
                    {
                      "name": "wallet",
                      "state": { "schema": "#/${'$'}defs/billing.wallet" },
                      "commands": [],
                      "events": [],
                      "lifecycle": [],
                      "queries": [{ "model": "snapshot", "routes": [] }],
                      "ownership": "owner"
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
                    "status": { "type": "string" },
                    "balance": { "type": "integer" }
                  },
                  "x-wow-class": "com.example.billing.domain.AbsentAccountState"
                },
                "billing.wallet": {
                  "type": "object",
                  "properties": {
                    "ownerLabel": { "type": "string" },
                    "limit": { "type": "integer" }
                  },
                  "x-wow-class": "com.example.billing.domain.AbsentWalletState"
                }
              }
            }
            """.trimIndent()

        val BILLING_CONTRACT_WITH_FUTURE_ERROR =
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
              "errors": [
                { "code": "wow.future.code", "status": 500, "description": "Future framework error", "retry": "none" }
              ],
              "${'$'}defs": {
                "billing.account": {
                  "type": "object",
                  "properties": {
                    "status": { "type": "string" },
                    "balance": { "type": "integer" }
                  },
                  "x-wow-class": "com.example.billing.domain.AbsentAccountState"
                }
              }
            }
            """.trimIndent()

        val LOCAL_COLLIDING_CONTRACT =
            """
            {
              "format": 1,
              "contexts": [
                {
                  "name": "inventory",
                  "aggregates": [
                    {
                      "name": "stock",
                      "state": { "schema": "#/${'$'}defs/Stock" },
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
                "Stock": { "type": "object" }
              }
            }
            """.trimIndent()

        val MIXED_LOCAL_AND_SHIPPING_CONTRACT =
            """
            {
              "format": 1,
              "contexts": [
                {
                  "name": "inventory",
                  "aggregates": [
                    {
                      "name": "stock",
                      "state": { "schema": "#/${'$'}defs/Stock" },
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
                },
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
                      "ownership": "tenant",
                      "access": [{ "name": "region", "type": "string" }]
                    }
                  ],
                  "subscriptions": [],
                  "published": [],
                  "errors": []
                }
              ],
              "errors": [],
              "${'$'}defs": {
                "Stock": { "type": "object" },
                "shipping.shipment": {
                  "type": "object",
                  "properties": {
                    "region": { "type": "string" }
                  }
                }
              }
            }
            """.trimIndent()
    }
}
