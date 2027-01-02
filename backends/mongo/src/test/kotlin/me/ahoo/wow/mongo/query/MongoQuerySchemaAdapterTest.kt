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

package me.ahoo.wow.mongo.query

import com.mongodb.client.ListCollectionsIterable
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.WindowFunction
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.IntegerWidth
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.VirtualThreads
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds

class MongoQuerySchemaAdapterTest {
    private fun QueryModelSchema.capabilities(path: String): Set<QueryCapability> =
        checkNotNull(field(QueryField(path))) { "$path is unknown." }.capabilities

    private fun QueryModelSchema.physical(path: String, capability: QueryCapability = QueryCapability.PRESENCE): String =
        checkNotNull(checkNotNull(field(QueryField(path))).binding(capability)).physicalField.path

    @Test
    fun `every logical path binds to where the snapshot document stores it`() {
        val schema = MongoQueryTestSchemas.SCHEMA
        schema.physical("tenantId").assert().isEqualTo("tenant_id")
        schema.physical("aggregateId").assert().isEqualTo("aggregate_id")
        schema.physical("ownerId").assert().isEqualTo("owner_id")
        schema.physical("spaceId").assert().isEqualTo("space_id")
        schema.physical("firstEventTime").assert().isEqualTo("first_event_time")
        schema.physical("lastEventTime").assert().isEqualTo("last_event_time")
        schema.physical("operator.id").assert().isEqualTo("operator.id")
        schema.physical("operator.tenantId").assert().isEqualTo("operator.tenant_id")
        schema.physical("operator.actedElsewhere").assert().isEqualTo("operator.acted_elsewhere")
        schema.physical("firstOperator.id").assert().isEqualTo("first_operator.id")
        schema.physical("firstOperator.tenantId").assert().isEqualTo("first_operator.tenant_id")
        schema.physical("firstOperator.actedElsewhere").assert().isEqualTo("first_operator.acted_elsewhere")
        schema.physical("version").assert().isEqualTo("version")
        schema.physical("deleted").assert().isEqualTo("deleted")
        schema.physical("state.name").assert().isEqualTo("state.name")
        schema.physical("access.region").assert().isEqualTo("access.region")
        checkNotNull(schema.field(QueryField("tenantId"))).let { field ->
            field.responseField.assert().isEqualTo(QueryField("tenantId"))
            field.projectionField.assert().isEqualTo(QueryField("tenant_id"))
        }
    }

    @Test
    fun `values get what MongoDB runs exactly`() {
        val schema = MongoQueryTestSchemas.SCHEMA
        schema.capabilities("state.amount").assert().contains(
            QueryCapability.EXACT_MATCH,
            QueryCapability.RANGE,
            QueryCapability.SORT,
            QueryCapability.CURSOR_SORT,
            QueryCapability.AGGREGATE_NUMERIC,
        )
        schema.capabilities("state.createdAt").assert().contains(QueryCapability.AGGREGATE_TEMPORAL)
        schema.capabilities(
            "lastEventTime"
        ).assert().contains(QueryCapability.AGGREGATE_TEMPORAL, QueryCapability.CURSOR_SORT)
        // A date string is stored as text: it only exists.
        schema.capabilities("state.issuedAt").assert().containsExactly(QueryCapability.PRESENCE)
        // MongoDB reads each type of a mixed value on its own, unlike PostgreSQL; no cursor orders it.
        schema.capabilities("state.mixed").assert().contains(QueryCapability.EXACT_MATCH, QueryCapability.RANGE)
        schema.capabilities("state.mixed").assert().doesNotContain(QueryCapability.CURSOR_SORT)
        // An array sorts by its least or greatest element, but no cursor orders it.
        schema.capabilities("state.keywords").assert().contains(QueryCapability.SORT, QueryCapability.EXACT_MATCH)
        schema.capabilities("state.keywords").assert().doesNotContain(QueryCapability.CURSOR_SORT)
        schema.capabilities("state.lines").assert().contains(QueryCapability.ELEMENT_SCOPE)
        schema.capabilities("state.lines.parts").assert().contains(QueryCapability.ELEMENT_SCOPE)
    }

