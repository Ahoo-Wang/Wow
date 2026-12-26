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
import com.clickhouse.client.api.query.GenericRecord
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unit coverage of remote-shard error-cause missing-object matching, coordinator-only (`is_local = 0`) node
 * classification, and [ClientStatements.hasLocalShard] macro expansion / access-denied handling (#11278).
 */
class ClickHouseSinkClusterDetectionTest {
    private val advanced = AtomicBoolean(true)
    private val checkpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
        override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
    }

    private fun newSchema(db: String = "default"): ClickHouseSinkSchema =
        ClickHouseSinks(RecordingStatements(), SinkFixtures.MANIFEST, ClickHouseSinkOptions(database = db))
            .schemaOf(ORDER)

    private fun distributedSnapshot(
        schema: ClickHouseSinkSchema,
        cluster: String = "two_shards",
        localDb: String = schema.database,
        includeMvs: Boolean = true,
        localResolved: Boolean = true,
    ): TableMetadataSnapshot {
        val objects = linkedMapOf<String, TableObjectMetadata>()
        listOf(schema.stateEvents, schema.state, schema.events).forEach { name ->
            val engine = if (localResolved) {
                ClickHouseEngine(
                    "ReplacingMergeTree",
                    null,
                    "tenant_id, aggregate_id",
                    "",
                    null,
                    "`$localDb`.`${name}_local`"
                )
            } else {
                ClickHouseEngine(DistributedFinal.DISTRIBUTED, null, "", "", null)
            }
            objects[name] = TableObjectMetadata(
                name = name,
                uuid = "u-$name",
                comment = ClickHouseSinkSchema.FORMAT_COMMENT,
                columns = emptyList(),
                engine = engine,
                view = null,
                distributedTarget = DistributedTarget(cluster, localDb, "${name}_local"),
            )
        }
        if (includeMvs) {
            listOf(schema.stateView, schema.eventsView).forEach { name ->
                objects[name] = TableObjectMetadata(
                    name = name,
                    uuid = "u-$name",
                    comment = ClickHouseSinkSchema.FORMAT_COMMENT,
                    columns = emptyList(),
                    engine = null,
                    view = null,
                )
            }
        }
        val queried = schema.expected.filter { it.name != schema.stateFlat }.map { it.name }.toSet()
        return TableMetadataSnapshot(schema.database, objects, queried)
    }

    private fun err(code: Int, message: String) = ServerException(code, message, 404, "q-$code")

    @Test
    fun `remote shard code 60 and 81 causes match Distributed local targets and front tables across quoting styles`(): Unit =
        runTest {
            val schema = newSchema("my-db")
            val validator = ClickHouseSinkValidator(schema, RecordingStatements(), ClickHouseCatalog.ADDITIVE_COLUMNS)
            val snap = distributedSnapshot(schema, localDb = "shard-db", localResolved = true)
            val proc = ClickHouseSinks.processorOf(2)

            val matchingTableCauses = listOf(
                err(60, "Received from ch2:9000. Table `shard-db`.`${schema.state}_local` does not exist."),
                err(60, "Table \"shard-db\".\"${schema.state}_local\" (1234-uuid) doesn't exist."),
                err(60, "Target table '`shard-db`.`${schema.state}_local`' of view 'my-db.mv' doesn't exists."),
                err(60, "Target table '${schema.state}_local' of view my_db.mv does not exist."),
                err(60, "Unknown table expression identifier '${schema.state}_local'"),
                err(
                    279,
                    "All connection tries failed. Log: There is no table `shard-db`.`${schema.state}_local` " +
                        "on server: ch2:9000",
                ),
                err(60, "InTable ignore; Table ${schema.state}_local does not exist"),
            )
            matchingTableCauses.forEach { cause ->
                val thrown = assertThrows<SinkDestinationRemovedException>(cause.message.orEmpty()) {
                    validator.checkNotRemoved(proc, checkpoints, cause = cause, snapshot = snap)
                }
                thrown.cause.assert().isSameAs(cause)
                thrown.message.assert().contains("${schema.state} -> shard-db.${schema.state}_local")
            }

            // Front table match via cause.
            val frontCause = err(60, "Table `my-db`.`${schema.events}` does not exist.")
            assertThrows<SinkDestinationRemovedException> {
                validator.checkNotRemoved(proc, checkpoints, cause = frontCause, snapshot = snap)
            }.message.assert().contains(schema.events)

            // Remote UNKNOWN_DATABASE (81) naming shard-db matches Distributed local targets in shard-db.
            val dbCause = err(81, "Received from ch2:9000. DB::Exception: Database `shard-db` does not exist.")
            assertThrows<SinkDestinationRemovedException> {
                validator.checkNotRemoved(proc, checkpoints, cause = dbCause, snapshot = snap)
            }.message.assert().contains("${schema.state} -> shard-db.${schema.state}_local")
        }

    @Test
    fun `unrelated or malformed code 60 and 81 causes do not trigger SinkDestinationRemovedException`(): Unit =
        runTest {
            val schema = newSchema("my-db")
            val validator = ClickHouseSinkValidator(schema, RecordingStatements(), ClickHouseCatalog.ADDITIVE_COLUMNS)
            val snap = distributedSnapshot(schema, localDb = "shard-db", localResolved = true)

            val nonMatchingCauses = listOf(
                err(60, "Table `shard-db`.custom_audit does not exist."),
                err(60, "Table `shard-db`.`${schema.state}_local` (unclosed uuid does not exist"),
                err(60, "Target table 'shard-db.${schema.state}_local' of view 'unclosed doesn't exist"),
                err(60, "Target table 'shard-db.${schema.state}_local' of view "),
                err(60, "Target table 'unclosed does not exist"),
                err(60, "Target table 'shard-db.${schema.state}_local trailing' does not exist"),
                err(60, "Target table '' does not exist"),
                err(60, "Table `unclosed does not exist"),
                err(60, "Table `` does not exist"),
                err(60, "Table `shard-db`. does not exist"),
                err(60, "Table "),
                err(60, "Unknown table expression identifier "),
                err(81, "Database other_db does not exist."),
                err(81, "Database "),
                err(279, "All connection tries failed. Connection refused"),
                err(279, "All connection tries failed. Log: There is no table "),
                err(279, "All connection tries failed. Log: There is no table`db`.`t` on server: ch2:9000"),
                err(279, "All connection tries failed. Log: There is no table `db`.`t` elsewhere"),
                err(279, "All connection tries failed. Log: There is no table `db`.`t` on server: "),
                err(279, "All connection tries failed. Log: There is no table `db`.`t` on server: ch2"),
                err(279, "All connection tries failed. Log: There is no table `db`.`t` on server: ch2:abc"),
                err(47, "Table `shard-db`.`${schema.state}_local` does not exist."),
                IllegalStateException("no server code"),
            )
            nonMatchingCauses.forEach { cause ->
                validator.checkNotRemoved(ClickHouseSinks.processorOf(2), checkpoints, cause = cause, snapshot = snap)
            }
            ClickHouseMissingObjects.isAllRemoteMissingTable(err(279, "Connection refused")).assert().isFalse()
            ClickHouseMissingObjects.isAllRemoteMissingTable(err(60, "There is no table x")).assert().isFalse()
            ClickHouseMissingObjects.isAllRemoteMissingTable(ServerException(279, null, 500, "q")).assert().isFalse()
        }

    @Test
    fun `code 279 pauses only when every logged attempt names a missing Sink table and stays unavailable on mixed causes`(): Unit =
        runTest {
            val schema = newSchema("my-db")
            val snap = distributedSnapshot(schema, localDb = "shard-db", localResolved = true)
            val proc = ClickHouseSinks.processorOf(2)
            val validator = ClickHouseSinkValidator(schema, RecordingStatements(), ClickHouseCatalog.ADDITIVE_COLUMNS)

            // (a) Single attempt missing Sink table (real client-v2 one-line format) -> removed.
            val single = err(
                279,
                "All connection tries failed. Log: There is no table `shard-db`.`${schema.state}_local` " +
                    "on server: ch2:9000 : While executing Remote. (ALL_CONNECTION_TRIES_FAILED)",
            )
            ClickHouseMissingObjects.isAllRemoteMissingTable(single).assert().isTrue()
            assertThrows<SinkDestinationRemovedException> {
                validator.checkNotRemoved(proc, checkpoints, cause = single, snapshot = snap)
            }.message.assert().contains("${schema.state} -> shard-db.${schema.state}_local")

            // (b) Multiple one-line attempts (client-v2 collapsed whitespace, IPv4 + IPv6) ALL missing Sink table -> removed.
            val allMissingOneLine = err(
                279,
                "All connection tries failed. Log: " +
                    "There is no table `shard-db`.`${schema.state}_local` on server: ch2a:9000 " +
                    "There is no table `shard-db`.`${schema.state}_local` on server: [::1]:9000. " +
                    ": While executing Remote. (ALL_CONNECTION_TRIES_FAILED)",
            )
            ClickHouseMissingObjects.isAllRemoteMissingTable(allMissingOneLine).assert().isTrue()
            assertThrows<SinkDestinationRemovedException> {
                validator.checkNotRemoved(proc, checkpoints, cause = allMissingOneLine, snapshot = snap)
            }.message.assert().contains("${schema.state} -> shard-db.${schema.state}_local")

            // (c) Newline-separated multi-attempt missing Sink table -> removed.
            val allMissingMultiline = err(
                279,
                "All connection tries failed. Log:\n" +
                    "There is no table `shard-db`.`${schema.state}_local` on server: ch2a:9000\n" +
                    "There is no table `shard-db`.`${schema.state}_local` on server: 10.0.0.2:9000\n" +
                    ": While executing Remote. (ALL_CONNECTION_TRIES_FAILED)",
            )
            ClickHouseMissingObjects.isAllRemoteMissingTable(allMissingMultiline).assert().isTrue()
            assertThrows<SinkDestinationRemovedException> {
                validator.checkNotRemoved(proc, checkpoints, cause = allMissingMultiline, snapshot = snap)
            }.message.assert().contains("${schema.state} -> shard-db.${schema.state}_local")
        }

    @Test
    fun `code 279 with mixed network or unrelated-table attempts keeps StorageUnavailableException`(): Unit =
        runTest {
            val schema = newSchema("my-db")
            val snap = distributedSnapshot(schema, localDb = "shard-db", localResolved = true)
            val proc = ClickHouseSinks.processorOf(2)
            val validator = ClickHouseSinkValidator(schema, RecordingStatements(), ClickHouseCatalog.ADDITIVE_COLUMNS)

            // One-line mixed attempts in BOTH orders (client-v2 collapses newlines to spaces) -> StorageUnavailableException.
            val mixedMissingFirst = StorageUnavailableException(
                "ClickHouse is unavailable",
                err(
                    279,
                    "All connection tries failed. Log: " +
                        "There is no table `shard-db`.`${schema.state}_local` on server: ch2a:9000 " +
                        "Code: 210. DB::NetException: Connection refused (ch2b:9000) " +
                        ": While executing Remote. (ALL_CONNECTION_TRIES_FAILED)",
                ),
            )
            val mixedNetworkFirst = StorageUnavailableException(
                "ClickHouse is unavailable",
                err(
                    279,
                    "All connection tries failed. Log: " +
                        "Code: 210. DB::NetException: Connection refused (ch2b:9000) " +
                        "There is no table `shard-db`.`${schema.state}_local` on server: ch2a:9000 " +
                        ": While executing Remote. (ALL_CONNECTION_TRIES_FAILED)",
                ),
            )
            listOf(mixedMissingFirst, mixedNetworkFirst).forEach { mixed ->
                ClickHouseMissingObjects.isAllRemoteMissingTable(mixed).assert().isFalse()
                validator.checkNotRemoved(proc, checkpoints, cause = mixed, snapshot = snap)
            }

            // One-line mixed Sink table + unrelated table -> stays StorageUnavailableException.
            val mixedUnrelated = StorageUnavailableException(
                "ClickHouse is unavailable",
                err(
                    279,
                    "All connection tries failed. Log: " +
                        "There is no table `shard-db`.`${schema.state}_local` on server: ch2a:9000 " +
                        "There is no table `shard-db`.`custom_other` on server: ch2b:9000 " +
                        "(ALL_CONNECTION_TRIES_FAILED)",
                ),
            )
            ClickHouseMissingObjects.isAllRemoteMissingTable(mixedUnrelated).assert().isTrue()
            validator.checkNotRemoved(proc, checkpoints, cause = mixedUnrelated, snapshot = snap)

            // Verify ClickHouseSink.onTables preserves StorageUnavailableException on all mixed forms.
            listOf(mixedMissingFirst, mixedNetworkFirst, mixedUnrelated).forEach { unavailable ->
                val base = RecordingStatements().also { it.create(schema) }
                val statements = object : ClickHouseStatements by base {
                    override suspend fun snapshot(database: String, names: Collection<String>) = snap
                    override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                        if (!table.endsWith("`${ClickHouseCatalog.TABLE}`")) throw unavailable
                    }
                }
                val sink = ClickHouseSink(schema, statements, Ddl.NONE, processor = proc, sinkCheckpoints = checkpoints)
                assertThrows<StorageUnavailableException> {
                    sink.write(listOf(recordOf(version = 1)))
                }.assert().isSameAs(unavailable)
            }
        }

    @Test
    fun `missing system clusters grant (hasLocalShard false) still pauses dropped view and dropped local table on shard member`(): Unit =
        runTest {
            val schema = newSchema()
            val proc = ClickHouseSinks.processorOf(2)

            // 1. Dropped _state_mv on a shard member with hasLocalShard = false (497): pauses and runs 0 DDL under auto.
            val baseMv = RecordingStatements()
            val mvSnap = distributedSnapshot(schema, includeMvs = true, localResolved = true).let { full ->
                val kept = schema.expected.filter { it.name != schema.stateFlat && it.name != schema.stateView }
                    .mapNotNull { obj ->
                        full.comment(obj.name)?.let {
                            obj.name to TableObjectMetadata(
                                obj.name,
                                full.uuid(obj.name),
                                it,
                                full.columns(obj.name),
                                full.engine(obj.name),
                                full.view(obj.name),
                                full.distributedTarget(obj.name),
                            )
                        }
                    }.toMap()
                TableMetadataSnapshot(schema.database, kept, full.queried)
            }
            val mvStatements = object : ClickHouseStatements by baseMv {
                override suspend fun hasLocalShard(cluster: String): Boolean? = null
                override suspend fun snapshot(database: String, names: Collection<String>) = mvSnap
            }
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val sink = ClickHouseSink(schema, mvStatements, ddl, processor = proc, sinkCheckpoints = checkpoints)
                assertThrows<SinkDestinationRemovedException>("dropped mv ddl=$ddl") { sink.prepare() }
                    .message.assert().contains(schema.stateView)
                baseMv.executed.assert().isEmpty()
            }

            // 2. Dropped _state_local on a shard member with hasLocalShard = null (497): subsequent prepare still pauses.
            val baseLocal = RecordingStatements()
            val localSnap = distributedSnapshot(schema, includeMvs = true, localResolved = false)
            val localStatements = object : ClickHouseStatements by baseLocal {
                override suspend fun hasLocalShard(cluster: String): Boolean? = null
                override suspend fun snapshot(database: String, names: Collection<String>) = localSnap
            }
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val sink = ClickHouseSink(schema, localStatements, ddl, processor = proc, sinkCheckpoints = checkpoints)
                assertThrows<SinkDestinationRemovedException>("dropped local ddl=$ddl") { sink.prepare() }
                    .message.assert().contains("${schema.state} -> default.${schema.state}_local")
                baseLocal.executed.assert().isEmpty()
            }
        }

    @Test
    fun `explicit false from system clusters overrides observedLocalClusters while null (497) falls back to it`(): Unit =
        runTest {
            val schema = newSchema()
            val proc = ClickHouseSinks.processorOf(2)
            var shardAnswer: Boolean? = false
            val lbStatements = object : ClickHouseStatements by RecordingStatements() {
                override suspend fun hasLocalShard(cluster: String): Boolean? = shardAnswer
            }
            val validator = ClickHouseSinkValidator(schema, lbStatements, ClickHouseCatalog.ADDITIVE_COLUMNS)
            validator.checkNotRemoved(proc, checkpoints, snapshot = distributedSnapshot(schema, localResolved = true))
            val allDropped = distributedSnapshot(schema, includeMvs = false, localResolved = false)

            // Authoritative false from system.clusters (coordinator node behind LB): must NOT report removal.
            validator.checkNotRemoved(proc, checkpoints, snapshot = allDropped)

            // Unknown (null / 497): falls back to observedLocalClusters and reports SinkDestinationRemovedException.
            shardAnswer = null
            assertThrows<SinkDestinationRemovedException> {
                validator.checkNotRemoved(proc, checkpoints, snapshot = allDropped)
            }.message.assert().contains("${schema.state} -> default.${schema.state}_local")
        }

    @Test
    fun `coordinator-only node (is_local = 0) ignores missing local tables and shard-only MVs while still catching removed front table`(): Unit =
        runTest {
            val schema = newSchema()
            val base = RecordingStatements()
            val statements = object : ClickHouseStatements by base {
                override suspend fun hasLocalShard(cluster: String): Boolean? = false
            }
            val validator = ClickHouseSinkValidator(schema, statements, ClickHouseCatalog.ADDITIVE_COLUMNS)
            val snap = distributedSnapshot(schema, cluster = "one_shard", includeMvs = false, localResolved = false)

            // No cause + coordinator node: neither unresolved _local nor absent MVs trigger removal.
            validator.checkNotRemoved(ClickHouseSinks.processorOf(2), checkpoints, snapshot = snap)

            // Unrelated code 60 on coordinator node: still does not trigger removal.
            val unrelated = ServerException(60, "Table default.custom_audit does not exist.", 404, "q-unrelated")
            validator.checkNotRemoved(ClickHouseSinks.processorOf(2), checkpoints, cause = unrelated, snapshot = snap)

            // Remote code 60 naming _state_local on coordinator node DOES trigger removal.
            val remoteLocal = ServerException(60, "Table default.${schema.state}_local does not exist.", 404, "q-local")
            assertThrows<SinkDestinationRemovedException> {
                validator.checkNotRemoved(
                    ClickHouseSinks.processorOf(2),
                    checkpoints,
                    cause = remoteLocal,
                    snapshot = snap
                )
            }.message.assert().contains("${schema.state} -> default.${schema.state}_local")
        }

    @Test
    fun `ClientStatements hasLocalShard expands macros, handles 497 safely, and distributedTargetOf parses cluster names`(): Unit =
        runTest {
            val client = mockk<Client>()
            val statements = ClientStatements(client, dispatcher = Dispatchers.Unconfined)
            val denied = ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "ACCESS_DENIED", 403, "q-497")
            val other = ServerException(47, "UNKNOWN_IDENTIFIER", 500, "q-47")

            val macroRow = mockk<GenericRecord> {
                every { getString("macro") } returns "cluster"
                every { getString("substitution") } returns "prod_cluster"
            }
            every { client.queryAll(ClientStatements.MACROS_SQL, any<QuerySettings>()) } returns listOf(macroRow)
            every {
                client.queryAll(ClientStatements.LOCAL_SHARD_SQL, any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                when (secondArg<Map<String, Any>>()["cluster"]) {
                    "prod_cluster" -> listOf(mockk { every { getLong("n") } returns 1L })
                    "remote_only" -> listOf(mockk { every { getLong("n") } returns 0L })
                    "empty_rows" -> emptyList()
                    "denied_cluster" -> throw denied
                    "broken_cluster" -> throw other
                    else -> emptyList()
                }
            }

            statements.hasLocalShard("").assert().isEqualTo(false)
            statements.hasLocalShard("{cluster}").assert().isEqualTo(true)
            statements.hasLocalShard("remote_only").assert().isEqualTo(false)
            statements.hasLocalShard("empty_rows").assert().isEqualTo(false)
            statements.hasLocalShard("{unknown_macro}").assert().isNull()
            statements.hasLocalShard("stray_brace}").assert().isNull()
            statements.hasLocalShard("denied_cluster").assert().isNull()
            assertThrows<ServerException> { statements.hasLocalShard("broken_cluster") }.assert().isSameAs(other)

            // 497 on system.macros returns null (unknown); non-497 rethrows.
            every { client.queryAll(ClientStatements.MACROS_SQL, any<QuerySettings>()) } throws denied
            statements.hasLocalShard("{cluster}").assert().isNull()
            every { client.queryAll(ClientStatements.MACROS_SQL, any<QuerySettings>()) } throws other
            assertThrows<ServerException> { statements.hasLocalShard("{cluster}") }.assert().isSameAs(other)

            // distributedTargetOf parses quoted and bare cluster names and rejects empty cluster.
            ClientStatements.distributedTargetOf(
                "db",
                ClientStatements.TableRow("Distributed", "Distributed(my_cluster, db, t_local)", "", ""),
            ).assert().isEqualTo(DistributedTarget("my_cluster", "db", "t_local"))
            ClientStatements.distributedTargetOf(
                "db",
                ClientStatements.TableRow("Distributed", "Distributed('', db, t_local)", "", ""),
            ).assert().isNull()
        }
}
