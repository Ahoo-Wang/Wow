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

package me.ahoo.wow.spring.boot.query

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.datasets
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.read.TenantQueryApi
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.node.ObjectNode
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicInteger

private val SALES = DatasetName.of("retail", "sales")
private const val SALES_TABLE = "sales"

/** The service that reads the dataset: the test hosts' own name. */
private const val READER = "bank-service"

/** A `DISPLAY` value of each sale, as it is stored. */
private const val PHONE = "13800001234"

private fun sale(id: String, tenant: String): ObjectNode =
    WowJson.mapper.createObjectNode().put("id", id).put("tenant_id", tenant).put("phone", PHONE)

private fun salesDataset(): QueryDataset = QueryDataset.parse(
    SALES,
    """
    {
      "title": "Sales",
      "identity": "id",
      "scope": { "tenant": "tenant_id" },
      "storage": { "table": "$SALES_TABLE" },
      "fields": {
        "id": { "types": ["string"], "nullable": false },
        "tenant_id": { "types": ["string"], "nullable": false },
        "phone": { "types": ["string"], "sensitive": { "level": "display", "keepSuffix": 4 } }
      }
    }
    """.trimIndent(),
)

/** A node's dataset backend and the dataset it serves: two sales of the tenant `t1`, one of `t2`. */
@Configuration(proxyBeanMethods = false)
class ServedSales {
    @Bean
    fun salesStorage(): InMemoryDatasetStorage = InMemoryDatasetStorage().also { storage ->
        storage.put(SALES_TABLE, listOf(sale("s-2", "t1"), sale("s-1", "t1"), sale("s-3", "t2")))
    }

    @Bean
    fun salesDatasets(): QueryDatasets = QueryDatasets(listOf(salesDataset()))
}

/** A dataset declaration without a local dataset backend, as classpath dataset files on a backend-less service are. */
@Configuration(proxyBeanMethods = false)
class DeclaredSalesOnly {
    @Bean
    fun salesDatasets(): QueryDatasets = QueryDatasets(listOf(salesDataset()))
}

/** Dataset bindings whose next commit-phase gateway build can be armed to fail after validation succeeds (#9821). */
class FailingCommitBindings(private val delegate: InMemoryDatasetStorage) :
    QueryBindings<QueryDataset>,
    QueryDatasetSources by delegate {
    private val remainingBeforeFail = AtomicInteger(0)

    /** Succeeds once for `validate`, then throws during `apply` (commit phase) to evict the gateway. */
    fun armNextCommitFailure() {
        remainingBeforeFail.set(2)
    }

    override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend>? {
        if (remainingBeforeFail.decrementAndGet() == 0) {
            throw IllegalStateException("gateway build failed")
        }
        return delegate.binding(key)
    }
}

/** A node with a dataset backend whose bindings can fail a commit-phase gateway replacement. */
@Configuration(proxyBeanMethods = false)
class FailingReplaceSales {
    @Bean
    fun failingBindings(): FailingCommitBindings = FailingCommitBindings(
        InMemoryDatasetStorage().also { storage ->
            storage.put(SALES_TABLE, listOf(sale("own", "t1")))
        },
    )

    @Bean
    fun salesDatasets(): QueryDatasets = QueryDatasets(listOf(salesDataset()))
}

/** Counting loopback proxy in front of a warehouse's internal port, proving exact HTTP traffic to the peer. */
private class CountingRelay(targetPort: Int) : AutoCloseable {
    val requests = AtomicInteger()
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            requests.incrementAndGet()
            val body = exchange.requestBody.readAllBytes()
            val builder = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:$targetPort${exchange.requestURI}"),
            ).method(exchange.requestMethod, HttpRequest.BodyPublishers.ofByteArray(body))
            exchange.requestHeaders.forEach { (name, values) ->
                if (name.lowercase() !in HOP_BY_HOP) {
                    values.forEach { builder.header(name, it) }
                }
            }
            val upstream = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
            upstream.headers().map().forEach { (name, values) ->
                if (name.lowercase() !in HOP_BY_HOP) {
                    values.forEach { exchange.responseHeaders.add(name, it) }
                }
            }
            val bytes = upstream.body()
            exchange.sendResponseHeaders(upstream.statusCode(), bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    override fun close() {
        server.stop(0)
        client.close()
    }

    private companion object {
        val HOP_BY_HOP = setOf(
            "host",
            "content-length",
            "connection",
            "upgrade",
            "http2-settings",
            "te",
            "transfer-encoding",
            "keep-alive",
        )
    }
}

