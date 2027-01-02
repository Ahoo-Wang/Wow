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

package me.ahoo.wow.query.aggregation

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryQueryBackend
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * The groups of an aggregation ordered by an ANY, FIRST or LAST metric of a field whose values are of several kinds
 * come in the order a list gives the same values ([me.ahoo.wow.query.backend.orderOf]): a missing value first, then
 * numbers, strings and booleans (#8964). The reference backend takes its top N in the core ([BoundedTopRows]), which
 * failed such a query with a server fault before. The field is declared with three types, and a second one is
 * declared an integer but stores a string: admission sees the first and cannot see the second.
 */
internal class MixedKindMetricOrderTest {
    private val storage = InMemoryDatasetStorage()
    private val target by lazy { runBlocking { target() } }
    private val schema: QueryModelSchema get() = target.first
    private val backend: InMemoryQueryBackend get() = target.second
    private val grp = QueryField("grp")

    private suspend fun target(): Pair<QueryModelSchema, InMemoryQueryBackend> {
        val rows = listOf(
            row("a", "text", 3),
            row("b", 42, "many"),
            row("c", 7, null),
            row("d", true, 1),
            row("e", null, 10),
        )
        val dataset = dataset(storage.put("mixed-kinds", rows))
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        return catalog.schema(QueryModelRef.Dataset(dataset.name)) to
            checkNotNull(storage.binding(dataset)).backend as InMemoryQueryBackend
    }

    private fun row(group: String, label: Any?, count: Any?): ObjectNode {
        val node = WowJson.mapper.createObjectNode().put("id", group).put("tenant_id", "t1").put("grp", group)
        node.putValue("label", label)
        node.putValue("count", count)
        return node
    }

    private fun ObjectNode.putValue(field: String, value: Any?) {
        when (value) {
            null -> Unit
            is String -> put(field, value)
            is Int -> put(field, value)
            is Boolean -> put(field, value)
            else -> error("Unexpected value $value")
        }
    }

    private fun dataset(binding: ObjectNode): QueryDataset =
        QueryDataset.of(DatasetName.of("memory", "mixed-kinds")) {
            tenant("tenant_id")
            identity("id")
            storage(binding)
            field("tenant_id") { types(QueryValueType.STRING) }
            field("id") { types(QueryValueType.STRING) }
            field("grp") { types(QueryValueType.STRING) }
            field("label") { types(QueryValueType.STRING, QueryValueType.INTEGER, QueryValueType.BOOLEAN) }
            field("count") { types(QueryValueType.INTEGER) }
        }

    private fun listed(field: String, direction: Sort.Direction): List<String> = runBlocking {
        backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(sort = listOf(Sort(QueryField(field), direction), Sort(grp, Sort.Direction.ASC))),
                schema,
            ),
        ).toList().map { it.path("grp").asString() }
    }

    private fun grouped(metric: AggregationMetric, direction: Sort.Direction, limit: Int = 10): List<String> =
        runBlocking {
            backend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(grp, alias = "grp")),
                        metrics = listOf(metric),
                        sort = listOf(Sort(QueryField(metric.alias), direction), Sort(grp, Sort.Direction.ASC)),
                        limit = limit,
                    ),
                    schema,
                ),
            ).toList().map { it.path("grp").asString() }
        }

    private fun metrics(field: String): List<AggregationMetric> = listOf(
        AggregationMetric.AnyValue(QueryField(field), alias = "value"),
        AggregationMetric.First(QueryField(field), alias = "value", orderBy = QueryField("id")),
        AggregationMetric.Last(QueryField(field), alias = "value", orderBy = QueryField("id")),
    )

    @Test
    fun `a list orders the values of a field of several types by kind`() {
        listed("label", Sort.Direction.ASC).assert().containsExactly("e", "c", "b", "a", "d")
        listed("label", Sort.Direction.DESC).assert().containsExactly("d", "a", "b", "c", "e")
    }

    @Test
    fun `groups ordered by an ANY, FIRST or LAST metric of the field come in the list's order`() {
        Sort.Direction.entries.forEach { direction ->
            val listed = listed("label", direction)
            metrics("label").forEach { metric ->
                grouped(metric, direction).assert().describedAs("$metric $direction").isEqualTo(listed)
                // A limit below the group count takes the same first groups.
                grouped(metric, direction, limit = 2).assert().describedAs("$metric $direction top 2")
                    .isEqualTo(listed.take(2))
            }
        }
    }

    @Test
    fun `groups ordered by a metric of a field that stores a value of another kind than declared come in the list's order`() {
        listed("count", Sort.Direction.ASC).assert().containsExactly("c", "d", "a", "e", "b")
        Sort.Direction.entries.forEach { direction ->
            val listed = listed("count", direction)
            metrics("count").forEach { metric ->
                grouped(metric, direction).assert().describedAs("$metric $direction").isEqualTo(listed)
            }
        }
    }

    private fun driftTarget(t0: Long, day: Long): Pair<QueryModelSchema, InMemoryQueryBackend> {
        val driftStorage = InMemoryDatasetStorage()
        val rows = listOf(
            "g1" to "{\"k\":1}",
            "g2" to "true",
            "g3" to "[2,10]",
            "g4" to "\"a\"",
            "g5" to "5",
            "g6" to "[null,\"z\"]",
            "g7" to "null",
        ).mapIndexed { index, (grpName, json) ->
            WowJson.mapper.createObjectNode()
                .put("id", grpName)
                .put("tenant_id", "t1")
                .put("grp", grpName)
                .put("ts", t0 + index * day)
                .apply { set("val", WowJson.mapper.readTree(json)) }
        }
        val dataset = QueryDataset.of(DatasetName.of("memory", "bson-drift")) {
            tenant("tenant_id")
            identity("id")
            storage(driftStorage.put("bson-drift", rows))
            field("tenant_id") { types(QueryValueType.STRING) }
            field("id") { types(QueryValueType.STRING) }
            field("grp") { types(QueryValueType.STRING) }
            field("ts") {
                types(QueryValueType.INTEGER)
                temporalEpoch()
            }
            field("val") { types(QueryValueType.STRING) }
        }
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = driftStorage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        return runBlocking { catalog.schema(QueryModelRef.Dataset(dataset.name)) } to
            checkNotNull(driftStorage.binding(dataset)).backend as InMemoryQueryBackend
    }

    @Test
    fun `groups ordered by an ANY, FIRST or LAST of objects, arrays and booleans follow BSON list order`() {
        val t0 = 1_700_006_400_000L // 2023-11-15T00:00:00Z (midnight UTC)
        val day = 86_400_000L
        val (driftSchema, driftBackend) = driftTarget(t0, day)
        val valField = QueryField("val")
        val tsField = QueryField("ts")

        Sort.Direction.entries.forEach { direction ->
            val listed = runBlocking {
                driftBackend.list(
                    QueryAdmission.Trusted.list(
                        ListQuery(sort = listOf(Sort(valField, direction), Sort(grp, Sort.Direction.ASC))),
                        driftSchema,
                    ),
                ).toList().map { it.path("grp").asString() }
            }
            val expected = if (direction == Sort.Direction.ASC) {
                listOf("g6", "g7", "g3", "g5", "g4", "g1", "g2")
            } else {
                listOf("g2", "g1", "g6", "g4", "g3", "g5", "g7")
            }
            listed.assert().isEqualTo(expected)
            val groups = listOf(
                AggregationGroup.Terms(grp, alias = "grp"),
                AggregationGroup.DateHistogram(tsField, alias = "day", unit = AggregationDateUnit.DAY, dense = true),
            )
            val metrics = listOf(
                AggregationMetric.AnyValue(valField, alias = "value"),
                AggregationMetric.First(valField, alias = "value", orderBy = tsField),
                AggregationMetric.Last(valField, alias = "value", orderBy = tsField),
            )
            groups.forEach { group ->
                metrics.forEach { metric ->
                    listOf(7, 3).forEach { limit ->
                        val actual = runBlocking {
                            driftBackend.aggregate(
                                QueryAdmission.Trusted.aggregate(
                                    AggregationQuery(
                                        groupBy = listOf(group),
                                        metrics = listOf(metric),
                                        sort = listOf(
                                            Sort(QueryField("value"), direction),
                                            Sort(QueryField(group.alias), Sort.Direction.ASC),
                                        ),
                                        limit = limit,
                                    ),
                                    driftSchema,
                                ),
                            ).toList().map { row ->
                                val key = row.path(group.alias)
                                if (key.isString) key.asString() else "g${((key.longValue() - t0) / day).toInt() + 1}"
                            }
                        }
                        val label = "$metric $group $direction top $limit"
                        actual.assert().describedAs(label).isEqualTo(listed.take(limit))
                    }
                }
            }
        }
    }

    @Test
    fun `a MIN of the field of several types stays refused at admission, as a MIN of a string is`() {
        val refused = runCatching {
            grouped(
                AggregationMetric.Numeric(
                    AggregationFunction.MIN,
                    AggregationExpression.Field(QueryField("label")),
                    "value",
                ),
                Sort.Direction.DESC,
            )
        }.exceptionOrNull()
        val refusal = assertInstanceOf(QuerySchemaValidationException::class.java, refused)
        refusal.message.assert().contains("does not support [AGGREGATE_NUMERIC]")
    }
}
