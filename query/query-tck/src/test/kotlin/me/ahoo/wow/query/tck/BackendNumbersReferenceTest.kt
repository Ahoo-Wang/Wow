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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.DatasetColumnSpec
import me.ahoo.wow.query.dataset.DatasetSchemaBinding
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.descriptor.NumericRoundingDescriptor
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.EXACT_PLAIN_AGGREGATE
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.OUT_OF_RANGE_REFUSED
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.SUBNORMAL_REFUSED
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

/**
 * Guards the query language reference's numeric precision and `analysis.rounding` tables
 * (`reference/query-language.md`, Search and expressions, English and Chinese) against each backend's contract
 * subclasses, compiled schemas, and rounding declarations (#6969, #10333, #10354).
 */
class BackendNumbersReferenceTest {
    private val root = File(requireNotNull(System.getProperty(ROOT)) { "System property $ROOT is not set." })

    @Test
    fun `every backend should be one the table names, by its contract subclasses`() {
        val subclasses = listOf("src/test", "src/integrationTest").flatMap { set ->
            MODULES.map { File(root, "$it/$set") }
        }.filter(File::isDirectory).flatMap { it.walk().filter { file -> file.extension == "kt" } }
            .filter { SPEC.containsMatchIn(it.readText()) }
            .map { it.relativeTo(root).invariantSeparatorsPath }
        subclasses.assert().containsExactlyInAnyOrderElementsOf(BACKENDS.values.flatten())
    }

    @Test
    fun `the precision table agrees with analysis rounding and EXACT_PLAIN_AGGREGATE in English and Chinese`() {
        val listed = BACKENDS.mapValues { (backend, files) ->
            val lists = files.map { divergencesOf(File(root, it).readText()) }
            lists.distinct().assert().describedAs("the cases $backend's subclasses list").hasSize(1)
            lists.first()
        }
        val expectedInDoubles = listed.filterValues { EXACT_PLAIN_AGGREGATE in it }.keys
        PAGES.forEach { (page, names) ->
            val file = File(root, page)
            val rounding = ReferenceRoundingTable.parse(file)
            val decimalsSumDoubles = rounding.filterValues { kinds ->
                kinds[RoundingFieldKind.DECIMAL]?.get(AggregationFunction.SUM) == NumericArithmetic.DOUBLE
            }.keys.mapTo(linkedSetOf()) { BACKEND_DISPLAY.getValue(it) }
            decimalsSumDoubles.assert()
                .describedAs("$page: backends whose decimal sum is double must match EXACT_PLAIN_AGGREGATE")
                .isEqualTo(expectedInDoubles)
            expectedInDoubles.forEach { display ->
                val key = BACKEND_DISPLAY.entries.single { it.value == display }.key
                val decimalRounding = rounding.getValue(key)[RoundingFieldKind.DECIMAL].orEmpty()
                decimalRounding[AggregationFunction.SUM].assert()
                    .describedAs("$page: $display lists EXACT_PLAIN_AGGREGATE and must declare SUM DOUBLE")
                    .isEqualTo(NumericArithmetic.DOUBLE)
                decimalRounding[AggregationFunction.AVG].assert()
                    .describedAs("$page: $display lists EXACT_PLAIN_AGGREGATE and must declare AVG DOUBLE")
                    .isEqualTo(NumericArithmetic.DOUBLE)
            }

            val anyDoubleBackends = rounding.filterValues { kinds ->
                kinds.values.any { functions -> NumericArithmetic.DOUBLE in functions.values }
            }.keys.mapTo(linkedSetOf()) { BACKEND_DISPLAY.getValue(it) }

            val rows = file.readLines().filter { it.startsWith("| ") }
                .map { line -> line.trim('|').split(" | ").map(String::trim) }
            val row = rows.singleOrNull { it.first().startsWith(PLAIN_ROW.of(page)) }
            row.assert().describedAs("$page: the plain-field precision row").isNotNull()
            val (exact, doubles) = row!!.drop(1).map { cell -> backendsOf(cell, names) }
            doubles.assert().describedAs("$page: in doubles").isEqualTo(anyDoubleBackends)
            exact.assert().describedAs("$page: in the stored decimals").isEqualTo(BACKENDS.keys)
        }
    }

