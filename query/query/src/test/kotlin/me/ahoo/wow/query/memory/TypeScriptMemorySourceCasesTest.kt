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

package me.ahoo.wow.query.memory

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.AggregateCase
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.ListCase
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.query.tck.SnapshotAggregationCases
import me.ahoo.wow.query.tck.SnapshotDateBucketCases
import me.ahoo.wow.query.tck.SnapshotMatrixCases
import me.ahoo.wow.query.tck.SnapshotValueComparisonCases
import me.ahoo.wow.spi.json.query.QueryProtocolJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.toKotlinDuration

/**
 * Shared conformance cases between Wow's in-memory query reference and `@ahoo-wang/wow-view-engine/testing`'s
 * `memorySource` (#10459).
 *
 * Every case is executed through [DefaultQueryGateway] at [QueryEntry.HTTP] backed by [InMemoryQueryStorage] — storing
 * the records (with numbers a double or JS safe integer cannot hold as their exact decimal text), the HTTP query JSON
 * *before* admission, and the exact rows, ids, or refusal code/violation returned by the reference.
 *
 * Regenerate the fixture, never edit it by hand:
 * `./gradlew :query:test --tests "*TypeScriptMemorySourceCasesTest" --rerun -Dwow-test.snapshot.update=true`.
 */
class TypeScriptMemorySourceCasesTest {
    @Test
    fun `every SnapshotAggregationCases, SnapshotDateBucketCases, SnapshotMatrixCases and SnapshotValueComparisonCases test is covered or explicitly excluded`() {
        val catalog = TypeScriptMemorySourceCaseCatalog.build()
        val coveredBySource = catalog.cases
            .filter { it.tckTest != null }
            .groupBy({ it.source }, { it.tckTest!! })
        val requiredBySource = mapOf(
            "SnapshotAggregationCases" to tckTestNames(SnapshotAggregationCases::class.java),
            "SnapshotDateBucketCases" to tckTestNames(SnapshotDateBucketCases::class.java),
            "SnapshotMatrixCases" to tckTestNames(SnapshotMatrixCases::class.java),
            "SnapshotValueComparisonCases" to tckTestNames(SnapshotValueComparisonCases::class.java),
        )
        requiredBySource.forEach { (source, required) ->
            required.assert().describedAs(source).isNotEmpty()
            val covered = coveredBySource[source].orEmpty().toSet()
            val excluded = EXCLUDED_TCK_TESTS[source].orEmpty().keys
            (covered - required).assert()
                .describedAs("Unknown tckTest names referenced for $source")
                .isEmpty()
            (excluded - required).assert()
                .describedAs("Stale EXCLUDED_TCK_TESTS entries for $source")
                .isEmpty()
            (covered intersect excluded).assert()
                .describedAs("Tests both covered and excluded for $source")
                .isEmpty()
            (required - covered - excluded).assert()
                .describedAs("TCK tests missing from TypeScriptMemorySourceCaseCatalog for $source")
                .isEmpty()
        }
    }

    private fun tckTestNames(clazz: Class<*>): Set<String> =
        clazz.declaredMethods
            .filter { it.isAnnotationPresent(Test::class.java) }
            .map { it.name }
            .toSet()

