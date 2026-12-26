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

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.ClickHouseStreamException
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.DATASET
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.TABLE
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

/** The storage binding, the column types, the declaration check and the executor's helpers, without a server. */
class ClickHouseDatasetStorageParsingTest {
    @Test
    fun `a column's family and nullability should come from its type`() {
        mapOf(
            "String" to (ClickHouseTypeFamily.STRING to false),
            "UUID" to (ClickHouseTypeFamily.STRING to false),
            "FixedString(3)" to (ClickHouseTypeFamily.STRING to false),
            "LowCardinality(Nullable(String))" to (ClickHouseTypeFamily.STRING to true),
            "Enum8('A' = 1)" to (ClickHouseTypeFamily.ENUM to false),
            "UInt64" to (ClickHouseTypeFamily.INTEGER to false),
            "Nullable(Float64)" to (ClickHouseTypeFamily.FLOAT to true),
            "Decimal(18, 2)" to (ClickHouseTypeFamily.DECIMAL to false),
            "Bool" to (ClickHouseTypeFamily.BOOLEAN to false),
            "Date32" to (ClickHouseTypeFamily.DATE to false),
            "DateTime64(3, 'UTC')" to (ClickHouseTypeFamily.DATE_TIME to false),
            "Array(String)" to (ClickHouseTypeFamily.STRING_ARRAY to false),
            "Array(LowCardinality(String))" to (ClickHouseTypeFamily.STRING_ARRAY to false),
            "Array(FixedString(2))" to (ClickHouseTypeFamily.STRING_ARRAY to false),
            "Array(Nullable(String))" to (ClickHouseTypeFamily.UNSUPPORTED to false),
            "Array(Int64)" to (ClickHouseTypeFamily.UNSUPPORTED to false),
            "Array(String" to (ClickHouseTypeFamily.UNSUPPORTED to false),
            "Map(String, String)" to (ClickHouseTypeFamily.UNSUPPORTED to false),
        ).forEach { (type, expected) ->
            val column = TypedColumn(ClickHouseColumn("c", type))
            (column.family to column.nullable).assert().describedAs(type).isEqualTo(expected)
        }
        column("DateTime64(3, 'UTC')").parameterType.assert().isEqualTo("Int64")
        column("Enum8('A' = 1)").parameterType.assert().isEqualTo("String")
        column("Array(String)").parameterType.assert().isEqualTo("String")
        column("Nullable(Decimal(18, 2))").parameterType.assert().isEqualTo("Decimal(18, 2)")
        column("Array(String)").array.assert().isTrue()
        column("String").array.assert().isFalse()
        column("String").toString().assert().isEqualTo("TypedColumn(c String)")
    }

    @Test
    fun `a temporal column's scale should be the fraction digits it stores`() {
        column("DateTime64(6, 'UTC')").scale.assert().isEqualTo(6)
        column("Nullable(DateTime64(3))").scale.assert().isEqualTo(3)
        column("DateTime('UTC')").scale.assert().isEqualTo(0)
        column("Date32").scale.assert().isEqualTo(0)
    }

    @Test
    fun `only engines that merge rows should support FINAL`() {
        fun table(engine: String) = ClickHouseTable("db", "t", engine, emptyList())
        table("ReplicatedReplacingMergeTree").supportsFinal.assert().isTrue()
        table("SharedCollapsingMergeTree").supportsFinal.assert().isTrue()
        table("MergeTree").supportsFinal.assert().isFalse()
        table("View").supportsFinal.assert().isFalse()
        table("t").qualifiedName.assert().isEqualTo("`db`.`t`")
        table("View").toString().assert().isEqualTo("ClickHouseTable(db.t, View)")
        ClickHouseSql.identifier("a`b").assert().isEqualTo("`a\\`b`")
        assertThrows<RuntimeException> { table("MergeTree").column("missing") }
    }