    @Test
    fun `EN and ZH analysis rounding tables agree and match compiled schemas and backend adapters`() {
        val en = ReferenceRoundingTable.parse(File(root, ReferenceRoundingTable.EN_PAGE))
        val zh = ReferenceRoundingTable.parse(File(root, ReferenceRoundingTable.ZH_PAGE))
        zh.assert().describedAs("Chinese analysis.rounding table must match English").isEqualTo(en)
        en.keys.assert().isEqualTo(ReferenceRoundingTable.WOW_BACKENDS)

        assertInMemoryCompiledSchema(en.getValue("memory"))
        assertPostgresDatasetBinding(en.getValue("postgres"))

        val mongoSource = File(root, MONGO_ADAPTER).readText()
        val mongoExpected = parseAdapterMap(mongoSource, MONGO_ADAPTER, "DECIMAL128_ROUNDING")
        mongoSource.assert().describedAs("$MONGO_ADAPTER must include bigInteger in usesDecimal128Arithmetic")
            .contains("scalar.bigInteger")
        en.getValue("mongo").assert().isEqualTo(
            mapOf(
                RoundingFieldKind.DECIMAL to mongoExpected,
                RoundingFieldKind.UNBOUNDED_INTEGER to mongoExpected,
            ),
        )

        val esSource = File(root, ES_ADAPTER).readText()
        val esExpected = parseAdapterMap(esSource, ES_ADAPTER, "DOUBLE_PLAIN_ROUNDING")
        val esInt32Expected = parseAdapterMap(esSource, ES_ADAPTER, "INT32_DOUBLE_ROUNDING")
        en.getValue("elasticsearch").assert().isEqualTo(
            mapOf(
                RoundingFieldKind.DECIMAL to esExpected,
                RoundingFieldKind.WIDE_INTEGER to esExpected,
                RoundingFieldKind.UNBOUNDED_INTEGER to esExpected,
                RoundingFieldKind.INT32 to esInt32Expected,
            ),
        )

        val chSource = File(root, CH_ADAPTER).readText()
        val chFloat = parseAdapterMap(chSource, CH_ADAPTER, "FLOAT_ROUNDING")
        val chAvg = parseAdapterMap(chSource, CH_ADAPTER, "AVG_DOUBLE_ROUNDING")
        en.getValue("clickhouse").assert().isEqualTo(
            mapOf(
                RoundingFieldKind.FLOAT to chFloat,
                RoundingFieldKind.DECIMAL to chAvg,
                RoundingFieldKind.WIDE_INTEGER to chAvg,
                RoundingFieldKind.UNBOUNDED_INTEGER to chAvg,
                RoundingFieldKind.INT32 to chAvg,
            ),
        )
    }

