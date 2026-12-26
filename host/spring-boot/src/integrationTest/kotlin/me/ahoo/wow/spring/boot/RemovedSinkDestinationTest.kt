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
import com.clickhouse.client.api.Client
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.runtime.node.pauses
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.transport.HostClickHouseSinkTest
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * End-to-end verification over real MongoDB, Elasticsearch and ClickHouse containers (#10433): when a sink's events
 * index, warehouse table or database is removed under a running node, queries answer 409
 * `wow.query.dataset-unavailable` instead of an incomplete 200, and the sink pauses its partition with
 * [SinkDestinationRemovedException] without recreating the destination empty, also after a restart.
 */
class RemovedSinkDestinationTest {
    private val run = UUID.randomUUID().toString().replace("-", "").take(8)
    private val prefix = "rm$run"

    // ---- Elasticsearch ----------------------------------------------------------------------------------------------

    private val eventsIndex = "${prefix}_wow_events__bank__account"
    private val snapshotIndex = "${prefix}_wow_snapshot__bank__account"

    @Test
    fun `control - events index untouched, every commit is answered`() {
        startHost(*elasticsearch(), sources = ES_SOURCES).use { host ->
            val id = host.openWith(deposits = 2)
            eventually("3 streams") { host.es().count(eventsIndex) == 3L }
            host.deposit(id)
            eventually("4 streams") { host.es().count(eventsIndex) == 4L }
            host.eventVersions().assert().containsExactly(1, 2, 3, 4)
        }
    }

    @Test
    fun `events index deleted under the node answers 409 and pauses without recreating it, also after a restart`() {
        val (id, processor) = startHost(*elasticsearch(), sources = ES_SOURCES).use { host ->
            val id = host.openWith(deposits = 2)
            eventually("3 streams and 1 snapshot") {
                host.es().count(eventsIndex) == 3L && host.es().count(snapshotIndex) == 1L
            }
            host.eventVersions().assert().containsExactly(1, 2, 3)
            val processor = host.awaitSinkCheckpoint(ELASTICSEARCH)

            listOf(eventsIndex, snapshotIndex).forEach {
                host.es().performRequest(Request("DELETE", "/$it--1")).statusCode.assert().isEqualTo(200)
            }

            // Immediately after deletion (nothing committed since): both events and snapshot queries answer 409.
            host.post(EVENTS, COUNT).assertUnavailable()
            host.post(SNAPSHOTS, COUNT).assertUnavailable()

            // A 4th commit pauses the sink with SinkDestinationRemovedException and never recreates the index.
            host.deposit(id)
            eventually("es sink paused with SinkDestinationRemovedException") {
                host.isSubscriptionPaused("$processor.${ACCOUNT.name}")
            }
            host.es().exists(eventsIndex).assert().isFalse()
            host.post(EVENTS, COUNT).assertUnavailable()
            host.post(SNAPSHOTS, COUNT).assertUnavailable()
            host.get("/actuator/health").body.toString().assert().contains(REMOVED_CLASS)
            id to processor
        }

        // After a restart at the same generation: stays paused, index stays absent, and queries still answer 409.
        startHost(*elasticsearch(), sources = ES_SOURCES).use { host ->
            eventually("es sink stays paused after restart") {
                host.isSubscriptionPaused("$processor.${ACCOUNT.name}")
            }
            host.es().exists(eventsIndex).assert().isFalse()
            host.post(EVENTS, COUNT).assertUnavailable()
            host.post(EVENTS, """{"kind":"list","filter":{"op":"id","value":"$id"}}""").assertUnavailable()
            host.get("/actuator/health").body.toString().assert().contains(REMOVED_CLASS)
        }

        // Raising sink.generation refills the index from the log and restores complete 200 answers.
        startHost(*(elasticsearch() + ("wow.stores.es.sink.generation" to 2)), sources = ES_SOURCES).use { host ->
            eventually("raised generation fills all 4 streams") { host.es().count(eventsIndex) == 4L }
            host.eventVersions().assert().containsExactly(1, 2, 3, 4)
        }
    }

    @Test
    fun `events index deleted between two runs does not keep a node under validate from starting, only its sink paused`() {
        val processor = startHost(*elasticsearch(), sources = ES_SOURCES).use { host ->
            host.openWith(deposits = 2)
            eventually("3 streams and 1 snapshot") {
                host.es().count(eventsIndex) == 3L && host.es().count(snapshotIndex) == 1L
            }
            val processor = host.awaitSinkCheckpoint(ELASTICSEARCH)
            host.es().performRequest(Request("DELETE", "/$eventsIndex--1")).statusCode.assert().isEqualTo(200)
            processor
        }

        startHost(*(elasticsearch() + ("wow.stores.es.ddl" to "validate")), sources = ES_SOURCES).use { host ->
            eventually("es sink paused with SinkDestinationRemovedException") {
                host.isSubscriptionPaused("$processor.${ACCOUNT.name}")
            }
            host.es().exists(eventsIndex).assert().isFalse()
            host.post(EVENTS, COUNT).assertUnavailable()
        }
    }

    // ---- ClickHouse -------------------------------------------------------------------------------------------------

    private val clickHouse: Client by lazy {
        Client.Builder()
            .addEndpoint(WowContainers.clickHouse.httpUrl)
            .setUsername(WowContainers.clickHouse.username)
            .setPassword(WowContainers.clickHouse.password)
            .build()
    }

    @Test
    fun `control - warehouse untouched, every account is counted`(@TempDir config: Path) =
        warehouseControl(config)

    @Test
    fun `_state dropped under the node answers 409 and pauses without recreating it, also after a restart`(
        @TempDir config: Path,
    ) = warehouseRemoved(config, listOf("DROP TABLE $prefix.bank__account__state SYNC"))

    @Test
    fun `the database dropped under the node answers 409 and pauses without recreating it, also after a restart`(
        @TempDir config: Path,
    ) = warehouseRemoved(config, listOf("DROP DATABASE $prefix SYNC", "CREATE DATABASE $prefix"))

    @Test
    fun `_state dropped between two runs does not keep a node under validate from starting, only its sink paused`(
        @TempDir config: Path,
    ) {
        prepareWarehouse(config)
        try {
            val processor = startHost(*clickHouse(config), sources = CH_SOURCES).use { host ->
                repeat(3) { host.openWith(deposits = 0) }
                eventually("3 accounts") { host.accounts().counted() == 3L }
                val processor = host.awaitSinkCheckpoint(CLICKHOUSE)
                execute("DROP TABLE $prefix.bank__account__state SYNC")
                processor
            }

            startHost(*(clickHouse(config) + ("wow.clickhouse.ddl" to "validate")), sources = CH_SOURCES).use { host ->
                eventually("ch sink paused with SinkDestinationRemovedException under validate") {
                    host.isSubscriptionPaused("$processor.${ACCOUNT.name}")
                }
                exists("bank__account__state").assert().isFalse()
                host.accounts().assertUnavailable()
            }
        } finally {
            execute("DROP DATABASE IF EXISTS $prefix SYNC")
        }
    }

    private fun warehouseControl(config: Path) {
        prepareWarehouse(config)
        try {
            startHost(*clickHouse(config), sources = CH_SOURCES).use { host ->
                repeat(3) { host.openWith(deposits = 0) }
                eventually("3 accounts") { host.accounts().counted() == 3L }
                host.openWith(deposits = 0)
                eventually("4 accounts") { host.accounts().counted() == 4L }
                host.accounts().let { answer ->
                    answer.status.assert().isEqualTo(200)
                    answer.counted().assert().isEqualTo(4L)
                }
            }
        } finally {
            execute("DROP DATABASE IF EXISTS $prefix SYNC")
        }
    }

    private fun warehouseRemoved(config: Path, removal: List<String>) {
        prepareWarehouse(config)
        try {
            val processor = startHost(*clickHouse(config), sources = CH_SOURCES).use { host ->
                repeat(3) { host.openWith(deposits = 0) }
                eventually("3 accounts") { host.accounts().counted() == 3L }
                val processor = host.awaitSinkCheckpoint(CLICKHOUSE)

                removal.forEach(::execute)

                // Immediately after drop (even while metadata TTL has not expired): dataset answers 409.
                host.accounts().assertUnavailable()

                // 4th commit pauses the sink with SinkDestinationRemovedException and never recreates _state.
                host.openWith(deposits = 0)
                eventually("ch sink paused with SinkDestinationRemovedException") {
                    host.isSubscriptionPaused("$processor.${ACCOUNT.name}")
                }
                exists("bank__account__state").assert().isFalse()
                host.accounts().assertUnavailable()
                host.get("/actuator/health").body.toString().assert().contains(REMOVED_CLASS)
                processor
            }

            // After a restart at the same generation: stays paused, _state stays absent, dataset still answers 409.
            startHost(*clickHouse(config), sources = CH_SOURCES).use { host ->
                eventually("ch sink stays paused after restart") {
                    host.isSubscriptionPaused("$processor.${ACCOUNT.name}")
                }
                exists("bank__account__state").assert().isFalse()
                host.accounts().assertUnavailable()
                host.get("/actuator/health").body.toString().assert().contains(REMOVED_CLASS)
            }
        } finally {
            execute("DROP DATABASE IF EXISTS $prefix SYNC")
        }
    }

    private fun prepareWarehouse(config: Path) {
        execute("CREATE DATABASE IF NOT EXISTS $prefix")
        val directory = Files.createDirectories(config.resolve("wow/dataset"))
        Files.writeString(directory.resolve("bank.accounts.json"), DATASET)
    }

    // ---- Helpers ----------------------------------------------------------------------------------------------------

    private fun Answer.assertUnavailable() {
        status.assert().describedAs("body=$body").isEqualTo(409)
        body?.get("code")?.asString().assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
    }

    private fun Host.awaitSinkCheckpoint(sinkType: String): String {
        val checkpoints = context.getBean(SinkCheckpoints::class.java)
        val processor = checkNotNull(checkpoints.processorOf(ACCOUNT, sinkType)) {
            "No $sinkType sink processor registered for $ACCOUNT."
        }
        eventually("the $sinkType sink checkpoint for $processor is above 0") {
            runBlocking { checkpoints.hasAdvanced(ACCOUNT, processor) }
        }
        return processor
    }

    private fun Host.isSubscriptionPaused(subscription: String): Boolean =
        node.pauses.paused().any { it.subscription == subscription && it.failure == REMOVED_CLASS } &&
            runBlocking { node.parked.list(SubscriptionId(BANK, subscription)) }.entries.isEmpty()

    private fun Host.openWith(deposits: Int): String {
        val opened = post("/bank/account/open-account", """{"owner":"$prefix"}""")
        opened.status.assert().isEqualTo(200)
        val id = opened.body!!["ref"]["id"].asString()
        repeat(deposits) { deposit(id) }
        return id
    }

    private fun Host.deposit(id: String) {
        post("/bank/account/$id/deposit", """{"amount":1}""").status.assert().isEqualTo(200)
    }

    private fun Host.eventVersions(): List<Int> {
        val answer = post(EVENTS, """{"kind":"list","filter":{"op":"match-all"}}""")
        answer.status.assert().isEqualTo(200)
        return answer.body!!["list"].values().map { it["version"].asInt() }.sorted()
    }

    /** The accounts the dataset counts for a user without an owner, as a dataset without an owner column takes. */
    private fun Host.accounts(): Answer = post(ACCOUNTS, COUNT, mapOf(DevelopmentHeaders.USER to "clerk"))

    private fun Host.es(): Rest5Client = context.getBean(Rest5Client::class.java)

    private fun Rest5Client.exists(index: String): Boolean =
        performRequest(Request("HEAD", "/$index")).statusCode == 200

    private fun Rest5Client.count(index: String): Long {
        if (!exists(index)) return 0L
        performRequest(Request("POST", "/$index/_refresh"))
        val response = performRequest(Request("GET", "/$index/_count"))
        if (response.statusCode != 200) return 0L
        val text = response.entity.content.readAllBytes().decodeToString()
        return Regex("\"count\":(\\d+)").find(text)!!.groupValues[1].toLong()
    }

    private fun Answer.counted(): Long = body?.get("count")?.asLong() ?: -1L

    private fun exists(table: String): Boolean =
        clickHouse.queryAll("SELECT count() AS n FROM system.tables WHERE database='$prefix' AND name='$table'")
            .single().getLong("n") > 0

    private fun execute(sql: String) {
        clickHouse.execute(sql).get(30, TimeUnit.SECONDS).close()
    }

    private fun eventually(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 90_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Not reached in time: $what." }
            Thread.sleep(250)
        }
    }

    private fun log(): Array<Pair<String, Any>> = arrayOf(
        "wow.log.partitions" to 2,
        "wow.stores.mongo.type" to "mongo",
        "wow.stores.mongo.database" to prefix,
        "test.mongo.url" to WowContainers.mongoUrl,
        "wow.log.store" to "mongo",
        "management.endpoints.web.exposure.include" to "health",
        "management.endpoint.health.show-details" to "always",
        "wow.http.ops.enabled" to true,
    )

    private fun elasticsearch(): Array<Pair<String, Any>> = log() + arrayOf<Pair<String, Any>>(
        "wow.stores.es.type" to "elasticsearch",
        "wow.stores.es.index-prefix" to prefix,
        "wow.aggregates.[$BANK.account].query.events.store" to "es",
        "wow.aggregates.[$BANK.account].query.snapshot.store" to "es",
    )

    private fun clickHouse(config: Path): Array<Pair<String, Any>> = log() + arrayOf<Pair<String, Any>>(
        "wow.clickhouse.sink.enabled" to "true",
        "wow.clickhouse.endpoint" to WowContainers.clickHouse.httpUrl,
        "wow.clickhouse.username" to WowContainers.clickHouse.username,
        "wow.clickhouse.password" to WowContainers.clickHouse.password,
        "wow.clickhouse.database" to prefix,
        "wow.clickhouse.sink.insert-interval" to "0s",
        "wow.query.dataset.config-directory" to config.toString(),
    )

    private companion object {
        val ACCOUNT: AggregateType = AggregateType(BANK, "account")
        const val ELASTICSEARCH = "elasticsearch"
        const val CLICKHOUSE = "clickhouse"
        val REMOVED_CLASS: String = SinkDestinationRemovedException::class.java.name
        const val EVENTS = "/bank/account/events/query"
        const val SNAPSHOTS = "/bank/account/snapshot/query"
        const val ACCOUNTS = "/wow/dataset/bank/accounts/query"
        const val COUNT = """{"kind":"count","filter":{"op":"match-all"}}"""
        const val DATASET = """{
          "title": "Accounts", "identity": "id", "eventTime": "commit_time",
          "scope": { "tenant": "tenant_id" },
          "storage": { "table": "bank__account__state_flat" },
          "fields": {
            "id": { "types": ["string"], "nullable": false },
            "tenant_id": { "types": ["string"], "nullable": false },
            "aggregate_id": { "types": ["string"], "nullable": false },
            "version": { "types": ["integer"], "nullable": false },
            "commit_time": { "types": ["string"], "semantic": { "type": "temporal-date" }, "nullable": false }
          }
        }"""
        val ES_SOURCES = listOf(
            HostTestApp::class.java,
            ElasticsearchOwnSnapshotsTest.ElasticsearchClientConfiguration::class.java,
            MongoClientConfiguration::class.java,
        )
        val CH_SOURCES = listOf(
            HostTestApp::class.java,
            HostClickHouseSinkTest.PublishingManifest::class.java,
            MongoClientConfiguration::class.java,
        )
    }
}