    @Test
    fun `the storage binding should name a table and how to deduplicate`() {
        ClickHouseDatasetStorage.of(dataset("""{"table":"bi.orders","deduplicate":"FINAL"}"""), "default")
            .assert().isEqualTo(ClickHouseDatasetStorage("bi", "orders", ClickHouseDatasetStorage.Deduplicate.FINAL))
        ClickHouseDatasetStorage.of(dataset("""{"table":"orders"}"""), "analytics")
            .assert().isEqualTo(ClickHouseDatasetStorage("analytics", "orders"))
        listOf(
            """{}""",
            """{"table":""}""",
            """{"table":"a.b.c"}""",
            """{"table":"a."}""",
            """{"table":"orders","deduplicate":"LATEST"}""",
            """{"table":"orders","deduplicate":1}""",
            """{"table":1}""",
            """{"table":"orders","engine":"x"}""",
        ).forEach { storage ->
            assertThrows<IllegalArgumentException>(storage) { ClickHouseDatasetStorage.of(dataset(storage), "default") }
        }
        // The factory refuses such a binding when it binds the dataset.
        assertThrows<IllegalArgumentException> { factory().binding(dataset("""{}""")) }
    }

    @Test
    fun `the options should leave the execution time to each query's budget`() {
        val defaults = ClickHouseDatasetOptions()
        defaults.database.assert().isEqualTo("default")
        defaults.maxOffsetWindow.assert().isEqualTo(ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW)
        ClickHouseDatasetOptions(maxOffsetWindow = null).maxOffsetWindow.assert().isNull()
        ClickHouseDatasetOptions(maxOffsetWindow = 100).toString().assert().contains("maxOffsetWindow=100")
        assertThrows<IllegalArgumentException> { ClickHouseDatasetOptions(database = " ") }
        assertThrows<IllegalArgumentException> { ClickHouseDatasetOptions(metadataTtl = Duration.ofSeconds(-1)) }
        assertThrows<IllegalArgumentException> { ClickHouseDatasetOptions(maxOffsetWindow = 0) }
        assertThrows<IllegalArgumentException> { ClickHouseDatasetOptions(maxOffsetWindow = -5) }
        assertThrows<IllegalArgumentException> {
            ClickHouseDatasetOptions(
                settings = mapOf("max_execution_time" to "5")
            )
        }
        ClickHouseDatasetOptions(settings = mapOf("max_memory_usage" to "1")).settings.assert().hasSize(1)
    }

    @Test
    fun `a timeout should become max_execution_time in whole seconds, and the server's timeout the core's`() {
        ClickHouseExecutor.timeoutSettings(null).assert().isEmpty()
        ClickHouseExecutor.timeoutSettings(Duration.ofMillis(10)).assert()
            .containsEntry("max_execution_time", "1").containsEntry("timeout_overflow_mode", "throw")
        ClickHouseExecutor.timeoutSettings(Duration.ofMillis(2500)).assert().containsEntry("max_execution_time", "3")
        ClickHouseExecutor.timeoutSettings(Duration.ofSeconds(30)).assert().containsEntry("max_execution_time", "30")

        val timeout = Duration.ofSeconds(1)
        val server = ServerException(ClickHouseExecutor.TIMEOUT_EXCEEDED, "Timeout exceeded", 500, "q")
        ClickHouseExecutor.translate(
            RuntimeException(server),
            timeout
        ).assert().isInstanceOf(StorageTimeoutException::class.java)
        ClickHouseExecutor.translate(server, null).assert().isSameAs(server)
        val other = ServerException(60, "Unknown table", 404, "q")
        ClickHouseExecutor.translate(other, timeout).assert().isSameAs(other)
        val streamed = ClickHouseStreamException("Code: 159. DB::Exception: Timeout exceeded. (TIMEOUT_EXCEEDED)")
        streamed.code.assert().isEqualTo(159)
        ClickHouseExecutor.translate(streamed, timeout).assert().isInstanceOf(StorageTimeoutException::class.java)
        ClickHouseStreamException("garbage").code.assert().isNull()
    }

