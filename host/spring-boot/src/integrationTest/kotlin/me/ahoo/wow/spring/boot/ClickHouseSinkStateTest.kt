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

package me.ahoo.wow.spring.boot

import com.clickhouse.client.api.Client
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.manifest.ManifestLoader
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.node.WowModels
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The warehouse of a service holds the state of an aggregate published without it (`publishState = false`, #10435):
 * the flat columns the ClickHouse Sink computes from the state, read through a dataset, hold the aggregate's values.
 */
class ClickHouseSinkStateTest {
    private val database = "state_${UUID.randomUUID().toString().replace("-", "").take(SUFFIX)}"

    @Test
    fun `a dataset over an aggregate published without its state should answer the values the state holds`(
        @TempDir config: Path,
    ) {
        execute("CREATE DATABASE IF NOT EXISTS $database")
        val datasets = Files.createDirectories(config.resolve("wow/dataset"))
        Files.writeString(datasets.resolve("bank.accounts.json"), ACCOUNTS)
        startHost(
            "wow.log.partitions" to 2,
            "wow.clickhouse.sink.enabled" to "true",
            "wow.clickhouse.endpoint" to WowContainers.clickHouse.httpUrl,
            "wow.clickhouse.username" to WowContainers.clickHouse.username,
            "wow.clickhouse.password" to WowContainers.clickHouse.password,
            "wow.clickhouse.database" to database,
            "wow.clickhouse.sink.insert-interval" to "0s",
            "wow.query.dataset.config-directory" to config.toString(),
            sources = listOf(HostTestApp::class.java, StatelessManifest::class.java),
        ).use { host ->
            listOf("a-1" to 3, "a-2" to 4).forEach { (id, amount) ->
                host.post("/bank/account/$id/open-account", """{"owner":"owner of $id"}""")
                    .status.assert().isEqualTo(OK)
                host.post("/bank/account/$id/deposit", """{"amount":$amount}""").status.assert().isEqualTo(OK)
            }
            // Every commit written: each account's row is of its second version.
            eventually { host.accounts(LIST)?.get("list")?.values()?.map { it["version"].asInt() } == listOf(2, 2) }
            checkNotNull(host.accounts(LIST))["list"].values().map { row ->
                Triple(row["owner"].asString(), row["balance"].asLong(), row["active"].asBoolean())
            }.assert().containsExactly(Triple("owner of a-1", 3L, true), Triple("owner of a-2", 4L, true))
            checkNotNull(host.accounts(SUM))["rows"][0]["total"].asLong().assert().isEqualTo(7L)
        }
    }

    /** What the dataset answers a user without an owner, as a dataset without an owner column takes. */
    private fun Host.accounts(query: String): JsonNode? =
        post("/wow/dataset/bank/accounts/query", query, mapOf(DevelopmentHeaders.USER to "clerk"))
            .takeIf { it.status == OK }?.body

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Not reached in time." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun execute(sql: String) {
        Client.Builder()
            .addEndpoint(WowContainers.clickHouse.httpUrl)
            .setUsername(WowContainers.clickHouse.username)
            .setPassword(WowContainers.clickHouse.password)
            .build().use { it.execute(sql).get(TIMEOUT_SECONDS, TimeUnit.SECONDS).close() }
    }

    /** The Manifest of the host's models, publishing every aggregate's events without its state. */
    @Configuration(proxyBeanMethods = false)
    class StatelessManifest {
        @Bean
        fun statelessManifest(loader: ManifestLoader, models: WowModels, identity: NodeIdentity): Manifest =
            loader.load(ServiceInfo(identity.service), models.providers).let { manifest ->
                manifest.copyWith(
                    contexts = manifest.contexts.map { context ->
                        context.copyWith(
                            published = context.aggregates.map {
                                val topic = PublishedManifest.defaultTopic(context.name, it.name)
                                PublishedManifest(it.name, topic, includeState = false)
                            },
                        )
                    },
                )
            }
    }

    private companion object {
        const val OK = 200
        const val SUFFIX = 8
        const val TIMEOUT_SECONDS = 30L
        const val TIMEOUT_NANOS = 60_000_000_000L
        const val POLL_MILLIS = 250L
        const val LIST =
            """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"aggregate_id","direction":"asc"}]}"""
        const val SUM = """{"kind":"aggregate","filter":{"op":"match-all"},"metrics":[{"type":"numeric",""" +
            """"function":"sum","expression":{"type":"field","field":"balance"},"alias":"total"}]}"""
        val ACCOUNTS = """
            {
              "title": "Accounts",
              "identity": "id",
              "scope": { "tenant": "tenant_id" },
              "storage": { "table": "bank__account__state_flat" },
              "fields": {
                "id": { "types": ["string"], "nullable": false },
                "tenant_id": { "types": ["string"], "nullable": false },
                "aggregate_id": { "types": ["string"], "nullable": false },
                "version": { "types": ["integer"], "nullable": false },
                "owner": { "types": ["string"], "nullable": false },
                "balance": { "types": ["integer"], "nullable": false },
                "active": { "types": ["boolean"], "nullable": false }
              }
            }
        """.trimIndent()
    }
}