/**
 * A dataset read from the peer that hosts it (`wow.peers.<context>.datasets`): a reader without a dataset backend, and
 * the warehouse, whose service serves the dataset `retail.sales` though the context `retail` is neither's.
 */
class HostedDatasetQueryTest {
    private fun startWarehouse(vararg properties: Pair<String, Any>): Host = startHost(
        "spring.application.name" to "warehouse-service",
        *properties,
        sources = listOf(HostTestApp::class.java, ServedSales::class.java),
    )

    /** A host that lists [warehouse] as the host of every dataset, itself of [sources] beside the application. */
    private fun startReader(warehouse: Host, vararg sources: Class<*>): Host =
        startReaderAt("http://127.0.0.1:${warehouse.internalPort}", *sources)

    private fun startReaderAt(url: String, vararg sources: Class<*>): Host = startHost(
        "wow.peers.warehouse.url" to url,
        "wow.peers.warehouse.contract" to "manifest",
        "wow.peers.warehouse.datasets[0]" to "*",
        sources = listOf(HostTestApp::class.java, *sources),
    )

    private val Host.api: TenantQueryApi get() = context.getBean(NodeQueryApi::class.java) as TenantQueryApi

    private fun Host.asService(tenantId: String): Queries = api.of(Caller.ofService(READER, tenantId))

