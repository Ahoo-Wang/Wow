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

package me.ahoo.wow.tck.containers

import org.testcontainers.clickhouse.ClickHouseContainer
import org.testcontainers.containers.Network
import org.testcontainers.images.builder.Transferable
import org.testcontainers.lifecycle.Startables
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * A two-node ClickHouse cluster on a shared Docker network for multi-shard `Distributed` tests: [TWO_SHARDS] spans
 * [first] (`ch1`) and [second] (`ch2`), while [ONE_SHARD] targets [second] alone so queries initiated on [first]
 * always cross to a remote shard.
 */
class ClickHouseCluster internal constructor(
    val first: ClickHouseContainer,
    val second: ClickHouseContainer,
    @Suppress("unused") // Kept referenced so Ryuk retains the network for the JVM lifetime.
    internal val network: Network,
) {
    companion object {
        const val TWO_SHARDS = "two_shards"
        const val ONE_SHARD = "one_shard"

        private const val FIRST_ALIAS = "ch1"
        private const val SECOND_ALIAS = "ch2"
        private const val CLUSTER_CONFIG_PATH = "/etc/clickhouse-server/config.d/cluster.xml"
        private const val READY_ATTEMPTS = 60
        private val READY_POLL_INTERVAL = Duration.ofMillis(250)
        private val HTTP_TIMEOUT = Duration.ofSeconds(10)

        internal fun clusterXml(username: String, password: String): String {
            fun shard(host: String): String =
                "<shard><replica><host>$host</host><port>9000</port>" +
                    "<user>${escapeXml(username)}</user><password>${escapeXml(password)}</password></replica></shard>"
            return "<clickhouse><listen_host>0.0.0.0</listen_host><remote_servers>" +
                "<$TWO_SHARDS>${shard(FIRST_ALIAS)}${shard(SECOND_ALIAS)}</$TWO_SHARDS>" +
                "<$ONE_SHARD>${shard(SECOND_ALIAS)}</$ONE_SHARD>" +
                "</remote_servers></clickhouse>"
        }

        internal fun start(
            createNetwork: () -> Network = Network::newNetwork,
            createNode: (Network, String) -> ClickHouseContainer = { network, alias ->
                WowContainers.newClickHouse().withNetwork(network).withNetworkAliases(alias).also { container ->
                    container.withCopyToContainer(
                        Transferable.of(clusterXml(container.username, container.password)),
                        CLUSTER_CONFIG_PATH,
                    )
                }
            },
            startBoth: (ClickHouseContainer, ClickHouseContainer) -> Unit = { first, second ->
                Startables.deepStart(first, second).join()
            },
            query: (ClickHouseContainer, String) -> String = ::queryHttp,
            sleep: (Duration) -> Unit = { Thread.sleep(it.toMillis()) },
        ): ClickHouseCluster {
            val network = createNetwork()
            val first = createNode(network, FIRST_ALIAS)
            val second = createNode(network, SECOND_ALIAS)
            try {
                startBoth(first, second)
                awaitReady(first, second, query, sleep)
            } catch (
                @Suppress("TooGenericExceptionCaught") // Clean up partial cluster resources on any startup failure.
                failure: Throwable,
            ) {
                runCatching { first.stop() }
                runCatching { second.stop() }
                runCatching { network.close() }
                throw failure
            }
            return ClickHouseCluster(first, second, network)
        }

        internal fun awaitReady(
            first: ClickHouseContainer,
            second: ClickHouseContainer,
            query: (ClickHouseContainer, String) -> String,
            sleep: (Duration) -> Unit = { Thread.sleep(it.toMillis()) },
            maxAttempts: Int = READY_ATTEMPTS,
        ) {
            var lastFailure: Throwable? = null
            repeat(maxAttempts) { attempt ->
                runCatching {
                    query(first, "SYSTEM DROP DNS CACHE")
                    query(second, "SYSTEM DROP DNS CACHE")
                    query(first, "SELECT count() FROM cluster('$TWO_SHARDS', system.one)").trim()
                }.onSuccess { count ->
                    if (count == "2") return
                    lastFailure = IllegalStateException("Expected 2 shards from cluster('$TWO_SHARDS'), got '$count'.")
                }.onFailure { failure ->
                    lastFailure = failure
                }
                if (attempt + 1 < maxAttempts) {
                    sleep(READY_POLL_INTERVAL)
                }
            }
            throw IllegalStateException(
                "ClickHouse cluster '$TWO_SHARDS' did not become ready after $maxAttempts attempts.",
                lastFailure,
            )
        }

        internal fun queryHttp(container: ClickHouseContainer, sql: String): String {
            val client = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build()
            val request = HttpRequest.newBuilder(URI.create(container.httpUrl))
                .timeout(HTTP_TIMEOUT)
                .header("X-ClickHouse-User", container.username)
                .header("X-ClickHouse-Key", container.password)
                .POST(HttpRequest.BodyPublishers.ofString(sql))
                .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            check(response.statusCode() == 200) {
                "ClickHouse query failed (${response.statusCode()}): ${response.body()}"
            }
            return response.body()
        }

        private fun escapeXml(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }
}