    @Test
    fun `sql constants and time zones should be rendered from validated values`() {
        1.5.sqlLiteral().assert().isEqualTo("toFloat64(1.5)")
        1.0.sqlLiteral().assert().isEqualTo("toFloat64(1.0)")
        assertThrows<IllegalStateException> { Double.NaN.sqlLiteral() }
        assertThrows<IllegalStateException> { Double.POSITIVE_INFINITY.sqlLiteral() }
        assertThrows<IllegalStateException> { Double.NEGATIVE_INFINITY.sqlLiteral() }
        // A subnormal double is refused, the least normal one and 0 written (#7009).
        listOf(
            Double.MIN_VALUE,
            -Double.MIN_VALUE,
            java.lang.Double.MIN_NORMAL / 2,
            Math.nextDown(java.lang.Double.MIN_NORMAL),
            -Math.nextDown(java.lang.Double.MIN_NORMAL),
        ).forEach { subnormal ->
            val refused = assertThrows<QuerySchemaValidationException> { subnormal.sqlLiteral() }
            refused.violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
            refused.violation!!.code.assert().isEqualTo(QueryErrorCodes.STORAGE_UNSUPPORTED)
            refused.violation!!.message.assert()
                .contains("a subnormal double constant")
                .doesNotContain(subnormal.toString())
        }
        // Small and large normal doubles stay in compact exponent form well within ClickHouse's 319-char limit (#10817).
        java.lang.Double.MIN_NORMAL.sqlLiteral().assert().isEqualTo("toFloat64(2.2250738585072014E-308)")
        (-java.lang.Double.MIN_NORMAL).sqlLiteral().assert().isEqualTo("toFloat64(-2.2250738585072014E-308)")
        1.234567890123456e-306.sqlLiteral().assert().isEqualTo("toFloat64(1.234567890123456E-306)")
        (-1.234567890123456e-306).sqlLiteral().assert().isEqualTo("toFloat64(-1.234567890123456E-306)")
        Double.MAX_VALUE.sqlLiteral().assert().isEqualTo("toFloat64(1.7976931348623157E308)")
        (-Double.MAX_VALUE).sqlLiteral().assert().isEqualTo("toFloat64(-1.7976931348623157E308)")
        1.0e308.sqlLiteral().assert().isEqualTo("toFloat64(1.0E308)")
        0.0.sqlLiteral().assert().isEqualTo("toFloat64(0.0)")
        (-0.0).sqlLiteral().assert().isEqualTo("toFloat64(0.0)")
        "Asia/Shanghai".clickHouseTimeZone().assert().isEqualTo(ClickHouseTimeZone.Named("'Asia/Shanghai'"))
        "Z".clickHouseTimeZone().assert().isEqualTo(ClickHouseTimeZone.Named("'UTC'"))
        "UTC".clickHouseTimeZone().assert().isEqualTo(ClickHouseTimeZone.Named("'UTC'"))
        "+08:00".clickHouseTimeZone().assert().isEqualTo(ClickHouseTimeZone.Named("'Etc/GMT-8'"))
        "-05:00".clickHouseTimeZone().assert().isEqualTo(ClickHouseTimeZone.Named("'Etc/GMT+5'"))
        "+05:30".clickHouseTimeZone().assert().isEqualTo(ClickHouseTimeZone.FixedOffset(19_800))
        "-03:30".clickHouseTimeZone().assert().isEqualTo(ClickHouseTimeZone.FixedOffset(-12_600))
        "+18:00".clickHouseTimeZone().assert().isEqualTo(ClickHouseTimeZone.FixedOffset(64_800))
        val parameters = SqlParameters()
        parameters.bind("x", "String").assert().isEqualTo("{p0:String}")
        parameters.bind(1, "Int64").assert().isEqualTo("{p1:Int64}")
        val statement = parameters.statement("SELECT 1")
        statement.parameters.assert().containsEntry("p0", "x").containsEntry("p1", 1)
        statement.toString().assert().isEqualTo("SELECT 1")
    }

