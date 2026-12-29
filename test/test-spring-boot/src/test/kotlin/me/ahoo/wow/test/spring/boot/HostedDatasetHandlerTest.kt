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

package me.ahoo.wow.test.spring.boot

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.Port
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.server.EmptyApp
import me.ahoo.wow.test.server.OpenTill
import me.ahoo.wow.test.server.TELLER
import me.ahoo.wow.test.server.TillSaga
import me.ahoo.wow.test.server.WowServer
import me.ahoo.wow.test.server.eventually
import me.ahoo.wow.test.server.wowServer
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.node.ObjectNode
import java.net.URI

private val SALES = DatasetName.of("retail", "sales")
private const val SALES_TABLE = "sales"

/** The dataset backend of the warehouse and the dataset it hosts: two sales of the tenant `t1`, one of `t2`. */
@Configuration(proxyBeanMethods = false)
class WarehouseSales {
    @Bean
    fun salesStorage(): InMemoryDatasetStorage = InMemoryDatasetStorage().also { storage ->
        storage.put(SALES_TABLE, listOf(sale("s-1", "t1"), sale("s-2", "t1"), sale("s-3", "t2")))
    }

    @Bean
    fun salesDatasets(): QueryDatasets = QueryDatasets(
        listOf(
            QueryDataset.of(SALES) {
                tenant("tenantId")
                identity("id")
                storage(InMemoryDatasetStorage.binding(SALES_TABLE))
                field("id") { types(QueryValueType.STRING) }
                field("tenantId") { types(QueryValueType.STRING) }
            },
        ),
    )

    private fun sale(id: String, tenant: String): ObjectNode =
        WowJson.mapper.createObjectNode().put("id", id).put("tenantId", tenant)
}

/** Where the warehouse is found: at an address nothing listens on, until a test starts it and says where. */
class WarehouseAddress : EndpointResolver {
    @Volatile
    var url: URI = URI.create("http://127.0.0.1:1")

    override suspend fun resolve(context: String, port: Port): URI = url
}

/** The tellers' node with the saga that reads the sales, which has no dataset backend of its own. */
@Configuration(proxyBeanMethods = false)
class TellersReadingSales {
    @Bean
    fun tillSaga(): TillSaga = TillSaga(SALES)

    @Bean
    fun warehouseAddress(): WarehouseAddress = WarehouseAddress()
}

/** A saga that reads a dataset a peer hosts (`wow.peers.<context>.datasets`) through its context's queries. */
class HostedDatasetHandlerTest {
    @Test
    fun `a saga should read a hosted dataset in its commit's tenant alone, once a host that was down serves`(): Unit =
        runBlocking {
            startTellers().use { tellers ->
                val saga = tellers.bean<TillSaga>()
                tellers.openTill("till-1", "t1")
                eventually("the saga is called again while the warehouse is down") { saga.calls.get() >= 2 }
                saga.read.assert().isEmpty()

                startWarehouse().use { warehouse ->
                    tellers.bean<WarehouseAddress>().url = URI.create("http://127.0.0.1:${warehouse.internalPort}")
                    eventually("the saga read the sales for the commit it waited with") { saga.read.containsKey("t1") }
                    saga.read.getValue("t1").assert().containsExactlyInAnyOrder("s-1", "s-2")

                    tellers.openTill("till-2", "t2")
                    eventually("the saga read the sales for the commit of the other tenant") {
                        saga.read.containsKey("t2")
                    }
                    saga.read.getValue("t2").assert().containsExactly("s-3")
                }
            }
        }

    private fun startTellers(): WowServer = wowServer<EmptyApp>(
        "dev",
        properties = mapOf(
            "spring.application.name" to "teller-service",
            "wow.contexts.include" to TELLER,
            "wow.peers.warehouse.contract" to "manifest",
            "wow.peers.warehouse.datasets[0]" to "*",
            // How long the subscription waits between two attempts while a peer is down, short for the test.
            "wow.subscription.systemic.initial-backoff" to "100ms",
            "wow.subscription.systemic.max-backoff" to "500ms",
        ),
        sources = listOf(TellersReadingSales::class.java),
    )

    private fun startWarehouse(): WowServer = wowServer<EmptyApp>(
        "dev",
        properties = mapOf("spring.application.name" to "warehouse-service", "wow.contexts.include" to TELLER),
        sources = listOf(WarehouseSales::class.java),
    )

    private suspend fun WowServer.openTill(id: String, tenantId: String) {
        bean<CommandClient>().of(Caller.of(tenantId = tenantId, subject = "alice"))
            .wait(CommandRequest.of(OpenTill("alice"), aggregateId = id, type = AggregateType(TELLER, "till")))
    }
}