    @Test
    fun `the fixture should hold the in-memory reference answers for every memorySource conformance case`() {
        val actual = render()
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            FIXTURE.writeText(actual)
        }
        FIXTURE.exists().assert()
            .describedAs(
                "Missing $FIXTURE: generate with ./gradlew :query:test --tests \"*TypeScriptMemorySourceCasesTest\" " +
                    "--rerun -Dwow-test.snapshot.update=true",
            )
            .isTrue()
        FIXTURE.readText().assert()
            .describedAs(
                "Regenerate $FIXTURE with ./gradlew :query:test --tests \"*TypeScriptMemorySourceCasesTest\" " +
                    "--rerun -Dwow-test.snapshot.update=true, then make typescript/wow-view-engine pass " +
                    "test/testingMemorySourceCases.test.ts.",
            )
            .isEqualTo(actual)
    }

    private fun render(): String = runBlocking {
        val catalog = TypeScriptMemorySourceCaseCatalog.build()
        val mapper = QueryProtocolJson.mapper
        val root = mapper.createObjectNode()
        root.put(
            "source",
            "query TypeScriptMemorySourceCasesTest: DefaultQueryGateway(HTTP) over InMemoryQueryStorage",
        )
        val recordSetsNode = mapper.createObjectNode()
        val gateways = LinkedHashMap<String, DefaultQueryGateway>()
        catalog.recordSets.forEach { (key, snapshots) ->
            val (gateway, records) = prepare(snapshots)
            gateways[key] = gateway
            val array = mapper.createArrayNode()
            records.forEach { array.add(encodeRecordNumbers(it)) }
            recordSetsNode.set(key, array)
        }
        root.set("recordSets", recordSetsNode)

        val casesArray = mapper.createArrayNode()
        catalog.cases.forEach { spec ->
            val gateway = gateways.getValue(spec.recordsKey)
            val entry = mapper.createObjectNode()
            entry.put("id", spec.id)
            entry.put("source", spec.source)
            entry.put("records", spec.recordsKey)
            when (spec) {
                is AggregateCase -> {
                    entry.put("kind", "aggregate")
                    entry.set("query", mapper.valueToTree(spec.query))
                    evaluateAggregate(gateway, spec, entry)
                }
                is ListCase -> {
                    entry.put("kind", "list")
                    entry.set("query", mapper.valueToTree(spec.query))
                    evaluateList(gateway, spec, entry)
                }
            }
            casesArray.add(entry)
        }
        root.set("cases", casesArray)
        mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n"
    }

    private suspend fun prepare(snapshots: List<SnapshotRecord>): Pair<DefaultQueryGateway, List<ObjectNode>> {
        val storage = InMemoryQueryStorage()
        snapshots.forEach(storage::save)
        val type = TypeScriptMemorySourceCaseCatalog.TYPE
        val binding = storage.binding(type)
        val ref = QueryModelRef.Snapshot(type)
        val context = QuerySchemaContext(ref)
        val schema = DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, QueryBackendSpec.DECLARATION)))),
            binding.storage,
        ).schema()
        val policy = QueryEntryPolicy(
            http = QueryBudget(QueryBudget.HTTP_LABEL, timeout = Duration.ofSeconds(30).toKotlinDuration()),
        )
        val gateway = DefaultQueryGateway(
            ref,
            binding.backend,
            FixedQueryModelSchemaProvider(schema),
            entryPolicy = policy,
        )
        return gateway to storage.records(type)
    }

    private suspend fun evaluateAggregate(
        gateway: DefaultQueryGateway,
        spec: AggregateCase,
        entry: ObjectNode,
    ) {
        val result = runCatching { gateway.aggregate(spec.query, HTTP).toList() }
        val error = result.exceptionOrNull()
        if (error == null) {
            val rows: ArrayNode = QueryProtocolJson.mapper.createArrayNode()
            result.getOrThrow().forEach(rows::add)
            entry.set("rows", rows)
        } else {
            val refused = error as? QueryRequestException
                ?: throw AssertionError("Unexpected error for ${spec.id}", error)
            entry.set("refusal", refusalNode(refused))
        }
    }

    private suspend fun evaluateList(
        gateway: DefaultQueryGateway,
        spec: ListCase,
        entry: ObjectNode,
    ) {
        val result = runCatching { gateway.list(spec.query, HTTP).toList() }
        val error = result.exceptionOrNull()
        if (error == null) {
            val ids: ArrayNode = QueryProtocolJson.mapper.createArrayNode()
            result.getOrThrow().forEach { ids.add(it.path("aggregateId").stringValue()) }
            entry.set("ids", ids)
        } else {
            val refused = error as? QueryRequestException
                ?: throw AssertionError("Unexpected error for ${spec.id}", error)
            entry.set("refusal", refusalNode(refused))
        }
    }

    private fun refusalNode(refused: QueryRequestException): ObjectNode {
        val mapper = QueryProtocolJson.mapper
        val node = mapper.createObjectNode()
        node.put("code", refused.errorCode)
        val violation = mapper.createObjectNode()
        val detail = checkNotNull(refused.violation) { "Refusal has no violation: ${refused.errorCode}" }
        violation.put("path", detail.location)
        violation.put("code", detail.code)
        node.set("violation", violation)
        return node
    }

    private fun encodeRecordNumbers(node: JsonNode): JsonNode = when {
        node.isObject -> {
            val copy = QueryProtocolJson.mapper.createObjectNode()
            node.properties().forEach { (key, value) -> copy.set(key, encodeRecordNumbers(value)) }
            copy
        }
        node.isArray -> {
            val copy = QueryProtocolJson.mapper.createArrayNode()
            node.forEach { copy.add(encodeRecordNumbers(it)) }
            copy
        }
        node.isNumber -> {
            if (node.isIntegralNumber) {
                val integer = node.bigIntegerValue()
                if (integer >= MIN_SAFE_INTEGER && integer <= MAX_SAFE_INTEGER) {
                    node
                } else {
                    QueryProtocolJson.mapper.nodeFactory.stringNode(integer.toString())
                }
            } else {
                val decimal = node.decimalValue()
                if (doubleHolds(decimal)) {
                    node
                } else {
                    QueryProtocolJson.mapper.nodeFactory.stringNode(decimal.toPlainString())
                }
            }
        }
        else -> node
    }

    private fun doubleHolds(value: BigDecimal): Boolean {
        val asDouble = value.toDouble()
        if (!asDouble.isFinite()) return false
        return BigDecimal(asDouble.toString()).compareTo(value) == 0
    }

    private companion object {
        val FIXTURE: Path =
            Path.of("..", "..", "typescript", "wow-view-engine", "test", "fixtures", "memory-source-cases.json")
        val HTTP = QueryCaller(entry = QueryEntry.HTTP)
        val MIN_SAFE_INTEGER: BigInteger = BigInteger.valueOf(-9_007_199_254_740_991L)
        val MAX_SAFE_INTEGER: BigInteger = BigInteger.valueOf(9_007_199_254_740_991L)
        val EXCLUDED_TCK_TESTS: Map<String, Map<String, String>> = mapOf(
            "SnapshotMatrixCases" to mapOf(
                "matrix - ANY, FIRST and LAST over a string past Elasticsearch's keyword limit" to
                    "Elasticsearch keyword ignore_above limit",
                "matrix - a TERMS search with a leading minus and quoted text" to
                    "backend search query parser syntax (outside memorySource literal search)",
                "matrix - a search under OR beside an equality" to
                    "backend search query syntax",
                "matrix - an in, an ids and a contains-all of more values than a store's request holds" to
                    "backend store request batch size limit",
                "matrix - a NUL in a group's missing key" to
                    "backend NUL-byte storage encoding",
                "matrix - a NUL in the operand of an equality, a membership and a range" to
                    "backend NUL-byte filter encoding",
                "matrix - a NUL and an unpaired surrogate in a literal match" to
                    "backend NUL/surrogate literal encoding",
                "matrix - a keyset walk on a nullable key descending" to
                    "cursor/keyset pagination (outside aggregation/list parity)",
                "matrix - an unindexed sort with unindexed-sort-expensive and no expensive operators" to
                    "query admission index-cost policy",
                "matrix - an eq null with no expensive operators" to
                    "query admission expensive-operator policy",
                "matrix - an after-now offset past the clock's range" to
                    "query admission clock-range policy",
                "matrix - exists and not-exists of a snapshot's owner, space, access and operators" to
                    "FilterSemantics (covered by testingFilterSemantics.test.ts)",
            ),
            "SnapshotValueComparisonCases" to mapOf(
                "a date's equality and membership match every text of its instant" to
                    "ISO/offset date-text variants (outside #10459)",
                "a date's range holds every text of its instant, and a millisecond later apart" to
                    "ISO/offset date-text variants (outside #10459)",
                "a date compares at its millisecond, two instants within one equal and one in the next apart" to
                    "ISO/offset date-text variants (outside #10459)",
                "a list sorted by a date orders by instant" to
                    "ISO/offset date-text variants (outside #10459)",
                "a date's TERMS groups and DISTINCT_COUNT count every text of its instant once" to
                    "ISO/offset date-text variants (outside #10459)",
                "a RUNNING total over date groups accumulates by instant" to
                    "ISO/offset date-text variants and window derived expressions",
                "a top-N by a FIRST or LAST date picks the earlier instant" to
                    "ISO/offset date-text variants (outside #10459)",
                "a number's equality and membership match it in every width" to
                    "storage numeric width variants (int32/int64/double/BigDecimal)",
                "a number's TERMS groups and DISTINCT_COUNT count it once in every width" to
                    "storage numeric width variants (int32/int64/double/BigDecimal)",
                "TOTAL, RUNNING and RANK within a number partition its widths together" to
                    "storage numeric width variants and window derived expressions",
                "PREVIOUS pairs a group with the earlier one whose number is the same in another width" to
                    "storage numeric width variants and window derived expressions",
                "a top-N by a FIRST or LAST number orders it by value across widths" to
                    "storage numeric width variants (int32/int64/double/BigDecimal)",
            ),
        )
    }
}
