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

package me.ahoo.wow.clickhouse.sink

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.tck.containers.ClickHouseCluster
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.clickhouse.ClickHouseContainer
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Multi-node ClickHouse cluster integration coverage for #11278:
 * - `two_shards`: dropping `_state_local` on remote shard `ch2` while the Sink connects to `ch1` pauses writes and
 *   `stampAll` with [SinkDestinationRemovedException] across `auto`, `validate`, and `none`.
 * - `one_shard`: on coordinator-only node `ch1` (which never hosts `_local` or MVs) under `ddl: none`, normal writes
 *   succeed, an unrelated remote `Code: 60` rethrows raw `ServerException(60)` (not [SinkDestinationRemovedException]),
 *   dropping `ch2`'s `_state_local` pauses with [SinkDestinationRemovedException], and switching to `ddl: validate`
 *   refuses with [SinkRefusedException] rather than falsely claiming removal.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseClusterRemovedLocalTableTest {
    private val order = AggregateType("shop", "order")
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = order.context,
                aggregates = listOf(AggregateManifest(order.name, state = StateManifest("#/\$defs/OrderState"))),
            ),
        ),
        defs = mapOf(
            "OrderState" to mapOf(
                "type" to "object",
                "properties" to mapOf("status" to mapOf("type" to "string")),
            ),
        ),
    )

    private val cluster = WowContainers.clickHouseCluster
    private val ch1: Client = clientFor(cluster.first)
    private val ch2: Client = clientFor(cluster.second)
    private val databases = mutableListOf<String>()

    private fun clientFor(container: ClickHouseContainer): Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()

    private fun execute(client: Client, sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun newDb(prefix: String): String {
        val db = "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        databases += db
        execute(ch1, "CREATE DATABASE $db")
        execute(ch2, "CREATE DATABASE $db")
        return db
    }

    @BeforeAll
    fun ready() {
        execute(ch1, "SELECT 1")
        execute(ch2, "SELECT 1")
    }

    @AfterAll
    fun tearDown() {
        databases.forEach { db ->
            runCatching { execute(ch1, "DROP DATABASE IF EXISTS $db") }
            runCatching { execute(ch2, "DROP DATABASE IF EXISTS $db") }
        }
        ch1.close()
        ch2.close()
    }

    private fun schemaOf(db: String): ClickHouseSinkSchema =
        ClickHouseSinks(ClientStatements(ch1), manifest, ClickHouseSinkOptions(database = db)).schemaOf(order)

    private fun createLocalObjects(client: Client, schema: ClickHouseSinkSchema) {
        schema.ddl.forEach { ddl ->
            val local = ddl
                .replace("`${schema.stateEvents}`", "`${schema.stateEvents}_local`")
                .replace("`${schema.state}`", "`${schema.state}_local`")
                .replace("`${schema.events}`", "`${schema.events}_local`")
            execute(client, local)
        }
    }

    private fun createDistributedTables(client: Client, schema: ClickHouseSinkSchema, clusterName: String) {
        val db = schema.database
        listOf(schema.stateEvents, schema.state, schema.events).forEach { name ->
            val obj = schema.expected.first { it.name == name }
            val stored = obj.columns.orEmpty().map { col -> "`${col.name}` ${col.type}" }
            val cols = (stored + obj.computed.map { it.definition }).joinToString(", ")
            execute(
                client,
                "CREATE TABLE `$db`.`$name` ($cols) " +
                    "ENGINE = Distributed('$clusterName', `$db`, `${name}_local`, sipHash64(tenant_id, aggregate_id)) " +
                    "COMMENT '${ClickHouseSinkSchema.FORMAT_COMMENT}'",
            )
        }
        execute(client, schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint)))
    }

    private fun recordOf(id: String, version: Int): StateEventRecord = StateEventRecord(
        ref = order.ref("tenant-1", id),
        version = version,
        commandId = "cmd-$id-$version",
        requestId = "req-$id-$version",
        commandType = "shop.order.Place",
        commitTime = 1_760_000_000_000L + version,
        events = listOf(StateEventPayload("placed", 1, WowJson.mapper.readTree("""{"v":$version}"""))),
        state = PublishedState(version, "fp-1", WowJson.mapper.readTree("""{"status":"CREATED"}""")),
        scope = Scope("owner-1", null),
        deleted = false,
        access = mapOf("owner" to "owner-1"),
        causation = Causation("corr-1", "up@1"),
        headers = emptyMap(),
        operator = Operator("alice", "tenant-1", actedElsewhere = false),
        accessVersion = version,
        accessEpoch = 0,
    )

    private fun checkpoints(advanced: AtomicBoolean): SinkCheckpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
        override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
    }

    @Test
    fun `two_shards pauses write and stampAll with SinkDestinationRemovedException when remote ch2 drops _state_local`(): Unit =
        runTest {
            val db = newDb("ch_two_shards")
            val schema = schemaOf(db)
            createLocalObjects(ch1, schema)
            createLocalObjects(ch2, schema)
            createDistributedTables(ch1, schema, ClickHouseCluster.TWO_SHARDS)
            createDistributedTables(ch2, schema, ClickHouseCluster.TWO_SHARDS)

            // Batch enough distinct aggregate IDs so rows shard to both ch1 and ch2.
            val batch = (1..20).map { recordOf("order-$it", version = 1) }
            val advanced = AtomicBoolean(false)
            val noneSink = ClickHouseSinks(
                ClientStatements(ch1),
                manifest,
                ClickHouseSinkOptions(database = db, ddl = Ddl.NONE),
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints(advanced),
            ).sinkOf("shop", "order")
            noneSink.write(batch)
            ch2.queryAll("SELECT count() AS n FROM `$db`.`${schema.state}_local`")
                .single().getLong("n").assert().isGreaterThan(0L)

            // Drop _state_local on remote shard ch2 ONLY while ch1 still has its own _state_local intact.
            advanced.set(true)
            execute(ch2, "DROP TABLE `$db`.`${schema.state}_local`")

            val nextBatch = (1..20).map { recordOf("order-$it", version = 2) }
            listOf(Ddl.NONE, Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
                val sink = ClickHouseSinks(
                    ClientStatements(ch1),
                    manifest,
                    ClickHouseSinkOptions(database = db, ddl = ddl),
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints(advanced),
                ).sinkOf("shop", "order")
                val writeErr = assertThrows<SinkDestinationRemovedException>("write ddl=$ddl") {
                    sink.write(nextBatch)
                }
                writeErr.message.assert().contains("${schema.state} -> $db.${schema.state}_local")
                ClickHouseFailures.codeOf(checkNotNull(writeErr.cause)).assert()
                    .isEqualTo(ClickHouseFailures.UNKNOWN_TABLE_CODE)

                val stampErr = assertThrows<SinkDestinationRemovedException>("stampAll ddl=$ddl") {
                    sink.stampAll(
                        (1..20).map {
                            AccessStamp(order.ref("tenant-1", "order-$it"), mapOf("owner" to "u2"), 2, 1, 1, 2)
                        },
                    )
                }
                stampErr.message.assert().contains("${schema.state} -> $db.${schema.state}_local")
            }
        }

    @Test
    fun `one_shard coordinator ch1 handles unrelated code 60 without false removal and pauses when ch2 drops _state_local`(): Unit =
        runTest {
            val db = newDb("ch_one_shard")
            val schema = schemaOf(db)
            // Only shard ch2 hosts _local tables and MVs; coordinator ch1 holds only Distributed tables + _state_flat.
            createLocalObjects(ch2, schema)
            createDistributedTables(ch1, schema, ClickHouseCluster.ONE_SHARD)

            val advanced = AtomicBoolean(false)
            val sink = ClickHouseSinks(
                ClientStatements(ch1),
                manifest,
                ClickHouseSinkOptions(database = db, ddl = Ddl.NONE),
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints(advanced),
            ).sinkOf("shop", "order")
            sink.write(listOf(recordOf("order-1", version = 1)))
            ch2.queryAll("SELECT count() AS n FROM `$db`.`${schema.state}_local`")
                .single().getLong("n").assert().isEqualTo(1L)

            advanced.set(true)

            // 1. Switching coordinator ch1 to ddl=validate refuses as uninspectable (NOT SinkDestinationRemovedException).
            val validateSink = ClickHouseSinks(
                ClientStatements(ch1),
                manifest,
                ClickHouseSinkOptions(database = db, ddl = Ddl.VALIDATE),
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints(advanced),
            ).sinkOf("shop", "order")
            assertThrows<SinkRefusedException> { validateSink.prepare() }
                .message.assert().contains("Distributed table whose local table cannot be inspected")

            // 2. Unrelated custom MV on ch2 whose target table was dropped -> raw code 60, NOT SinkDestinationRemovedException.
            execute(ch2, "CREATE TABLE `$db`.`custom_audit` (id String) ENGINE = MergeTree() ORDER BY id")
            execute(
                ch2,
                "CREATE MATERIALIZED VIEW `$db`.`custom_audit_mv` TO `$db`.`custom_audit` AS " +
                    "SELECT id FROM `$db`.`${schema.stateEvents}_local`",
            )
            execute(ch2, "DROP TABLE `$db`.`custom_audit`")
            val raw = assertThrows<ServerException> { sink.write(listOf(recordOf("order-2", version = 1))) }
            raw.code.assert().isEqualTo(ClickHouseFailures.UNKNOWN_TABLE_CODE)

            // 3. Remove custom MV and drop ch2's _state_local -> coordinator ch1 pauses with SinkDestinationRemovedException.
            execute(ch2, "DROP VIEW `$db`.`custom_audit_mv`")
            execute(ch2, "DROP TABLE `$db`.`${schema.state}_local`")
            val removed = assertThrows<SinkDestinationRemovedException> {
                sink.write(listOf(recordOf("order-3", version = 1)))
            }
            removed.message.assert().contains("${schema.state} -> $db.${schema.state}_local")
            ClickHouseFailures.codeOf(checkNotNull(removed.cause)).assert()
                .isEqualTo(ClickHouseFailures.UNKNOWN_TABLE_CODE)
        }

    @Test
    fun `two_shards pauses write with SinkDestinationRemovedException when remote ch2 drops _state_events_local`(): Unit =
        runTest {
            val db = newDb("ch_two_shards_base")
            val schema = schemaOf(db)
            createLocalObjects(ch1, schema)
            createLocalObjects(ch2, schema)
            createDistributedTables(ch1, schema, ClickHouseCluster.TWO_SHARDS)
            createDistributedTables(ch2, schema, ClickHouseCluster.TWO_SHARDS)

            val batch = (1..20).map { recordOf("order-$it", version = 1) }
            val advanced = AtomicBoolean(false)
            ClickHouseSinks(
                ClientStatements(ch1),
                manifest,
                ClickHouseSinkOptions(database = db, ddl = Ddl.NONE),
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints(advanced),
            ).sinkOf("shop", "order").write(batch)
            ch2.queryAll("SELECT count() AS n FROM `$db`.`${schema.stateEvents}_local`")
                .single().getLong("n").assert().isGreaterThan(0L)

            // Drop _state_events_local on remote shard ch2 only while ch1 retains all local tables.
            advanced.set(true)
            execute(ch2, "DROP TABLE `$db`.`${schema.stateEvents}_local`")

            val nextBatch = (1..20).map { recordOf("order-$it", version = 2) }
            listOf(Ddl.NONE, Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
                val sink = ClickHouseSinks(
                    ClientStatements(ch1),
                    manifest,
                    ClickHouseSinkOptions(database = db, ddl = ddl),
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints(advanced),
                ).sinkOf("shop", "order")
                val writeErr = assertThrows<SinkDestinationRemovedException>("write ddl=$ddl") {
                    sink.write(nextBatch)
                }
                writeErr.message.assert().contains("${schema.stateEvents} -> $db.${schema.stateEvents}_local")
            }
        }
}
