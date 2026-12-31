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

package me.ahoo.wow.elasticsearch

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.tck.containers.WowContainers
import org.apache.hc.core5.http.HttpHost
import org.slf4j.LoggerFactory
import java.util.UUID

/** The shared Elasticsearch container of the integration tests, a client over it, and fresh names for each test. */
internal object ElasticsearchFixture {
    private val IMMEDIATE = mapOf(ElasticsearchStoreProvider.REFRESH.key to "immediate")

    val restClient: Rest5Client by lazy {
        Rest5Client.builder(HttpHost.create("http://" + WowContainers.elasticsearch.httpHostAddress)).build()
    }

    val client: ElasticsearchAsyncClient by lazy { ElasticsearchStore.client(restClient) }

    /** A context no other test uses, so each test has its own indices. */
    fun newContext(): String = "it_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX)

    /** The configuration of a store over the container, refreshing on every write so a search sees it at once. */
    fun config(
        ddl: Ddl = Ddl.AUTO,
        options: Map<String, String> = IMMEDIATE,
    ): StoreConfig = StoreConfig.of(
        name = "search",
        type = ElasticsearchStoreProvider.TYPE,
        ddl = ddl,
        options = options,
        resources = StoreResources.of(mapOf("elasticsearch" to restClient)),
    )

    fun store(ddl: Ddl = Ddl.AUTO, options: Map<String, String> = IMMEDIATE): ElasticsearchStore =
        ElasticsearchStoreProvider().open(config(ddl, options)) as ElasticsearchStore

    /** The snapshots of [type]'s context in [store], with [type]'s index created. */
    suspend fun snapshots(type: AggregateType, store: ElasticsearchStore = store()): ElasticsearchSnapshotStore =
        (store.snapshots(type.context) as ElasticsearchSnapshotStore).also { it.prepare(type) }

    val names: ElasticsearchNames = ElasticsearchNames()

    val REFRESH: Refresh = Refresh.True

    /** The warnings the store's code logs while [block] runs that name [index]: other tests' run beside them. */
    inline fun warningsOf(index: String, block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.elasticsearch") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }.filter { "[$index]" in it }
    }

    private const val CONTEXT_SUFFIX = 12
}
