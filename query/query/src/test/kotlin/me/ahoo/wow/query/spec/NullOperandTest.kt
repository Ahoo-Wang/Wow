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

package me.ahoo.wow.query.spec

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.NullNode

/**
 * A JSON null given as an equality's operand is `null`: it matches, counts, costs and asks of a field what
 * `EqualFilter(field, null)` does, which is what `IS_NULL` does.
 */
class NullOperandTest {
    /** The forms of "the field holds nothing", in which a caller may write it. */
    private fun absent(field: QueryField<*>): List<FilterExpression> =
        listOf(IsNullFilter(field), EqualFilter(field, null), EqualFilter.of(field, NullNode.instance))

    /** The forms of "the field holds something". */
    private fun present(field: QueryField<*>): List<FilterExpression> =
        listOf(IsNotNullFilter(field), NotEqualFilter(field, null), NotEqualFilter.of(field, NullNode.instance))

    /** Records without a score, with a null one, with a number and with a NaN; `nan`'s tags hold a null element. */
    private suspend fun scores(entryPolicy: QueryEntryPolicy = QueryEntryPolicy.DEFAULT): DefaultQueryGateway {
        val nodes = JsonNodeFactory.instance
        fun row(id: String) = nodes.objectNode().put("id", id).put("tenant", "t1")
        val rows = listOf(
            row("missing"),
            row("null").apply {
                putNull("score")
                putNull("tags")
            },
            row("one").apply {
                put("score", 1.5)
                putArray("tags").add("x")
            },
            row("nan").apply {
                put("score", Double.NaN)
                putArray("tags").addNull().add("x")
            },
        )
        val storage = InMemoryDatasetStorage()
        val dataset = QueryDataset.of(DatasetName.of("query", "scores")) {
            tenant("tenant")
            identity("id")
            storage(storage.put("scores", rows))
            listOf("id", "tenant").forEach { field(it) { types(QueryValueType.STRING) } }
            field("score") {
                types(QueryValueType.DECIMAL)
                nullable(true)
            }
            field("tags") {
                items {
                    types(QueryValueType.STRING)
                    nullable(true)
                }
                nullable(true)
            }
        }
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val ref = QueryModelRef.Dataset(dataset.name)
        return DefaultQueryGateway(
            ref,
            checkNotNull(storage.binding(dataset)).backend,
            FixedQueryModelSchemaProvider(catalog.schema(ref)),
            entryPolicy = entryPolicy,
        )
    }

    @Test
    fun `every form of a null lists and counts the same records, a NaN and a null element among them`() = runTest {
        val gateway = scores()
        val onlyId = Projection(include = listOf(QueryField("id")))
        listOf("score", "tags").map { QueryField(it) }.forEach { field ->
            mapOf(
                absent(field) to listOf("missing", "null"),
                present(field) to listOf("one", "nan"),
            ).forEach { (forms, ids) ->
                forms.forEach { filter ->
                    val label = "${filter.operator} of $field"
                    gateway.list(ListQuery(filter, onlyId, limit = 10), QueryCaller.IN_PROCESS).toList()
                        .map { it.path("id").stringValue() }.assert().describedAs(label)
                        .containsExactlyInAnyOrderElementsOf(ids)
                    gateway.count(CountQuery(filter), QueryCaller.IN_PROCESS).count.assert().describedAs(label)
                        .isEqualTo(ids.size.toLong())
                }
            }
        }
    }

    @Test
    fun `an entry that refuses expensive operators refuses every form of a null`() = runTest {
        val cheap = QueryBudget(QueryBudget.HTTP_LABEL, allowExpensiveOperators = false)
        val gateway = scores(QueryEntryPolicy(http = cheap))
        val http = QueryCaller(entry = QueryEntry.HTTP)
        val score = QueryField("score")
        (absent(score) + present(score)).forEach { filter ->
            assertThrows<QueryRequestException>("${filter.operator}") { gateway.count(CountQuery(filter), http) }
                .code.assert().isEqualTo(QueryErrorCodes.EXPENSIVE_OPERATOR_DISABLED)
        }
        gateway.count(CountQuery(EqualFilter(QueryField("id"), "one")), http).count.assert().isEqualTo(1L)
    }

    @Test
    fun `a field that grants its presence alone takes every form of a null and no other value`() = runTest {
        val type = ManifestFixtures.ORDER
        val schema = ManifestFixtures.schemaOf(
            ManifestQuerySchemaSource(
                ManifestFixtures.stateManifest(
                    mapOf(
                        "buyer" to mapOf(
                            "type" to "object",
                            "properties" to mapOf("name" to mapOf("type" to "string")),
                        ),
                    ),
                ),
            ),
        )
        val storage = InMemoryQueryStorage()
        listOf("{}", """{"buyer":null}""", """{"buyer":{"name":"ann"}}""").forEachIndexed { index, state ->
            storage.save(
                SnapshotRecord(
                    ref = type.ref("tenant", "o$index"),
                    version = 1,
                    schemaFingerprint = "test",
                    state = state,
                    scope = Scope.NONE,
                    firstEventTime = 1,
                    lastEventTime = 1,
                ),
            )
        }
        val backend = storage.binding(type).backend
        suspend fun count(filter: FilterExpression) =
            backend.countBounded(QueryAdmission.Trusted.count(CountQuery(filter), schema)).count
        val buyer = QueryField("state.buyer")
        absent(buyer).forEach { count(it).assert().describedAs("${it.operator}").isEqualTo(2L) }
        present(buyer).forEach { count(it).assert().describedAs("${it.operator}").isEqualTo(1L) }
        assertThrows<QuerySchemaValidationException> { count(EqualFilter(buyer, "ann")) }
            .violation?.code.assert().isEqualTo(QueryErrorCodes.UNSUPPORTED_CAPABILITY)
    }
}