    private val byId = ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("id"), Sort.Direction.ASC)))

    private fun Queries.sales(): List<ObjectNode> = runBlocking { datasets<ObjectNode>(SALES).list(byId).toList() }

    private fun List<ObjectNode>.ids(): List<String> = map { it["id"].asString() }

    @Test
    fun `a service should read of a hosted dataset the rows of its caller's tenant alone`() {
        startWarehouse().use { warehouse ->
            startReader(warehouse).use { reader ->
                reader.asService("t1").sales().ids().assert().containsExactly("s-1", "s-2")
                reader.asService("t2").sales().ids().assert().containsExactly("s-3")
                reader.asService("t3").sales().assert().isEmpty()
            }
        }
    }

    @Test
    fun `a stream of a hosted dataset should read every row in order, past what a list holds`() {
        startWarehouse().use { warehouse ->
            val ids = (1..ROWS).map { "s-%04d".format(it) }
            warehouse.context.getBean(InMemoryDatasetStorage::class.java).put(
                SALES_TABLE,
                ids.reversed().flatMap { listOf(sale(it, "t1"), sale("other-$it", "t2")) },
            )
            startReader(warehouse).use { reader ->
                val read = runBlocking { reader.asService("t1").datasets<ObjectNode>(SALES).stream(byId).toList() }
                read.map { it.row }.ids().assert().isEqualTo(ids)
            }
        }
    }

    @Test
    fun `a host whose callers may not read the dataset should refuse with 403`() {
        startWarehouse("wow.callers.$READER.reads[0]" to "bank.*").use { warehouse ->
            startReader(warehouse).use { reader ->
                val refused = assertThrows<WowProblemException> { reader.asService("t1").sales() }
                refused.status.assert().isEqualTo(403)
                refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            }
        }
    }

    @Test
    fun `a host that shares its DISPLAY values should answer a revealing read raw, and any other masked`() {
        startWarehouse().use { warehouse ->
            startReader(warehouse).use { reader ->
                reader.api.tenant("t1").revealed().sales().map { it["phone"].asString() }.distinct()
                    .assert().containsExactly(PHONE)
                reader.api.tenant("t1").sales().map { it["phone"].asString() }.assert().hasSize(2).doesNotContain(PHONE)
            }
        }
    }

    @Test
    fun `a host that shares no DISPLAY value should refuse a revealing read with 403, telling no value`() {
        startWarehouse("wow.query.sensitivity.display-shared" to false).use { warehouse ->
            startReader(warehouse).use { reader ->
                val refused = assertThrows<WowProblemException> { reader.api.tenant("t1").revealed().sales() }
                refused.status.assert().isEqualTo(403)
                refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                refused.toString().assert().contains("wow.query.sensitivity.display-shared").doesNotContain(PHONE)
                reader.api.tenant("t1").sales().map { it["phone"].asString() }.assert().hasSize(2).doesNotContain(PHONE)
            }
        }
    }

    @Test
    fun `a dataset the node serves itself should be read in the node, though a peer hosts any`() {
        startWarehouse().use { warehouse ->
            startReader(warehouse, ServedSales::class.java).use { reader ->
                reader.context.getBean(InMemoryDatasetStorage::class.java).put(SALES_TABLE, listOf(sale("own", "t1")))
                reader.asService("t1").sales().ids().assert().containsExactly("own")
                // One it cannot query now is the node's to refuse, not the warehouse's to answer.
                reader.context.getBean(QueryDatasets::class.java)
                    .replace(salesDataset().withUnavailable("needs revision"))
                val unavailable = assertThrows<WowProblemException> { reader.asService("t1").sales() }
                unavailable.status.assert().isEqualTo(409)
                unavailable.code.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
            }
        }
        // One it hides from the caller neither: it answers identically to an absent dataset on the host,
        // lazily on query execution, without sending any request to the host.
        startWarehouse().use { warehouse ->
            CountingRelay(warehouse.internalPort).use { relay ->
                startReaderAt(
                    relay.url,
                    ServedSales::class.java,
                    HostDatasetQueryTest.HiddenDatasets::class.java,
                ).use { reader ->
                    val queries = reader.asService("t1")
                    val absent = DatasetName.of("retail", "absent")
                    val hiddenFlow = queries.datasets<ObjectNode>(SALES).list(byId)
                    val absentFlow = queries.datasets<ObjectNode>(absent).list(byId)
                    relay.requests.get().assert().isEqualTo(0)

                    val hiddenError = assertThrows<WowProblemException> { runBlocking { hiddenFlow.toList() } }
                    relay.requests.get().assert().isEqualTo(0)
                    val absentError = assertThrows<WowProblemException> { runBlocking { absentFlow.toList() } }
                    relay.requests.get().assert().isEqualTo(1)

                    hiddenError.javaClass.assert().isEqualTo(absentError.javaClass)
                    hiddenError.status.assert().isEqualTo(404)
                    hiddenError.status.assert().isEqualTo(absentError.status)
                    hiddenError.code.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_NOT_FOUND)
                    hiddenError.code.assert().isEqualTo(absentError.code)
                    hiddenError.retry.assert().isEqualTo(RetryAdvice.NONE)
                    hiddenError.retry.assert().isEqualTo(absentError.retry)
                    hiddenError.relayed.assert().isEqualTo(absentError.relayed)
                    hiddenError.message!!.replace("retail.sales", "NAME").replace("retail/sales", "PATH")
                        .assert().isEqualTo(
                            absentError.message!!.replace("retail.absent", "NAME").replace("retail/absent", "PATH"),
                        )
                }
            }
        }
    }

    @Test
    fun `a locally declared dataset whose gateway replacement fails should stay refused locally without calling peer`() {
        startWarehouse().use { warehouse ->
            CountingRelay(warehouse.internalPort).use { relay ->
                startReaderAt(relay.url, FailingReplaceSales::class.java).use { reader ->
                    reader.asService("t1").sales().ids().assert().containsExactly("own")
                    relay.requests.get().assert().isEqualTo(0)

                    val datasets = reader.context.getBean(QueryDatasets::class.java)
                    val gateways = reader.context.getBean(DatasetQueryGateways::class.java)
                    reader.context.getBean(FailingCommitBindings::class.java).armNextCommitFailure()
                    datasets.replace(salesDataset())
                    // Gateway evicted (#9821) while declaration stays in QueryDatasets.
                    gateways[SALES].assert().isNull()
                    datasets[SALES].assert().isNotNull()

                    val refused = assertThrows<WowProblemException> { reader.asService("t1").sales() }
                    refused.status.assert().isEqualTo(404)
                    refused.code.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_NOT_FOUND)
                    relay.requests.get().assert().isEqualTo(0)
                }
            }
        }
        // A node with no dataset backend still routes to the host even when dataset declarations exist locally.
        startWarehouse().use { warehouse ->
            startReader(warehouse, DeclaredSalesOnly::class.java).use { reader ->
                reader.context.getBean(DatasetQueryGateways::class.java).assert().isSameAs(DatasetQueryGateways.NONE)
                reader.asService("t1").sales().ids().assert().containsExactly("s-1", "s-2")
            }
        }
    }

    private companion object {
        /** More rows than a list may ask a port for (1,000), and than two chunks of a stream (500 each). */
        const val ROWS = 1_200
    }
}