    @Test
    fun `every backend declares approximate metrics consistently across adapters and compiled descriptors`() {
        val type = AggregateType("tck", "order")
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        val memorySchema = runBlocking {
            DefaultQueryModelSchemaProvider(
                context,
                listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, QueryBackendSpec.DECLARATION)))),
                InMemoryQueryStorage().binding(type).storage,
            ).schema()
        }
        memorySchema.approximateMetrics.assert().isEmpty()
        val memoryDescriptor = RoundingContract.describe(memorySchema)
        memoryDescriptor.analysis.approximate.assert().isEmpty()
        val memoryRounding = memoryDescriptor.analysis.rounding.orEmpty()
        memoryRounding.any { entry ->
            entry.arithmetic == "double" &&
                entry.functions == listOf("stddev", "variance", "percentile") &&
                "state.amount" in entry.fields &&
                "state.quantity" in entry.fields
        }.assert()
            .describedAs("exact backend descriptor must declare double rounding for stddev, variance, and percentile")
            .isTrue()
        memoryRounding.any { entry ->
            entry.fields.isNotEmpty() &&
                entry.functions.any { it in setOf("sum", "avg", "min", "max") }
        }.assert()
            .describedAs("exact backend descriptor must omit sum/avg/min/max from analysis.rounding")
            .isFalse()
        memoryRounding.assert().contains(
            NumericRoundingDescriptor("double", listOf("expression", "derived"), emptyList()),
        )
        PAGES.keys.forEach { page ->
            val roundingNote = File(root, page).readLines()
                .filter { "`analysis.rounding`" in it && "`fields: []`" in it }
            roundingNote.assert()
                .describedAs("$page must have one note documenting universal double rounding in analysis.rounding")
                .hasSize(1)
            val line = roundingNote.single()
            listOf("`stddev`", "`variance`", "`percentile`", "`expression`", "`derived`").forEach { token ->
                line.assert()
                    .describedAs("$page rounding note must document $token in analysis.rounding")
                    .contains(token)
            }
        }

        val pgSource = File(root, PG_ADAPTER).readText()
        pgSource.assert()
            .describedAs(
                "$PG_ADAPTER uses exact-rank percentile_disc (over float8, like the in-memory reference) " +
                    "and exact count(DISTINCT)",
            )
            .doesNotContain("approximateMetrics")

        parseApproximateMetrics(File(root, MONGO_ADAPTER).readText(), MONGO_ADAPTER).assert()
            .containsExactlyInAnyOrder("PERCENTILE")
        parseApproximateMetrics(File(root, ES_ADAPTER_SCHEMA).readText(), ES_ADAPTER_SCHEMA).assert()
            .containsExactlyInAnyOrder("DISTINCT_COUNT", "PERCENTILE")
        parseApproximateMetrics(File(root, CH_ADAPTER).readText(), CH_ADAPTER).assert()
            .containsExactlyInAnyOrder("PERCENTILE")
    }

    @Test
    fun `the backend that refuses a computed value beyond a double should be the one each page names with its code`() {
        val refusing = BACKENDS.filterValues { files ->
            files.any { OUT_OF_RANGE_REFUSED in divergencesOf(File(root, it).readText()) }
        }.keys
        refusing.assert().containsExactly("PostgreSQL")
        PAGES.keys.forEach { page ->
            val lines = File(root, page).readLines()
            lines.filter { "`wow.query.out-of-range`" in it }.assert().describedAs(page)
                .hasSize(1).allMatch { line ->
                    refusing.all { it in line } && "`computed-overflow-omitted`" in line
                }
        }
    }

    @Test
    fun `ReferenceRoundingTable rejects malformed tables and ignores external backends`(@TempDir dir: Path) {
        val cases = listOf(
            "no-header.md" to "no table here",
            "empty-table.md" to "| Backend | Arithmetic | Functions | Fields |\n| --- | --- | --- | --- |\n",
            "bad-cols.md" to "| Backend | Arithmetic | Functions | Fields |\n| --- | --- | --- | --- |\n| memory | — |\n",
            "bad-backend.md" to
                "| Backend | Arithmetic | Functions | Fields |\n| --- | --- | --- | --- |\n| Oracle | — | — | None |\n",
            "bad-fields.md" to
                "| Backend | Arithmetic | Functions | Fields |\n| --- | --- | --- | --- |\n| memory | — | — | Weird |\n",
            "bad-none.md" to
                "| Backend | Arithmetic | Functions | Fields |\n| --- | --- | --- | --- |\n" +
                "| memory | — | `sum` | None |\n",
            "bad-arith.md" to
                "| Backend | Arithmetic | Functions | Fields |\n| --- | --- | --- | --- |\n" +
                "| MongoDB | `float16` | `sum` | Decimals and unbounded integers |\n",
            "bad-fn.md" to
                "| Backend | Arithmetic | Functions | Fields |\n| --- | --- | --- | --- |\n" +
                "| MongoDB | `decimal128` | `stddev` | Decimals and unbounded integers |\n",
            "empty-fn.md" to
                "| Backend | Arithmetic | Functions | Fields |\n| --- | --- | --- | --- |\n" +
                "| MongoDB | `decimal128` | , | Decimals and unbounded integers |\n",
        )
        cases.forEach { (name, content) ->
            val file = dir.resolve(name).toFile().apply { writeText(content) }
            assertThrows<RuntimeException> { ReferenceRoundingTable.parse(file) }
        }
        ReferenceRoundingTable.assertMatchesReference("custom-backend", RoundingFieldKind.DECIMAL, emptyMap())
    }

    @Test
    fun `the backend that refuses a subnormal constant should be the one each page names with its code`() {
        val refusing = BACKENDS.filterValues { files ->
            files.any { SUBNORMAL_REFUSED in divergencesOf(File(root, it).readText()) }
        }.keys
        refusing.assert().containsExactly("ClickHouse")
        PAGES.keys.forEach { page ->
            File(root, page).readLines().filter { "`storage-unsupported`" in it && "2.2250738585072014E-308" in it }
                .assert().describedAs(page).hasSize(1).allMatch { line -> refusing.all { it in line } }
        }
    }

    private fun assertInMemoryCompiledSchema(
        table: Map<RoundingFieldKind, Map<AggregationFunction, NumericArithmetic>>,
    ) {
        val type = AggregateType("tck", "order")
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        val schema = runBlocking {
            DefaultQueryModelSchemaProvider(
                context,
                listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, QueryBackendSpec.DECLARATION)))),
                InMemoryQueryStorage().binding(type).storage,
            ).schema()
        }
        schema.field(QueryField("state.amount"))?.rounding.orEmpty().assert()
            .isEqualTo(table[RoundingFieldKind.DECIMAL].orEmpty())
        schema.field(QueryField("state.quantity"))?.rounding.orEmpty().assert()
            .isEqualTo(table[RoundingFieldKind.WIDE_INTEGER].orEmpty())
        schema.field(QueryField(SnapshotFields.VERSION))?.rounding.orEmpty().assert()
            .isEqualTo(table[RoundingFieldKind.INT32].orEmpty())
    }

    private fun assertPostgresDatasetBinding(
        table: Map<RoundingFieldKind, Map<AggregationFunction, NumericArithmetic>>,
    ) {
        val dataset = QueryDataset.of(DatasetName.of("tck", "pg_numbers")) {
            tenant("tenant_id")
            identity("id")
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.DECIMAL) }
            field("quantity") { types(QueryValueType.INTEGER) }
            field("score") { types(QueryValueType.DECIMAL) }
        }
        val logical = LogicalQuerySchema(
            QueryValueSchema(
                QueryValueKind.OBJECT,
                properties = linkedMapOf(
                    "id" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)),
                    "tenant_id" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)),
                    "amount" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.DECIMAL)),
                    "quantity" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.INTEGER)),
                    "score" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.DECIMAL)),
                ),
            ),
        )
        val caps = setOf(QueryCapability.EXACT_MATCH, QueryCapability.AGGREGATE_NUMERIC)
        val columns = mapOf(
            "id" to column("id", "text", "TEXT", QueryValueType.STRING, setOf(QueryCapability.EXACT_MATCH)),
            "tenant_id" to column("tenant_id", "text", "TEXT", QueryValueType.STRING, setOf(QueryCapability.EXACT_MATCH)),
            "amount" to column("amount", "numeric", "DECIMAL", QueryValueType.DECIMAL, caps),
            "quantity" to column("quantity", "bigint", "INTEGER", QueryValueType.INTEGER, caps),
            "score" to column("score", "double precision", "FLOAT", QueryValueType.DECIMAL, caps),
        )
        val bound = DatasetSchemaBinding.bind(dataset, logical, "pg_numbers", columns::get)
        fun roundingOf(name: String) = bound.entries.single {
            (it.key.segments.single() as QueryPathSegment.Property).name == name
        }.value.rounding
        roundingOf("amount").assert().isEqualTo(table[RoundingFieldKind.DECIMAL].orEmpty())
        roundingOf("quantity").assert().isEqualTo(table[RoundingFieldKind.WIDE_INTEGER].orEmpty())
        roundingOf("score").assert().isEqualTo(table[RoundingFieldKind.FLOAT].orEmpty())
    }

    private fun column(
        name: String,
        typeName: String,
        storageType: String,
        scalar: QueryValueType,
        capabilities: Set<QueryCapability>,
    ) = DatasetColumnSpec(
        name = name,
        typeName = typeName,
        storageType = storageType,
        scalarValueType = scalar,
        array = false,
        supported = true,
        temporal = false,
        declaredNullable = false,
        capabilities = capabilities,
    )

    private fun parseApproximateMetrics(source: String, relativePath: String): Set<String> {
        val match = Regex("""approximateMetrics\s*=\s*setOf\(([^)]+)\)""").find(source)
        match.assert().describedAs("$relativePath: approximateMetrics").isNotNull()
        return Regex(""""([A-Z_]+)"""").findAll(match!!.groupValues[1]).mapTo(linkedSetOf()) { it.groupValues[1] }
    }

    private fun parseAdapterMap(
        source: String,
        relativePath: String,
        constantName: String,
    ): Map<AggregationFunction, NumericArithmetic> {
        val match = Regex("""$constantName\b[^{=]*=\s*mapOf\(([^)]+)\)""").find(source)
        match.assert().describedAs("$relativePath: $constantName").isNotNull()
        return ENTRY_PATTERN.findAll(match!!.groupValues[1]).associate { entry ->
            AggregationFunction.valueOf(entry.groupValues[1]) to NumericArithmetic.valueOf(entry.groupValues[2])
        }
    }

    /** A row, by the start of its first cell on each page. */
    private class Marker(val en: String, val zh: String) {
        fun of(page: String): String = if ("/zh/" in page) zh else en
    }

    private companion object {
        const val ROOT = "wow-test.repository.root"
        const val PG_ADAPTER = "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/query/PostgresSnapshotStorageAdapter.kt"
        const val MONGO_ADAPTER = "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/query/MongoQuerySchemaAdapter.kt"
        const val ES_ADAPTER_SCHEMA =
            "backends/elasticsearch/src/main/kotlin/me/ahoo/wow/elasticsearch/query/schema/" +
                "ElasticsearchQuerySchemaAdapter.kt"
        const val ES_ADAPTER =
            "backends/elasticsearch/src/main/kotlin/me/ahoo/wow/elasticsearch/query/schema/ElasticsearchValueFacts.kt"
        const val CH_ADAPTER =
            "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/query/ClickHouseQuerySchemaAdapter.kt"

        val ENTRY_PATTERN = Regex("""AggregationFunction\.(\w+)\s+to\s+NumericArithmetic\.(\w+)""")

        /** The modules whose tests hold a query backend's contract subclass. */
        val MODULES = listOf(
            "query/query",
            "backends/postgres",
            "backends/mongo",
            "backends/elasticsearch",
            "backends/clickhouse",
        )

        /** A contract subclass of a query backend: its class extends one of the two specs. */
        val SPEC = Regex("""class \w+\s*:\s*(QueryBackendSpec|DatasetQueryBackendSpec)\(\)""")

        /** Each backend the table names, by its contract subclasses. */
        val BACKENDS: Map<String, List<String>> = mapOf(
            "memory" to listOf(
                "query/query/src/test/kotlin/me/ahoo/wow/query/memory/InMemoryQueryBackendTest.kt",
                "query/query/src/test/kotlin/me/ahoo/wow/query/memory/InMemoryDatasetQueryBackendTest.kt",
            ),
            "PostgreSQL" to listOf(
                "backends/postgres/src/integrationTest/kotlin/me/ahoo/wow/postgres/query/PostgresSnapshotQueryBackendTest.kt",
                "backends/postgres/src/integrationTest/kotlin/me/ahoo/wow/postgres/query/PostgresCLocaleQueryBackendTest.kt",
                "backends/postgres/src/integrationTest/kotlin/me/ahoo/wow/postgres/query/PostgresIcuLocaleQueryBackendTest.kt",
                "backends/postgres/src/integrationTest/kotlin/me/ahoo/wow/postgres/query/PostgresDatasetQueryBackendTest.kt",
            ),
            "MongoDB" to listOf(
                "backends/mongo/src/integrationTest/kotlin/me/ahoo/wow/mongo/query/MongoSnapshotQueryBackendTest.kt",
            ),
            "Elasticsearch" to listOf(
                "backends/elasticsearch/src/integrationTest/kotlin/me/ahoo/wow/elasticsearch/query/" +
                    "ElasticsearchSnapshotQueryBackendTest.kt",
            ),
            "ClickHouse" to listOf(
                "backends/clickhouse/src/integrationTest/kotlin/me/ahoo/wow/clickhouse/query/" +
                    "ClickHouseDatasetQueryBackendTest.kt",
            ),
        )

        val BACKEND_DISPLAY: Map<String, String> = mapOf(
            "memory" to "memory",
            "postgres" to "PostgreSQL",
            "mongo" to "MongoDB",
            "elasticsearch" to "Elasticsearch",
            "clickhouse" to "ClickHouse",
        )

        /** The pages, and the name each gives a backend that is not its own. */
        val PAGES: Map<String, Map<String, String>> = mapOf(
            ReferenceRoundingTable.EN_PAGE to emptyMap(),
            ReferenceRoundingTable.ZH_PAGE to mapOf("内存" to "memory"),
        )

        val PLAIN_ROW = Marker("A plain field's", "普通字段的")

        /** The cases of the table, by the constant a subclass names each with. */
        val CASES = mapOf(
            "EXACT_PLAIN_AGGREGATE" to EXACT_PLAIN_AGGREGATE,
            "OUT_OF_RANGE_REFUSED" to OUT_OF_RANGE_REFUSED,
            "SUBNORMAL_REFUSED" to SUBNORMAL_REFUSED,
        )

        /** Which of the table's cases [source]'s `semanticDivergences` lists, by its constant or its id: its `setOf(…)`. */
        fun divergencesOf(source: String): Set<String> {
            val declared = source.indexOf("override val semanticDivergences")
            if (declared < 0) return emptySet()
            val open = source.indexOf("setOf(", declared) + "setOf".length
            var depth = 0
            val close = (open until source.length).first { at ->
                when (source[at]) {
                    '(' -> depth++
                    ')' -> depth--
                }
                depth == 0
            }
            val listed = source.substring(open, close)
            return CASES.filter { (constant, id) -> constant in listed || "\"$id\"" in listed }.values.toSet()
        }

        /** The backends a cell names, each by the name [BACKENDS] knows it by; a parenthesis qualifies one. */
        fun backendsOf(cell: String, names: Map<String, String>): Set<String> =
            splitTopLevel(cell).map { it.substringBefore(" (").substringBefore("（").trim() }
                .filter(String::isNotEmpty).map { names[it] ?: it }.toSet()

        /** Splits on `, ` / `、` outside parentheses so parenthetical notes like `(sum, min and max)` stay intact. */
        fun splitTopLevel(cell: String): List<String> {
            val parts = mutableListOf<String>()
            var depth = 0
            var start = 0
            var index = 0
            while (index < cell.length) {
                when (cell[index]) {
                    '(', '（' -> depth++
                    ')', '）' -> depth--
                    '、' -> if (depth == 0) {
                        parts += cell.substring(start, index)
                        start = index + 1
                    }
                    ',' -> if (depth == 0 && index + 1 < cell.length && cell[index + 1] == ' ') {
                        parts += cell.substring(start, index)
                        start = index + 2
                        index++
                    }
                }
                index++
            }
            parts += cell.substring(start)
            return parts
        }
    }
}
