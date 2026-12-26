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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.schema.QuerySchemaException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.Duration

/** What only the ClickHouse backend does: deduplication, the declaration check, settings, timeouts and cancellation. */
class ClickHouseDatasetStorageTest {
    private val database = ClickHouseContainers.DATABASE
    private val factory = ClickHouseDatasetBindings(ClickHouseContainers.client)

    @Test
    fun `FINAL should read a replacing table's latest rows`(): Unit = runBlocking {
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.versions")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.versions (id String, tenant_id String, version UInt64) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY id",
        )
        ClickHouseContainers.execute("SYSTEM STOP MERGES $database.versions")
        ClickHouseContainers.execute("INSERT INTO $database.versions VALUES ('a', 't1', 1), ('b', 't1', 1)")
        ClickHouseContainers.execute("INSERT INTO $database.versions VALUES ('a', 't1', 2)")
        count(versions("NONE")).assert().isEqualTo(3L)
        count(versions("FINAL")).assert().isEqualTo(2L)
        val target = DatasetTarget(versions("FINAL"), factory)
        val schema = target.schema()
        val sort = listOf(Sort(QueryField("id"), Sort.Direction.ASC))
        val first = target.backend.paged(
            QueryAdmission.Trusted.paged(
                PagedQuery(MatchAllFilter, sort = sort, pagination = Pagination(1, 1), total = TotalMode.EXACT),
                schema,
            ),
        )
        first.total.assert().isEqualTo(2L)
        first.list.map { it["id"].stringValue() }.assert().containsExactly("a")
        first.list.single().has("__total").assert().isFalse()

        val pastEnd = target.backend.paged(
            QueryAdmission.Trusted.paged(
                PagedQuery(MatchAllFilter, sort = sort, pagination = Pagination(5, 1), total = TotalMode.EXACT),
                schema,
            ),
        )
        pastEnd.total.assert().isEqualTo(2L)
        pastEnd.list.assert().isEmpty()

        val emptyFirst = target.backend.paged(
            QueryAdmission.Trusted.paged(
                PagedQuery(
                    EqualFilter(QueryField("id"), "missing"),
                    pagination = Pagination(1, 1),
                    total = TotalMode.EXACT,
                ),
                schema,
            ),
        )
        emptyFirst.total.assert().isEqualTo(0L)
        emptyFirst.list.assert().isEmpty()

