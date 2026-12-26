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

package me.ahoo.wow.clickhouse.query

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clickhouse.client.api.Client
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Real ClickHouse integration tests for three-valued table visibility, `SHOW TABLES`-only grants, dropped catalog view
 * sources (`409` `sourceTableMissing`), and real ClickHouse `497` (`ACCESS_DENIED`) message parsing including quoted
 * identifiers.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseDatasetVisibilityIntegrationTest {
    private val container = WowContainers.newClickHouse().withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
    private lateinit var admin: Client

    @BeforeAll
    fun start() {
        container.start()
        admin = Client.Builder()
            .addEndpoint(container.httpUrl)
            .setUsername(container.username)
            .setPassword(container.password)
            .build()
    }

    @AfterAll
    fun stop() {
        if (::admin.isInitialized) admin.close()
        container.close()
    }

    private fun exec(sql: String) {
        admin.execute(sql).get(30, TimeUnit.SECONDS).close()
    }

    private fun clientFor(user: String, password: String = "reader_pw"): Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(user)
        .setPassword(password)
        .build()

    private fun stateDataset(
        db: String,
        table: String,
        name: DatasetName = DatasetName.of("shop", "order_vis"),
        bindAccess: Boolean = true,
    ): QueryDataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("aggregate_id")
        if (bindAccess) access("shop.order", "aggregate_id")
        storage(WowJson.mapper.createObjectNode().put("table", "$db.$table"))
        listOf("tenant_id", "aggregate_id").forEach { col ->
            field(col) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        field("amount") {
            types(QueryValueType.INTEGER)
            nullable(false)
        }
    }

    private suspend fun compile(dataset: QueryDataset, bindings: ClickHouseDatasetBindings): QueryModelSchema {
        val datasets = QueryDatasets(listOf(dataset))
        return QueryModelCompiler.of(datasets = datasets)
            .compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), bindings.binding(dataset)!!.storage)
            .schema()
    }

    private fun seedDefinerFixture(db: String, user: String) {
        exec("CREATE DATABASE IF NOT EXISTS $db")
        exec(
            """
            CREATE TABLE $db.shop__order__state (
                tenant_id String,
                aggregate_id String,
                version UInt32,
                access String,
                access_owner Nullable(String),
                amount Int64
            ) ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)
            """.trimIndent(),
        )
        exec(
            """
            INSERT INTO $db.shop__order__state VALUES
                ('t1', 'o1', 1, '{"owner":"alice"}', 'alice', 10),
                ('t1', 'o2', 1, '{"owner":"bob"}', 'bob', 20)
            """.trimIndent(),
        )
        exec(
            """
            CREATE VIEW $db.shop__order__state_flat
            SQL SECURITY DEFINER DEFINER = ${container.username} AS
            SELECT tenant_id, aggregate_id, access, access_owner, amount
            FROM $db.shop__order__state FINAL
            """.trimIndent(),
        )
        exec(
            """
            CREATE TABLE $db.custom_orders (
                tenant_id String,
                aggregate_id String,
                amount Int64
            ) ENGINE = MergeTree ORDER BY (tenant_id, aggregate_id)
            """.trimIndent(),
        )
        exec(
            """
            CREATE TABLE $db.show_only_table (
                tenant_id String,
                aggregate_id String,
                amount Int64
            ) ENGINE = MergeTree ORDER BY aggregate_id
            """.trimIndent(),
        )
        exec("CREATE USER $user IDENTIFIED BY 'reader_pw'")
        exec("GRANT SELECT ON $db.shop__order__state_flat TO $user")
        exec("GRANT SELECT ON $db.custom_orders TO $user")
        exec("GRANT SHOW TABLES ON $db.show_only_table TO $user")
    }

    @Test
    fun `DEFINER view works with _state hidden and SHOW TABLES only, validates FINAL under SHOW TABLES, and refuses dropped _state`(): Unit =
        runBlocking {
            val db = "vis_definer_db"
            val user = "vis_definer_reader"
            seedDefinerFixture(db, user)

            val advanced = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true
                override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
            }

            clientFor(user).use { reader ->
                val executor = ClickHouseExecutor(reader)
                val flatDs = stateDataset(db, "shop__order__state_flat")
                val opts = ClickHouseDatasetOptions(database = db, metadataTtl = Duration.ZERO)
                val bindings = ClickHouseDatasetBindings(
                    reader,
                    opts,
                    QueryDatasetSources.NONE,
                    sinkCheckpoints = advanced,
                )

                // 1. _state hidden -> lookupTable sees Hidden; DEFINER view still serves queries.
                executor.lookupTable(db, "shop__order__state").assert().isEqualTo(ObjectLookup.Hidden)
                val schema = compile(flatDs, bindings)
                bindings.binding(flatDs)!!.backend
                    .countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema))
                    .count.assert().isEqualTo(2L)

                // 2. Grant SHOW TABLES ONLY on _state -> Present with 0 columns; DEFINER view verifies FINAL and
                // serves queries, while custom_orders (semi-join) and show_only_table refuse at compile with 409.
                exec("GRANT SHOW TABLES ON $db.shop__order__state TO $user")
                val showOnly = executor.lookupTable(db, "shop__order__state") as ObjectLookup.Present
                showOnly.value.columns.assert().isEmpty()
                showOnly.value.supportsFinal.assert().isTrue()

                val flatSchemaShow = compile(flatDs, bindings)
                bindings.binding(flatDs)!!.backend
                    .countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), flatSchemaShow))
                    .count.assert().isEqualTo(2L)
                assertThrows<QueryDatasetUnavailableException> {
                    compile(stateDataset(db, "custom_orders", DatasetName.of("shop", "custom_show_only")), bindings)
                }.message.assert().contains("not readable")
                assertThrows<QueryDatasetUnavailableException> {
                    compile(
                        stateDataset(
                            db,
                            "show_only_table",
                            DatasetName.of("shop", "show_only_own"),
                            bindAccess = false
                        ),
                        bindings,
                    )
                }.message.assert().contains("not readable")

                // 3. Replace _state with non-merging MergeTree while keeping SHOW TABLES -> FINAL check refuses!
                exec("DROP TABLE $db.shop__order__state SYNC")
                exec(
                    "CREATE TABLE $db.shop__order__state (tenant_id String, aggregate_id String, access String, " +
                        "access_owner Nullable(String), amount Int64) ENGINE = MergeTree ORDER BY (tenant_id, aggregate_id)",
                )
                assertThrows<QuerySchemaValidationException> { compile(flatDs, bindings) }
                    .message.assert().contains("shop__order__state", "MergeTree")

                // 4. Drop _state under SHOW TABLES -> EXISTS TABLE returns 0 (Absent) -> 409 were removed.
                exec("DROP TABLE $db.shop__order__state SYNC")
                assertThrows<QueryDatasetUnavailableException> { compile(flatDs, bindings) }
                    .message.assert().contains("were removed")
            }
        }

    @Test
    fun `catalog view whose underlying source table is dropped answers 409 sourceTableMissing`(): Unit = runBlocking {
        val db = "vis_catalog_view_db"
        exec("CREATE DATABASE IF NOT EXISTS $db")
        exec(
            """
            CREATE TABLE $db.src_orders (
                tenant_id String,
                aggregate_id String,
                amount Int64
            ) ENGINE = MergeTree ORDER BY (tenant_id, aggregate_id)
            """.trimIndent(),
        )
        exec("INSERT INTO $db.src_orders VALUES ('t1', 'o1', 10), ('t1', 'o2', 20)")
        exec("CREATE VIEW $db.ds_bi_orders_v1 AS SELECT tenant_id, aggregate_id, amount FROM $db.src_orders")

        val ds = stateDataset(db, "ds_bi_orders_v1", DatasetName.of("bi", "orders_view"), bindAccess = false)
        val bindings = ClickHouseDatasetBindings(
            admin,
            ClickHouseDatasetOptions(database = db, metadataTtl = Duration.ofMinutes(5)),
        )
        val schema = compile(ds, bindings)
        val backend = bindings.binding(ds)!!.backend
        backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema))
            .count.assert().isEqualTo(2L)

        // Drop the underlying source table while the catalog view stays intact in system.tables.
        exec("DROP TABLE $db.src_orders SYNC")

        val listFailure = assertThrows<QueryDatasetUnavailableException> {
            backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList()
        }
        listFailure.message.assert()
            .contains("a source table or database it reads from does not exist")
            .doesNotContain(db, "ds_bi_orders_v1", "src_orders")

        val countFailure = assertThrows<QueryDatasetUnavailableException> {
            backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema))
        }
        countFailure.message.assert()
            .contains("a source table or database it reads from does not exist")
            .doesNotContain(db, "ds_bi_orders_v1", "src_orders")
    }

    private fun seedInvoker497Fixture(plainDb: String, quotedDb: String, quotedTable: String, user: String) {
        exec("CREATE DATABASE IF NOT EXISTS `$plainDb`")
        exec("CREATE DATABASE IF NOT EXISTS `$quotedDb`")
        exec(
            "CREATE TABLE `$plainDb`.`inner_orders` (tenant_id String, aggregate_id String, amount Int64) " +
                "ENGINE = MergeTree ORDER BY aggregate_id",
        )
        exec(
            "CREATE VIEW `$plainDb`.`outer_invoker_view` SQL SECURITY INVOKER AS " +
                "SELECT tenant_id, aggregate_id, amount FROM `$plainDb`.`inner_orders`",
        )
        exec(
            "CREATE TABLE `$quotedDb`.`$quotedTable` (tenant_id String, aggregate_id String, amount Int64) " +
                "ENGINE = MergeTree ORDER BY aggregate_id",
        )
        exec(
            "CREATE VIEW `$plainDb`.`outer_quoted_view` SQL SECURITY INVOKER AS " +
                "SELECT tenant_id, aggregate_id, amount FROM `$quotedDb`.`$quotedTable`",
        )
        exec("CREATE USER $user IDENTIFIED BY 'reader_pw'")
        exec("GRANT SELECT ON `$plainDb`.`outer_invoker_view` TO $user")
        exec("GRANT SELECT ON `$plainDb`.`outer_quoted_view` TO $user")
    }

    @Test
    fun `real ClickHouse 497 message parses both ordinary and quoted special-character inner table names`(): Unit =
        runBlocking {
            val plainDb = "vis_497_plain"
            val quotedDb = "vis-497.quoted"
            val quotedTable = "inner orders"
            val user = "vis_497_reader"
            seedInvoker497Fixture(plainDb, quotedDb, quotedTable, user)

            clientFor(user).use { reader ->
                val executor = ClickHouseExecutor(reader)
                val plainErr = assertThrows<Exception> {
                    executor.all(ClickHouseStatement("SELECT * FROM `$plainDb`.`outer_invoker_view`"))
                }
                ClickHouseFailures.codeOf(plainErr).assert().isEqualTo(ClickHouseFailures.ACCESS_DENIED_CODE)
                ClickHouseDatasetRelations.parseAccessDeniedTarget(plainErr)
                    .assert().isEqualTo(plainDb to "inner_orders")

                val quotedErr = assertThrows<Exception> {
                    executor.all(ClickHouseStatement("SELECT * FROM `$plainDb`.`outer_quoted_view`"))
                }
                ClickHouseFailures.codeOf(quotedErr).assert().isEqualTo(ClickHouseFailures.ACCESS_DENIED_CODE)
                ClickHouseDatasetRelations.parseAccessDeniedTarget(quotedErr)
                    .assert().isEqualTo(quotedDb to quotedTable)

                val ds = stateDataset(
                    plainDb,
                    "outer_quoted_view",
                    DatasetName.of("bi", "invoker_quoted"),
                    bindAccess = false,
                )
                val bindings = ClickHouseDatasetBindings(
                    reader,
                    ClickHouseDatasetOptions(database = plainDb, metadataTtl = Duration.ofMinutes(1)),
                )
                val schema = compile(ds, bindings)
                val logger = LoggerFactory.getLogger(QueryDatasetUnavailableException::class.java) as Logger
                val appender = ListAppender<ILoggingEvent>().apply { start() }
                logger.addAppender(appender)
                try {
                    val failure = assertThrows<QueryDatasetUnavailableException> {
                        bindings.binding(ds)!!.backend
                            .list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema))
                            .toList()
                    }
                    failure.message.assert()
                        .contains("not readable")
                        .doesNotContain(quotedDb, quotedTable, plainDb, "outer_quoted_view")
                } finally {
                    logger.detachAppender(appender)
                }
                appender.list
                    .filter { it.level == Level.WARN }
                    .map { it.formattedMessage }
                    .any { "[$quotedDb.$quotedTable]" in it }
                    .assert().isTrue()
            }
        }
}
