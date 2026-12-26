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
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.query.tck.SnapshotAggregationCases
import me.ahoo.wow.query.tck.SnapshotDateBucketCases
import me.ahoo.wow.spi.json.query.QueryProtocolJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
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
 * the records (with numbers a double cannot hold as their exact decimal text), the HTTP query JSON *before* admission,
 * and the exact rows, ids, or refusal code/violation returned by the reference.
 *
 * Regenerate the fixture, never edit it by hand:
 * `./gradlew :query:test --tests "*TypeScriptMemorySourceCasesTest" --rerun -Dwow-test.snapshot.update=true`.
 */
class TypeScriptMemorySourceCasesTest {
    @Test
    fun `every SnapshotAggregationCases and SnapshotDateBucketCases test is covered in the shared fixture catalog`() {
        val catalog = TypeScriptMemorySourceCaseCatalog.build()
        val covered = catalog.cases.mapNotNull { it.tckTest }.toSet()
        val required = listOf(SnapshotAggregationCases::class.java, SnapshotDateBucketCases::class.java)
            .flatMap { clazz ->
                clazz.declaredMethods
                    .filter { it.isAnnotationPresent(Test::class.java) }
                    .map { it.name }
            }
            .toSet()
        required.assert().isNotEmpty()
        val missing = required - covered
        missing.assert()
            .describedAs("TCK tests missing from TypeScriptMemorySourceCaseCatalog")
            .isEmpty()
    }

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
        val context = QuerySchemaContext(type, QueryModel.SNAPSHOT)
        val schema = DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, QueryBackendSpec.DECLARATION)))),
            binding.storage,
        ).schema()
        val policy = QueryEntryPolicy(
            http = QueryBudget(QueryBudget.HTTP_LABEL, timeout = Duration.ofSeconds(30).toKotlinDuration()),
        )
        val gateway = DefaultQueryGateway(
            type,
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
            val decimal = if (node.isIntegralNumber) BigDecimal(node.bigIntegerValue()) else node.decimalValue()
            if (doubleHolds(decimal)) {
                node
            } else {
                QueryProtocolJson.mapper.nodeFactory.stringNode(decimal.toPlainString())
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
    }
}