        val bounded = ClickHouseDatasetBindings(
            ClickHouseContainers.client,
            ClickHouseDatasetOptions(database = database, maxOffsetWindow = 2),
        )
        val boundedSchema = DatasetTarget(versions("FINAL"), bounded).schema()
        assertThrows<QueryRequestException> {
            QueryAdmission.Trusted.paged(
                PagedQuery(MatchAllFilter, pagination = Pagination(2, 2)),
                boundedSchema,
            )
        }.message.assert().contains("must not exceed 2")
    }

    @Test
    fun `FINAL should need an engine that merges rows`(): Unit = runBlocking {
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.plain")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.plain (id String, tenant_id String) ENGINE = MergeTree ORDER BY id"
        )
        val error = assertThrows<QuerySchemaException> { schema(dataset("plain", "FINAL") { }) }
        error.message.assert().contains("FINAL")
    }

    @Test
    fun `FINAL on Distributed tables should require a sorting-key-aligned sharding key and a merging local engine`(): Unit =
        runBlocking {
            createDistributedFinalFixture()
            count(dataset("dist_det", "NONE") { field("version") { types(QueryValueType.INTEGER) } })
                .assert().isEqualTo(3L)
            count(dataset("dist_det", "FINAL") { field("version") { types(QueryValueType.INTEGER) } })
                .assert().isEqualTo(2L)

            val rejectedTables = listOf(
                "dist_wrong_key",
                "dist_rand",
                "dist_nokey",
                "dist_plain",
                "dist_uninspectable",
            )
            rejectedTables.forEach { rejected ->
                assertThrows<QuerySchemaException>(rejected) {
                    schema(dataset(rejected, "FINAL") { field("version") { types(QueryValueType.INTEGER) } })
                }.message.assert().contains("FINAL")
            }
            assertThrows<QueryDatasetUnavailableException>("dist_remote") {
                schema(
                    dataset("dist_remote", "FINAL", name = "remote_absent") {
                        field("version") { types(QueryValueType.INTEGER) }
                    },
                )
            }.message.assert()
                .contains("source table or database")
                .doesNotContain("remote_only_local", "dist_remote")
        }

    private fun createDistributedFinalFixture() {
        listOf(
            "dist_det",
            "dist_wrong_key",
            "dist_rand",
            "dist_nokey",
            "dist_plain",
            "dist_remote",
            "dist_uninspectable",
            "dist_local",
            "dist_plain_local",
        ).forEach { ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.$it") }
        ClickHouseContainers.execute(
            "CREATE TABLE $database.dist_local (id String, tenant_id String, version UInt64) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, id)",
        )
        ClickHouseContainers.execute("SYSTEM STOP MERGES $database.dist_local")
        ClickHouseContainers.execute("INSERT INTO $database.dist_local VALUES ('a', 't1', 1), ('b', 't1', 1)")
        ClickHouseContainers.execute("INSERT INTO $database.dist_local VALUES ('a', 't1', 2)")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.dist_plain_local (id String, tenant_id String, version UInt64) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, id)",
        )
        listOf(
            "dist_det" to "AS $database.dist_local ENGINE = Distributed('default', $database, dist_local, sipHash64(tenant_id, id))",
            "dist_wrong_key" to "AS $database.dist_local ENGINE = Distributed('default', $database, dist_local, sipHash64(version))",
            "dist_rand" to "AS $database.dist_local ENGINE = Distributed('default', $database, dist_local, rand())",
            "dist_nokey" to "AS $database.dist_local ENGINE = Distributed('default', $database, dist_local)",
            "dist_plain" to "AS $database.dist_plain_local ENGINE = Distributed('default', $database, dist_plain_local, sipHash64(tenant_id, id))",
            "dist_remote" to "AS $database.dist_local ENGINE = Distributed('default', $database, remote_only_local, sipHash64(tenant_id, id))",
            "dist_uninspectable" to "AS $database.dist_local ENGINE = Distributed('default', '', dist_local, sipHash64(tenant_id, id))",
        ).forEach { (name, def) -> ClickHouseContainers.execute("CREATE TABLE $database.$name $def") }
    }

    @Test
    fun `a table that does not exist should leave the dataset unavailable`(): Unit = runBlocking {
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.absent")
        val error = assertThrows<QuerySchemaException> { schema(dataset("absent", "NONE") { }) }
        error.message.assert().contains("absent")
    }

    @Test
    @Suppress("LongMethod") // One table, then each fact of the declaration it confirms: a list, not steps.
    fun `the table should confirm the declaration`(): Unit = runBlocking {
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.declared")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.declared (id String, tenant_id String, amount Decimal(18, 2), " +
                "note Nullable(String), tags Array(String), maybe Array(Nullable(String)), " +
                "created_at DateTime64(3, 'UTC')) ENGINE = MergeTree ORDER BY id",
        )
        val invalid = mapOf<String, QueryDatasetBuilder.() -> Unit>(
            "a missing column" to { field("missing") { types(QueryValueType.STRING) } },
            "a type of another family" to { field("amount") { types(QueryValueType.STRING) } },
            "a non-null declaration of a Nullable column" to {
                field("note") {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            },
            "an array declared as a scalar" to { field("tags") { types(QueryValueType.STRING) } },
            "an array of another type" to {
                field("tags") {
                    kind(QueryValueKind.ARRAY)
                    items { types(QueryValueType.INTEGER) }
                }
            },
            "an unsupported column type" to {
                field("maybe") {
                    kind(QueryValueKind.ARRAY)
                    items { types(QueryValueType.STRING) }
                }
            },
            "a scalar declared as an array" to {
                field("amount") {
                    kind(QueryValueKind.ARRAY)
                    items { types(QueryValueType.DECIMAL) }
                }
            },
            "a date without the date semantic" to { field("created_at") { types(QueryValueType.STRING) } },
            "a nested field" to {
                field("amount") {
                    kind(QueryValueKind.OBJECT)
                    property("value") { types(QueryValueType.DECIMAL) }
                }
            },
        )
        invalid.forEach { (case, block) ->
            assertThrows<QuerySchemaException>(case) { schema(dataset("declared", "NONE", block)) }
        }
        schema(dataset("declared", "NONE") { field("amount") { types(QueryValueType.DECIMAL) } })
            .field(QueryField("amount")).assert().isNotNull()
        assertThrows<QuerySchemaException> {
            schema(
                QueryDataset.of(AggregateType("tck", "declared")) {
                    tenant("note")
                    field("note") { types(QueryValueType.STRING) }
                    storage(storage("declared", "NONE"))
                },
            )
        }.message.assert().contains("Nullable")
        assertThrows<QuerySchemaException> {
            schema(
                dataset("declared", "NONE") {
                    owner("tags")
                    field("tags") {
                        kind(QueryValueKind.ARRAY)
                        items { types(QueryValueType.STRING) }
                    }
                },
            )
        }.message.assert().contains("array column")
    }

    @Test
    fun `the backend's settings should fail a query that would exceed them`(): Unit = runBlocking {
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.limited")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.limited ENGINE = MergeTree ORDER BY id " +
                "AS SELECT toString(number) AS id, 't1' AS tenant_id FROM numbers(100000)",
        )
        val dataset = dataset("limited", "NONE") { }
        val limited = ClickHouseDatasetBindings(
            ClickHouseContainers.client,
            ClickHouseDatasetOptions(database = database, settings = mapOf("max_rows_to_read" to "10")),
        )
        val query = ListQuery(EqualFilter(QueryField("id"), "99999"))
        val schema = schema(dataset)
        DatasetTarget(dataset, factory).backend.list(QueryAdmission.Trusted.list(query, schema)).toList()
            .assert().hasSize(1)
        val error = assertThrows<QueryExecutionException> {
            DatasetTarget(dataset, limited).backend.list(QueryAdmission.Trusted.list(query, schema)).toList()
        }
        generateSequence<Throwable>(error) { it.cause }.any { it.message.orEmpty().contains("TOO_MANY_ROWS") }
            .assert().describedAs(error.toString()).isTrue()
    }

    @Test
    fun `a query should run under its timeout and fail as the core's timeout`(): Unit = runBlocking {
        endless()
        val target = DatasetTarget(endlessDataset(), factory)
        val query = QueryAdmission.Trusted.count(CountQuery(EqualFilter(QueryField("bucket"), 99)), target.schema())
            .withTimeout(Duration.ofSeconds(1))
        val error = assertThrows<StorageTimeoutException> { target.backend.count(query) }
        error.timeout.assert().isEqualTo(Duration.ofSeconds(1))
    }

    @Test
    fun `a stream that runs out of its time while sending rows should fail as the core's timeout`(): Unit = runBlocking {
        endless()
        val target = DatasetTarget(endlessDataset(), factory)
        val query = QueryAdmission.Trusted.list(ListQuery(EqualFilter(QueryField("bucket"), 1)), target.schema())
            .withTimeout(Duration.ofSeconds(1))
        assertThrows<StorageTimeoutException> { target.backend.stream(query).collect { } }
    }

    @Test
    fun `cancelling a query should stop it on the server`(): Unit = runBlocking {
        endless()
        val target = DatasetTarget(endlessDataset(), factory)
        val query = QueryAdmission.Trusted.list(ListQuery(EqualFilter(QueryField("bucket"), 99)), target.schema())
        val job = launch(Dispatchers.IO) { target.backend.stream(query).toList() }
        awaitRunning { it > 0 }.assert().describedAs("the query runs on the server").isGreaterThan(0L)
        job.cancel()
        awaitRunning { it == 0L }.assert().describedAs("the query is stopped").isEqualTo(0L)
    }

    @Test
    fun `a cursor should resume after a boolean, a float and an unsigned 64-bit key`(): Unit = runBlocking {
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.positions")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.positions (id String, tenant_id String, flag Bool, ratio Float64, big UInt64) " +
                "ENGINE = MergeTree ORDER BY id",
        )
        ClickHouseContainers.execute(
            "INSERT INTO $database.positions VALUES ('a', 't1', true, 0.5, 18446744073709551615), " +
                "('b', 't1', false, 1.25, 1), ('c', 't1', true, 0.125, 9223372036854775808)",
        )
        val target = DatasetTarget(
            dataset("positions", "NONE") {
                field("flag") {
                    types(QueryValueType.BOOLEAN)
                    nullable(false)
                }
                field("ratio") {
                    types(QueryValueType.DECIMAL)
                    nullable(false)
                }
                field("big") {
                    types(QueryValueType.INTEGER)
                    nullable(false)
                }
            },
            factory,
        )
        val schema = target.schema()
        suspend fun walk(vararg sort: Sort): List<String> {
            val ids = mutableListOf<String>()
            var cursor: String? = null
            do {
                val query = CursorQuery(MatchAllFilter, sort = sort.toList(), size = 1, cursor = cursor)
                val page = target.backend.cursor(QueryAdmission.Trusted.cursor(query, schema))
                ids += page.list.map { it.get("id").stringValue() }
                cursor = page.nextCursor
            } while (cursor != null && ids.size < 10)
            return ids
        }
        walk(Sort(QueryField("flag"), Sort.Direction.ASC), Sort(QueryField("id"), Sort.Direction.DESC))
            .assert().containsExactly("b", "c", "a")
        walk(Sort(QueryField("ratio"), Sort.Direction.ASC)).assert().containsExactly("c", "a", "b")
        walk(Sort(QueryField("big"), Sort.Direction.DESC)).assert().containsExactly("a", "c", "b")
    }

    /**
     * What a dataset's TypeScript client reads a `decimal` field by (#9023): a value is kept as its text only where a
     * double does not hold it. ClickHouse writes a float as its shortest text, so every float the dataset route writes
     * is one a double holds, and stays a number though the descriptor declares floats and decimals alike.
     */
    @Test
    fun `every float the dataset route writes should be the shortest text of its double`(): Unit = runBlocking {
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.floats")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.floats (id String, tenant_id String, f64 Float64, f32 Float32) " +
                "ENGINE = MergeTree ORDER BY id",
        )
        val values = listOf(
            "toFloat64(0.1)" to "toFloat32(0.1)",
            "toFloat64(1) / 3" to "toFloat32(1) / toFloat32(3)",
            "toFloat64(1e-7)" to "toFloat32(16777217)",
            "toFloat64(1e21)" to "toFloat32(1e-7)",
            "toFloat64(1e16)" to "toFloat32(3.4028235e38)",
            // The largest double and the smallest subnormal, and the float's.
            "toFloat64(1.7976931348623157e308)" to "reinterpretAsFloat32(toUInt32(1))",
            "reinterpretAsFloat64(toUInt64(1))" to "toFloat32(123456.789)",
            "toFloat64(0.1) + toFloat64(0.2)" to "toFloat32(0.1) * toFloat32(3)",
            "toFloat64(-2.5e-5)" to "toFloat32(-7.25)",
        )
        values.forEachIndexed { index, (f64, f32) ->
            ClickHouseContainers.execute("INSERT INTO $database.floats SELECT 'r$index', 't1', $f64, $f32")
        }
        val target = DatasetTarget(
            dataset("floats", "NONE") {
                field("f64") { types(QueryValueType.DECIMAL) }
                field("f32") { types(QueryValueType.DECIMAL) }
            },
            factory,
        )
        val rows = target.backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), target.schema())).toList()
        val tokens = rows.flatMap { row ->
            val text = QueryJson.mapper.writeValueAsString(row)
            listOf("f64", "f32").map { field -> checkNotNull(numberToken(field).find(text)).groupValues[1] }
        }
        tokens.size.assert().isEqualTo(values.size * 2)
        tokens.forEach { token ->
            BigDecimal(token).compareTo(shortest(token.toDouble())).assert().describedAs(token).isZero()
        }
    }

    /** The shortest decimal that reads back as [value]: the exact value rounded to the fewest digits that hold it. */
    private fun shortest(value: Double): BigDecimal {
        val exact = BigDecimal(value)
        return (1..17).asSequence()
            .map { digits -> exact.round(MathContext(digits, RoundingMode.HALF_EVEN)) }
            .first { it.toDouble() == value }
    }

    @Test
    fun `a dataset its table refused compiles at a later read, once the table is read again`(): Unit = runBlocking {
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.growing")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.growing (id String, tenant_id String) ENGINE = MergeTree ORDER BY id"
        )
        val declared = dataset("growing", "NONE") { field("extra") { types(QueryValueType.STRING) } }
        // Every read reads the table again: no metadata is kept between them.
        val rereading = ClickHouseDatasetBindings(
            ClickHouseContainers.client,
            ClickHouseDatasetOptions(database = database, metadataTtl = Duration.ZERO),
        )
        val target = DatasetTarget(declared, rereading)
        assertThrows<QuerySchemaException> { target.schema() }
        ClickHouseContainers.execute("ALTER TABLE $database.growing ADD COLUMN extra Nullable(String)")
        target.schema().field(QueryField("extra")).assert().isNotNull()
    }

    private fun endless() {
        ClickHouseContainers.execute(
            "CREATE OR REPLACE VIEW $database.endless AS SELECT toString(number) AS id, 't1' AS tenant_id, " +
                "toInt64(number % 7) AS bucket FROM numbers(1000000000000)",
        )
    }

    private fun endlessDataset() = dataset("endless", "NONE") { field("bucket") { types(QueryValueType.INTEGER) } }

    private suspend fun awaitRunning(done: (Long) -> Boolean): Long {
        val deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos()
        var count = running()
        while (!done(count) && System.nanoTime() < deadline) {
            delay(200)
            count = running()
        }
        return count
    }

    private suspend fun running(): Long = ClickHouseExecutor(ClickHouseContainers.client).all(
        ClickHouseStatement(
            "SELECT count() AS running FROM system.processes WHERE query LIKE '%endless%' " +
                "AND query NOT LIKE '%system.processes%'",
        ),
    ).single().get("running").longValue()

    private companion object {
        /** A JSON number written as a row's [field], as the route writes it. */
        fun numberToken(field: String) = Regex("\"$field\":(-?[0-9.eE+-]+)")
    }

    private fun versions(deduplicate: String) = dataset("versions", deduplicate) {
        field("version") { types(QueryValueType.INTEGER) }
    }

    private suspend fun count(dataset: QueryDataset, filter: FilterExpression = MatchAllFilter): Long {
        val target = DatasetTarget(dataset, factory)
        return target.backend.count(QueryAdmission.Trusted.count(CountQuery(filter), target.schema()))
    }

    private suspend fun schema(dataset: QueryDataset) = DatasetTarget(dataset, factory).schema()

    private fun storage(table: String, deduplicate: String) = WowJson.mapper.createObjectNode()
        .put("table", "$database.$table")
        .put("deduplicate", deduplicate)

    private fun dataset(table: String, deduplicate: String, block: QueryDatasetBuilder.() -> Unit): QueryDataset =
        dataset(table, deduplicate, table, block)

    private fun dataset(
        table: String,
        deduplicate: String,
        name: String,
        block: QueryDatasetBuilder.() -> Unit,
    ): QueryDataset = QueryDataset.of(AggregateType("tck", name)) {
        tenant("tenant_id")
        identity("id")
        field("id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        storage(storage(table, deduplicate))
        block()
    }
}
