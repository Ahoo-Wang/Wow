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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The reference orders a cursor by a value of one kind alone, as MongoDB does (#6968): a field whose declared types
 * are of two kinds (a string or an integer) sorts a list and a page, and a cursor over it is refused; an integer or a
 * decimal is one kind, a number, and orders a cursor.
 */
internal class InMemoryCursorFamiliesTest {
    private val type = AggregateType("reference", "cursor")

    private val schema: QueryModelSchema by lazy {
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        val declaration = querySchema {
            field("state.text") { types(QueryValueType.STRING) }
            field("state.number") { types(QueryValueType.INTEGER, QueryValueType.DECIMAL) }
            field("state.textOrNumber") { types(QueryValueType.STRING, QueryValueType.INTEGER) }
            field("state.textOrFlag") { types(QueryValueType.STRING, QueryValueType.BOOLEAN) }
        }
        val source = BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))
        val storage = InMemoryQueryStorage().binding(type).storage
        runBlocking { DefaultQueryModelSchemaProvider(context, listOf(source), storage).schema() }
    }

    private fun capabilities(schema: QueryModelSchema, path: String): Set<QueryCapability> =
        schema.field(QueryField(path))?.capabilities.orEmpty()

    @Test
    fun `a field of one kind orders a cursor, a field of two kinds a list alone`() {
        listOf("state.text", "state.number").forEach { path ->
            capabilities(schema, path).assert().describedAs(path).contains(QueryCapability.CURSOR_SORT)
        }
        listOf("state.textOrNumber", "state.textOrFlag").forEach { path ->
            capabilities(schema, path).assert().describedAs(path)
                .contains(QueryCapability.SORT).doesNotContain(QueryCapability.CURSOR_SORT)
        }
    }

    @Test
    fun `a cursor sorted by a field of two kinds is refused, and a list sorted by it admitted`() {
        val field = QueryField("state.textOrNumber")
        val sort = listOf(Sort(field, Sort.Direction.ASC))
        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.cursor(CursorQuery(sort = sort), schema)
        }.violation.assert().isEqualTo(QueryViolation.UnsupportedCapability(field, setOf(QueryCapability.CURSOR_SORT)))
        QueryAdmission.Trusted.list(ListQuery(sort = sort), schema).assert().isNotNull()
        val byNumber = listOf(Sort(QueryField("state.number"), Sort.Direction.ASC))
        QueryAdmission.Trusted.cursor(CursorQuery(sort = byNumber), schema).assert().isNotNull()
    }

    @Test
    fun `a dataset field of two kinds orders no cursor either`() {
        val storage = InMemoryDatasetStorage()
        val rows = listOf(WowJson.mapper.createObjectNode().put("id", "a").put("tenant_id", "t1").put("value", 1))
        val dataset = runBlocking {
            QueryDataset.of(DatasetName.of("memory", "cursor-kinds")) {
                tenant("tenant_id")
                identity("id")
                storage(storage.put("cursor-kinds", rows))
                field("tenant_id") { types(QueryValueType.STRING) }
                field("id") { types(QueryValueType.STRING) }
                field("value") { types(QueryValueType.STRING, QueryValueType.INTEGER) }
            }
        }
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val datasetSchema = runBlocking { catalog.schema(QueryModelRef.Dataset(dataset.name)) }
        capabilities(datasetSchema, "value").assert()
            .contains(QueryCapability.SORT).doesNotContain(QueryCapability.CURSOR_SORT)
        capabilities(datasetSchema, "id").assert().contains(QueryCapability.CURSOR_SORT)
    }
}