    @Test
    fun `the storage runs RANK natively while TOTAL, RUNNING, PREVIOUS and dense fill are residual`() {
        val schema = MongoQueryTestSchemas.SCHEMA
        schema.storage.parallelArraySort.assert().isEqualTo(SupportMode.NONE)
        schema.storage.aggregation.window(WindowFunction.TOTAL).assert().isEqualTo(SupportMode.RESIDUAL)
        schema.storage.aggregation.window(WindowFunction.RUNNING).assert().isEqualTo(SupportMode.RESIDUAL)
        schema.storage.aggregation.window(WindowFunction.PREVIOUS).assert().isEqualTo(SupportMode.RESIDUAL)
        schema.storage.aggregation.window(WindowFunction.RANK).assert().isEqualTo(SupportMode.NATIVE)
        schema.storage.aggregation.denseFill.assert().isEqualTo(SupportMode.RESIDUAL)
        schema.storage.aggregation.having.assert().isEqualTo(SupportMode.NATIVE)
        schema.provisional.assert().isFalse()
        schema.capabilities.assert().isEmpty()
    }

    @Test
    fun `declared maps, nested arrays, and unions decide MongoDB capabilities`() {
        fun scalar(type: QueryValueType) = QueryFieldDeclaration(valueTypes = DeclarationValue.Set(setOf(type)))
        fun array(item: QueryFieldDeclaration) = QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.ARRAY),
            items = DeclarationValue.Set(item),
        )
        fun objectOf(vararg properties: Pair<String, QueryFieldDeclaration>) = QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.OBJECT),
            properties = DeclarationValue.Set(properties.toMap()),
        )
        fun union(vararg alternatives: QueryFieldDeclaration) =
            QueryFieldDeclaration(alternatives = DeclarationValue.Set(alternatives.toList()))

        val declaration = QuerySchemaDeclaration(
            querySchema {
                field("state.labels") { values { types(QueryValueType.STRING) } }
                field("state.matrix") { items { items { types(QueryValueType.INTEGER) } } }
            }.fields + mapOf(
                QueryField("state.choice") to union(scalar(QueryValueType.STRING), array(scalar(QueryValueType.STRING))),
                QueryField("state.either") to union(
                    objectOf("a" to scalar(QueryValueType.STRING)),
                    array(objectOf("a" to scalar(QueryValueType.STRING))),
                ),
                QueryField("state.number") to union(scalar(QueryValueType.INTEGER), scalar(QueryValueType.DECIMAL)),
                QueryField("state.mixedArray") to union(
                    array(scalar(QueryValueType.INTEGER)),
                    array(scalar(QueryValueType.STRING)),
                ),
            ),
        )
        val context = QuerySchemaContext(QueryModelRef.Snapshot(MongoQueryTestSchemas.TYPE))
        val schema = runBlocking {
            DefaultQueryModelSchemaProvider(
                context,
                listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
                MongoQueryTestSchemas.adapter(),
            ).schema()
        }
        schema.capabilities("state.labels.en").assert()
            .contains(QueryCapability.EXACT_MATCH, QueryCapability.CURSOR_SORT)
        // An array of arrays has no single item to compare.
        schema.capabilities("state.matrix").assert().doesNotContain(QueryCapability.EXACT_MATCH)
        schema.capabilities("state.choice").assert().contains(QueryCapability.EXACT_MATCH, QueryCapability.SORT)
        schema.capabilities("state.choice").assert().doesNotContain(QueryCapability.CURSOR_SORT)
        schema.capabilities("state.either").assert().contains(QueryCapability.PRESENCE)
        schema.capabilities("state.either").assert().doesNotContain(QueryCapability.ELEMENT_SCOPE)
        schema.capabilities("state.number").assert().contains(QueryCapability.RANGE, QueryCapability.CURSOR_SORT)
        schema.capabilities("state.mixedArray").assert().contains(QueryCapability.EXACT_MATCH)
        schema.capabilities("state.mixedArray").assert().doesNotContain(QueryCapability.CURSOR_SORT)
    }

    @Test
    fun `a union holding text that does not order keeps its bindings`() {
        val issuedOn = QueryValueSchema(
            QueryValueKind.UNION,
            alternatives = listOf(
                QueryValueSchema(
                    QueryValueKind.SCALAR,
                    valueTypes = setOf(QueryValueType.STRING),
                    semanticType = Temporal.Formatted("dd/MM/yyyy"),
                ),
                QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf(
                        "day" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.INTEGER)),
                    ),
                ),
            ),
        )
        val state = QueryValueSchema(QueryValueKind.OBJECT, properties = mapOf("issuedOn" to issuedOn))
        val root = QueryValueSchema(QueryValueKind.OBJECT, properties = mapOf("state" to state))
        val bindings = MongoQuerySchemaAdapter.facts(LogicalQuerySchema(root), emptyList()).bindings
        fun granted(path: String): Set<QueryCapability> =
            bindings.getValue(QueryPathTemplate(path.split('.').map(QueryPathSegment::Property))).bindings.keys
        granted("state.issuedOn").assert().contains(QueryCapability.PRESENCE)
        granted("state.issuedOn.day").assert().contains(QueryCapability.PRESENCE, QueryCapability.RANGE)
    }

    @Test
    fun `a text index proves full-text search over the whole record`() {
        fun search(index: Document): Set<QueryCapability> =
            MongoQueryTestSchemas.schema(MongoQueryTestSchemas.adapter(indexes = listOf(index))).capabilities
        val text = Document("name", "text").append("key", Document("state.name", "text"))
        search(
            text
        ).assert().containsExactlyInAnyOrder(QueryCapability.FULL_TEXT_TERMS, QueryCapability.FULL_TEXT_PHRASE)
        search(Document(text).append("hidden", true)).assert().isEmpty()
        search(Document(text).append("partialFilterExpression", Document("deleted", false))).assert().isEmpty()
        search(Document("name", "owner_ix").append("key", Document("tenant_id", 1))).assert().isEmpty()
    }

    @Test
    fun `a schema read that outlasts operationTimeout fails with StorageUnavailableException cause (#10642)`() {
        val blocked = CountDownLatch(1)
        val listing = mockk<ListCollectionsIterable<Document>> {
            every { filter(any()) } returns this
            every { first() } answers {
                blocked.await()
                null
            }
        }
        val database = mockk<MongoDatabase> {
            every { listCollections() } returns listing
        }
        val adapter = MongoQuerySchemaAdapter(
            database,
            "wow_snapshot__shop__order",
            VirtualThreads.dispatcher,
            operationTimeout = 20.milliseconds,
        )
        try {
            val thrown = assertThrows<QuerySchemaUnavailableException> {
                runBlocking { adapter.facts(LogicalQuerySchema(QueryValueSchema(QueryValueKind.OBJECT))) }
            }
            (thrown.cause is StorageUnavailableException).assert().isTrue()
        } finally {
            blocked.countDown()
        }
    }

    @Test
    fun `decimal and unbounded integer fields declare decimal128 rounding while bounded integers declare none`() {
        val logical = LogicalQuerySchema(
            QueryValueSchema(
                QueryValueKind.OBJECT,
                properties = linkedMapOf(
                    "amount" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.DECIMAL)),
                    "big" to QueryValueSchema(
                        QueryValueKind.SCALAR,
                        valueTypes = setOf(QueryValueType.INTEGER),
                        integerWidth = IntegerWidth.UNBOUNDED,
                    ),
                    "count64" to QueryValueSchema(
                        QueryValueKind.SCALAR,
                        valueTypes = setOf(QueryValueType.INTEGER),
                        integerWidth = IntegerWidth.INT64,
                    ),
                    "count32" to QueryValueSchema(
                        QueryValueKind.SCALAR,
                        valueTypes = setOf(QueryValueType.INTEGER),
                        integerWidth = IntegerWidth.INT32,
                    ),
                ),
            ),
        )
        val facts = MongoQuerySchemaAdapter.facts(logical, emptyList())
        val expected = mapOf(
            AggregationFunction.SUM to NumericArithmetic.DECIMAL128,
            AggregationFunction.AVG to NumericArithmetic.DECIMAL128,
        )
        fun roundingOf(name: String) = facts.bindings.entries.single {
            it.key.segments == listOf(QueryPathSegment.Property(name))
        }.value.rounding

        roundingOf("amount").assert().isEqualTo(expected)
        roundingOf("big").assert().isEqualTo(expected)
        roundingOf("count64").assert().isEmpty()
        roundingOf("count32").assert().isEmpty()
        facts.storage.omitsComputedOverflow.assert().isTrue()
    }
}
