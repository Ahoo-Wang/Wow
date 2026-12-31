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

import co.elastic.clients.transport.rest5_client.low_level.Request
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinks
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.tck.containers.WowContainers
import org.apache.hc.core5.http.HttpHost
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.net.ServerSocket
import java.util.ServiceLoader
import java.util.UUID

/** The application's Elasticsearch client at an address where nothing listens: a cluster that is down. */
@Configuration(proxyBeanMethods = false)
class UnreachableElasticsearchClient {
    @Bean(destroyMethod = "close")
    fun elasticsearchClient(): Rest5Client {
        val closed = ServerSocket(0).use { it.localPort }
        return Rest5Client.builder(HttpHost.create("http://127.0.0.1:$closed")).build()
    }
}

/**
 * The events index of each aggregate type whose `query.events.store` is an Elasticsearch store is looked at as the host
 * starts (#10436): one that is missing under `ddl: validate`, or that differs from what this version declares, refuses
 * the start, named, before the node takes traffic. What the host cannot tell, the cluster being down, does not.
 */
class ElasticsearchEventsIndexStartTest {
    private val run = UUID.randomUUID().toString().take(SUFFIX)
    private val prefix = "start$run"
    private val client: Rest5Client =
        Rest5Client.builder(HttpHost.create("http://" + WowContainers.elasticsearch.httpHostAddress)).build()

    @AfterEach
    fun close() {
        client.close()
    }