    // One table of every way a declaration can contradict the table reads best as a single list.
    @Suppress("LongMethod")
    @Test
    fun `the table should confirm every declared field`() {
        val invalid = mapOf<String, QueryDatasetBuilder.() -> Unit>(
            "has no column for" to { field("missing") { types(QueryValueType.STRING) } },
            "declares a nested field" to {
                field("note") {
                    kind(QueryValueKind.OBJECT)
                    property("name") { types(QueryValueType.STRING) }
                }
            },
            "unsupported type" to { field("attrs") { types(QueryValueType.STRING) } },
            "is scalar" to {
                field("note") {
                    kind(QueryValueKind.ARRAY)
                    items { types(QueryValueType.STRING) }
                }
            },
            "as an array of strings" to { field("tags") { types(QueryValueType.STRING) } },
            "keys on the array column" to {
                owner("tags")
                field("tags") {
                    kind(QueryValueKind.ARRAY)
                    items { types(QueryValueType.STRING) }
                }
            },
            "holds" to { field("amount") { types(QueryValueType.STRING) } },
            "TEMPORAL_DATE" to { field("day") { types(QueryValueType.STRING) } },
            "non-null, but its column is Nullable" to {
                field("note") {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            },
        )
        invalid.forEach { (message, block) ->
            val dataset = QueryDataset.of(DATASET.name) {
                tenant("tenant_id")
                field("tenant_id") {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
                block()
            }
            assertThrows<QuerySchemaValidationException>(message) { ClickHouseQueryFixtures.schema(dataset) }
                .message.assert().contains(message)
        }
        val nullableTenant = QueryDataset.of(DATASET.name) {
            tenant("note")
            field("note") { types(QueryValueType.STRING) }
        }
        assertThrows<QuerySchemaValidationException> { ClickHouseQueryFixtures.schema(nullableTenant) }
            .message.assert().contains("keys on the Nullable column")
        val final = ClickHouseDatasetStorage("bi", "orders", ClickHouseDatasetStorage.Deduplicate.FINAL)
        assertThrows<QuerySchemaValidationException> { ClickHouseQueryFixtures.schema(DATASET, final) }
            .message.assert().contains("FINAL")
        val failing = ClickHouseQueryFixtures.adapter { throw IllegalStateException("down") }
        assertThrows<QuerySchemaUnavailableException> { ClickHouseQueryFixtures.schema(failing) }
        val unavailable = ClickHouseQueryFixtures.adapter { throw QuerySchemaUnavailableException("gone") }
        assertThrows<QuerySchemaUnavailableException> { ClickHouseQueryFixtures.schema(unavailable) }.message
            .assert().isEqualTo("gone")
    }

    @Test
    fun `the schema should grant each column what its type proves`() {
        val schema = ClickHouseQueryFixtures.SCHEMA
        schema.model.assert().isEqualTo(QueryModel.DATASET)
        fun capabilities(name: String) = checkNotNull(schema.field(QueryField(name))).capabilities
        capabilities("city").assert().contains(
            me.ahoo.wow.query.schema.QueryCapability.LITERAL_MATCH,
            me.ahoo.wow.query.schema.QueryCapability.CURSOR_SORT,
            me.ahoo.wow.query.schema.QueryCapability.AGGREGATE_TERMS,
        )
        capabilities("note").assert().contains(me.ahoo.wow.query.schema.QueryCapability.PRESENCE)
            .doesNotContain(me.ahoo.wow.query.schema.QueryCapability.CURSOR_SORT)
        capabilities("amount").assert().contains(me.ahoo.wow.query.schema.QueryCapability.AGGREGATE_NUMERIC)
            .doesNotContain(me.ahoo.wow.query.schema.QueryCapability.AGGREGATE_TERMS)
        capabilities("paid").assert().contains(me.ahoo.wow.query.schema.QueryCapability.AGGREGATE_TERMS)
        capabilities("created_at").assert().contains(me.ahoo.wow.query.schema.QueryCapability.AGGREGATE_TEMPORAL)
        capabilities("epoch_ms").assert().contains(me.ahoo.wow.query.schema.QueryCapability.AGGREGATE_TEMPORAL)
        schema.field(QueryField("attrs")).assert().isNull()
        // A column that is not Nullable stores a default for a missing value, so it offers no presence check (#7635).
        fun operators(name: String) = checkNotNull(schema.field(QueryField(name))).effective.operators
        operators("city").assert().contains(FilterOperator.NE, FilterOperator.IS_EMPTY_STRING)
            .doesNotContain(FilterOperator.IS_NOT_EMPTY_STRING, FilterOperator.IS_NOT_NULL)
        operators("note").assert().contains(FilterOperator.IS_NOT_EMPTY_STRING, FilterOperator.IS_NOT_NULL)
    }

    @Test
    fun `a statement should be refused past the text, a parameter or the parameters ClickHouse reads (#7934)`() {
        fun refusal(block: SqlParameters.() -> Unit): String {
            val refused = assertThrows<QuerySchemaValidationException> { SqlParameters().apply(block).statement("") }
            refused.violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
            return refused.violation!!.message
        }
        assertThrows<QuerySchemaValidationException> { SqlParameters().statement("x".repeat(MAX_QUERY_BYTES + 1)) }
        SqlParameters().statement("x".repeat(MAX_QUERY_BYTES)).sql.length.assert().isEqualTo(MAX_QUERY_BYTES)
        // A value bound by any caller, a group's missing key too: a space is percent-encoded, three bytes.
        refusal { bind(" ".repeat(ClickHouseFilterCompiler.MAX_PARAMETER_BYTES / 3 + 1), "String") }
            .assert().contains("a ClickHouse query parameter holds")
        // Nine values each within a parameter's bound, past 1 MiB in all.
        refusal { repeat(9) { bind("w".repeat(120_000), "String") } }.assert().contains("in the request's URI")
        val within = SqlParameters().apply { repeat(7) { bind("w".repeat(120_000), "String") } }.statement("")
        within.parameters.size.assert().isEqualTo(7)
        // The client escapes a backslash, a tab and a newline before it percent-encodes them.
        ClickHouseFilterCompiler.encodedLength("\\\t\na").assert().isEqualTo(6 + 4 + 4 + 1)
        refusal { bind("\\".repeat(40_000), "String") }.assert().contains("a ClickHouse query parameter holds")
    }

    @Test
    fun `the metadata should be read again only once its time to live has passed`() = runBlocking {
        var now = 0L
        var reads = 0
        val relations = ClickHouseDatasetRelations(DATASET.name, Duration.ofNanos(10), { now }) {
            reads++
            ClickHouseDatasetRelation(TABLE)
        }
        relations.get().table.assert().isSameAs(TABLE)
        relations.get()
        reads.assert().isEqualTo(1)
        now = 10
        relations.get()
        reads.assert().isEqualTo(2)
        val backend = factory().binding(DATASET)!!.backend
        backend.ref.assert().isEqualTo(QueryModelRef.Dataset(DATASET.name))
        backend.toString().assert().isEqualTo("ClickHouseDatasetQueryBackend(bi.orders on bi.orders)")
        Unit
    }

    private fun column(type: String) = TypedColumn(ClickHouseColumn("c", type))

    private fun factory() = ClickHouseDatasetBindings(
        Client.Builder().addEndpoint("http://localhost:1").setUsername("default").setPassword("").build(),
    )

    private fun dataset(storage: String) = QueryDataset.of(DatasetName.of("tck", "orders")) {
        tenant("tenant_id")
        field("tenant_id") { types(QueryValueType.STRING) }
        storage(WowJson.mapper.readTree(storage) as tools.jackson.databind.node.ObjectNode)
    }
}
