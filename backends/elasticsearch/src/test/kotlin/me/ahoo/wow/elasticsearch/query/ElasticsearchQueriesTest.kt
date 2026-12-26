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

package me.ahoo.wow.elasticsearch.query

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.elasticsearch.defaultMaxPerRoute
import me.ahoo.wow.elasticsearch.maxConnectionsPerRoute
import me.ahoo.wow.elasticsearch.poolOf
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryBounds
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StorePool
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.store.facet
import org.apache.hc.core5.http.HttpHost
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Duration

/** The bound of a store's concurrent queries, from the connection pool they draw on (decision D247). */
class ElasticsearchQueriesTest {
    private val clients = mutableListOf<Rest5Client>()

    private fun client(perRoute: Int? = null): Rest5Client = Rest5Client.builder(HttpHost.create("http://localhost:1"))
        .apply {
            perRoute?.let { size ->
                setConnectionManagerCallback { it.setMaxConnPerRoute(size).setMaxConnTotal(size) }
            }
        }
        .build()
        .also(clients::add)

    @AfterEach
    fun close() {
        clients.forEach(Rest5Client::close)
    }

    private fun store(options: Map<String, String>, beans: Map<String, Any>): ElasticsearchStore =
        ElasticsearchStoreProvider().open(
            StoreConfig.of(
                name = "search",
                type = ElasticsearchStoreProvider.TYPE,
                options = options,
                resources = StoreResources.of(beans),
            ),
        ) as ElasticsearchStore

    @Test
    fun `the pool is read from the client's connection manager`() {
        client().maxConnectionsPerRoute().assert().isEqualTo(10)
        client(40).maxConnectionsPerRoute().assert().isEqualTo(40)
        poolOf(Any()).assert().isNull()
        defaultMaxPerRoute(Any()).assert().isNull()
    }

    private fun ElasticsearchStore.pool(): StorePool = checkNotNull(facet<StorePool>())

    @Test
    fun `a store's pool is the one its queries use, which the writes share unless the queries have their own`() {
        val writes = client(40)
        val shared = store(emptyMap(), mapOf("writes" to writes))
        shared.queriesShareWrites.assert().isTrue()
        shared.queryClient.assert().isSameAs(shared.client)
        with(shared.pool()) {
            queryConnections.assert().isEqualTo(40)
            sharedWithAppends.assert().isTrue()
            waitingForConnection().assert().isNull()
        }
        // Queries sharing the writes' pool take a quarter of it.
        StoreQueryBounds.maxConcurrent(shared.pool()).assert().isEqualTo(10)
        val own = store(
            mapOf(
                ElasticsearchStoreProvider.CLIENT.key to "writes",
                ElasticsearchStoreProvider.QUERY_CLIENT.key to "queries"
            ),
            mapOf("writes" to writes, "queries" to client(24)),
        )
        own.queriesShareWrites.assert().isFalse()
        own.queryClient.assert().isNotSameAs(own.client)
        own.pool().sharedWithAppends.assert().isFalse()
        StoreQueryBounds.maxConcurrent(own.pool()).assert().isEqualTo(24)
        // A query client that is the store's own client shares its pool.
        val same = store(
            mapOf(
                ElasticsearchStoreProvider.CLIENT.key to "writes",
                ElasticsearchStoreProvider.QUERY_CLIENT.key to "writes"
            ),
            mapOf("writes" to writes),
        )
        same.queriesShareWrites.assert().isTrue()
        StoreQueryBounds.maxConcurrent(same.pool()).assert().isEqualTo(10)
    }

    @Test
    fun `snapshots expose index capability under every ddl while events expose none`() {
        val queries = checkNotNull(store(emptyMap(), mapOf("writes" to client())).facet<StoreQueries>())
        Ddl.entries.forEach { ddl ->
            val options = StoreQueryOptions.of(ddl)
            checkNotNull(queries.snapshots(options)).indexes.assert().describedAs("snapshots $ddl").isNotNull()
            checkNotNull(queries.events(options)).indexes.assert().describedAs("events $ddl").isNull()
        }
    }

    @Test
    fun `opening queries warns once per store when any budget timeout exceeds operation-timeout or is 0 (#10440)`() {
        val keys = listOf(
            "wow.query.budgets.http.timeout",
            "wow.query.budgets.in-process.timeout",
            "wow.query.unbounded-timeout",
        )
        val defaults = keys.associateWith { Duration.ofSeconds(30) }

        // Defaults (30s == 30s): silent.
        captureWarnings {
            val queries = checkNotNull(store(emptyMap(), mapOf("writes" to client())).facet<StoreQueries>())
            queries.snapshots(StoreQueryOptions.of(Ddl.AUTO, defaults))
            queries.events(StoreQueryOptions.of(Ddl.AUTO, defaults))
        }.assert().isEmpty()

        // Each of the three keys strictly above operation-timeout, and 0 (unbounded), warns once naming both keys/values.
        for (key in keys) {
            for ((value, expectedValue) in listOf(Duration.ofMinutes(2) to "PT2M", Duration.ZERO to "0 (unbounded)")) {
                val warnings = captureWarnings {
                    val queries = checkNotNull(store(emptyMap(), mapOf("writes" to client())).facet<StoreQueries>())
                    val options = StoreQueryOptions.of(Ddl.AUTO, defaults + (key to value))
                    queries.snapshots(options)
                    // Opening events on the same store does not repeat the warning.
                    queries.events(options)
                }
                warnings.assert().describedAs("$key=$value").hasSize(1)
                warnings.single().assert()
                    .contains("wow.stores.search.operation-timeout=PT30S")
                    .contains("$key=$expectedValue")
            }
        }

        // Shorter operation-timeout with default 30s budgets warns and lists all three keys.
        val shortWarnings = captureWarnings {
            val queries = checkNotNull(
                store(
                    mapOf(ElasticsearchStoreProvider.OPERATION_TIMEOUT.key to "5s"),
                    mapOf("writes" to client()),
                ).facet<StoreQueries>(),
            )
            queries.events(StoreQueryOptions.of(Ddl.AUTO, defaults))
        }
        shortWarnings.assert().hasSize(1)
        shortWarnings.single().assert().contains("wow.stores.search.operation-timeout=PT5S")
        keys.forEach { key -> shortWarnings.single().assert().contains("$key=PT30S") }
    }

    private fun captureWarnings(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.elasticsearch.query.ElasticsearchQueries") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }
}