    @Test
    fun `under validate a host whose events indices are missing should not start, each named`() {
        val refusal = refusal(
            *log(),
            *events("validate", "treasury.vault", "treasury.ledger"),
            sources = listOf(TreasuryApp::class.java) + CLIENTS,
        )

        refusal.key.assert().isEqualTo("wow.stores.es")
        listOf("vault", "ledger").forEach { aggregate ->
            val index = "${prefix}_wow_events__treasury__$aggregate"
            refusal.message.assert()
                .contains("wow.elasticsearch-sink.treasury.$aggregate")
                .contains("The Elasticsearch alias [$index] does not exist")
            exists(index).assert().isFalse()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["auto", "validate"])
    fun `a host whose events index maps otherwise should not start, the difference named`(ddl: String) {
        create(definition().also { it.at("/mappings/properties/tenant_id").asObject().put("type", "text") })

        refusal(*log(), *events(ddl, ACCOUNT)).message.assert()
            .contains("wow.elasticsearch-sink.$ACCOUNT")
            .contains("[$index]")
            .contains("properties.tenant_id.type is \"text\", where this version maps \"keyword\"")
    }

    @Test
    fun `under none a host whose events index records another layout should not start`() {
        create(definition().also { it.at("/mappings/_meta").asObject().put("wow_format", 2) })

        refusal(*log(), *events("none", ACCOUNT)).message.assert()
            .contains("wow.elasticsearch-sink.$ACCOUNT")
            .contains("records the layout events/2; this version reads events/1")
            .contains("delete [$index--1]")
    }

    @Test
    fun `under validate a host whose events index was created before should start and index a commit`() {
        create(definition())

        startHost(*log(), *events("validate", ACCOUNT), sources = SOURCES).use { host ->
            host.open()
            eventually("the commit indexed") { count(index) == 1L }
        }
    }

    /** A model's field may change its type (#10644): what the index maps of the bodies is no reason to refuse it. */
    @ParameterizedTest
    @ValueSource(strings = ["auto", "validate"])
    fun `a host whose events index maps a body field as another type should start`(ddl: String) {
        val definition = definition()
        definition.at("/mappings/properties/events/properties/body").asObject()
            .putObject("properties").putObject("owner").put("type", "long")
        create(definition)

        startHost(*log(), *events(ddl, ACCOUNT), sources = SOURCES).use { host ->
            host.open()
            eventually("the commit indexed") { count(index) == 1L }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["auto", "validate", "none"])
    fun `a host whose Elasticsearch cluster is down should start, its sinks degraded`(ddl: String) {
        startHost(
            *log(),
            *events(ddl, ACCOUNT),
            sources = listOf(
                HostTestApp::class.java,
                UnreachableElasticsearchClient::class.java,
                MongoClientConfiguration::class.java,
            ),
        ).use { host ->
            host.open()
            eventually("the sinks degraded") { host.sinks()?.get("status")?.asString() == "DEGRADED" }
        }
    }

    private val index = "${prefix}_wow_events__bank__account"

    private fun refusal(
        vararg properties: Pair<String, Any>,
        sources: List<Class<*>> = SOURCES,
    ): WowConfigurationException {
        val failure = assertThrows<Exception> { startHost(*properties, sources = sources).close() }
        return generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<WowConfigurationException>().first()
    }

    private fun Host.open() {
        post("/bank/account/open-account", """{"owner":"start"}""").status.assert().isEqualTo(OK)
    }

    private fun Host.sinks(): JsonNode? =
        get("/actuator/health").body?.get("components")?.get("wow")?.get("components")?.get("sinks")

    /** The settings and mappings `ddl: auto` creates an events index with, as Elasticsearch answers them. */
    private fun definition(): ObjectNode {
        val store = ServiceLoader.load(StoreProvider::class.java).first { it.type == "elasticsearch" }.open(
            StoreConfig.of(
                "made",
                "elasticsearch",
                Ddl.AUTO,
                options = mapOf("index-prefix" to "made$run"),
                resources = StoreResources.of(mapOf("elasticsearch" to client)),
            ),
        )
        val sink = ElasticsearchEventSinks.of(store).sinkOf(BANK, "account")
        runBlocking { sink.prepare() }
        val response = client.performRequest(Request("GET", "/${sink.index}"))
        val made = mapper.readTree(response.entity.content).values().single()
        return mapper.createObjectNode().apply {
            putObject("settings").put("index.mapping.ignore_malformed", true)
            set("mappings", made["mappings"])
        }
    }

    /** Creates the account's events index of [definition] behind its write alias, as an operator does. */
    private fun create(definition: ObjectNode) {
        definition.putObject("aliases").putObject(index).put("is_write_index", true)
        client.performRequest(Request("PUT", "/$index--1").apply { setJsonEntity(definition.toString()) })
            .statusCode.assert().isEqualTo(OK)
    }

    private fun exists(index: String): Boolean =
        client.performRequest(Request("HEAD", "/$index")).statusCode == OK

    private fun count(index: String): Long {
        client.performRequest(Request("POST", "/$index/_refresh"))
        val response = client.performRequest(Request("GET", "/$index/_count"))
        return mapper.readTree(response.entity.content)["count"].asLong()
    }

    private fun eventually(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Not reached in time: $what." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun log(): Array<Pair<String, Any>> = arrayOf(
        "wow.log.partitions" to 2,
        "wow.stores.mongo.type" to "mongo",
        "wow.stores.mongo.database" to "events_start_$run",
        "test.mongo.url" to WowContainers.mongoUrl,
        "wow.log.store" to "mongo",
        "management.endpoints.web.exposure.include" to "health",
        "management.endpoint.health.show-details" to "always",
    )

    /** The events of [aggregates] served from the Elasticsearch store `es`, under its own [ddl]; nothing else on it. */
    private fun events(ddl: String, vararg aggregates: String): Array<Pair<String, Any>> = arrayOf<Pair<String, Any>>(
        "wow.stores.es.type" to "elasticsearch",
        "wow.stores.es.index-prefix" to prefix,
        "wow.stores.es.ddl" to ddl,
    ) + aggregates.map { "wow.aggregates.[$it].query.events.store" to "es" }

    private companion object {
        val mapper: JsonMapper = JsonMapper.builder().build()
        val CLIENTS = listOf(
            ElasticsearchOwnSnapshotsTest.ElasticsearchClientConfiguration::class.java,
            MongoClientConfiguration::class.java,
        )
        val SOURCES = listOf<Class<*>>(HostTestApp::class.java) + CLIENTS
        const val ACCOUNT = "$BANK.account"
        const val OK = 200
        const val SUFFIX = 8
        const val TIMEOUT_NANOS = 60_000_000_000L
        const val POLL_MILLIS = 250L
    }
}
