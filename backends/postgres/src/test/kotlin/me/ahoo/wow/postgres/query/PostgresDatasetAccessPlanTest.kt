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

package me.ahoo.wow.postgres.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NULLABLE
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.ExpiringSingleFlight
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

class PostgresDatasetAccessPlanTest {
    private val orderType = AggregateType("shop", "order")
    private val customerType = AggregateType("crm", "customer")
    private val storeType = AggregateType("org", "store")
    private val baseTable = PostgresDatasetTable(
        schema = "bi",
        name = "ds_orders",
        columns = listOf(
            PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
            PostgresDatasetColumn("order_id", "text", NOT_NULL),
            PostgresDatasetColumn("amount", "numeric", NOT_NULL),
            PostgresDatasetColumn("store_name", "text", NULLABLE),
        ),
    )

    private fun dataset(vararg sources: QueryDatasetAccessSource): QueryDataset =
        QueryDataset.of(DatasetName.of("bi", "orders")) {
            tenant("tenant_id")
            identity("order_id")
            storage(WowJson.mapper.createObjectNode().put("table", "bi.ds_orders"))
            sources.forEach(::accessSource)
            field("tenant_id") { types(QueryValueType.STRING) }
            field("order_id") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.DECIMAL) }
            field("store_name") {
                types(QueryValueType.STRING)
                nullable(true)
            }
        }

    private fun schemaOf(dataset: QueryDataset, table: PostgresDatasetTable = baseTable): QueryModelSchema {
        val adapter = PostgresDatasetSchemaAdapter(dataset, ExpiringSingleFlight(Duration.ZERO) { table })
        val compiler = QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset)))
        return runBlocking {
            compiler.compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), adapter).schema()
        }
    }

    @Test
    fun `PostgreSQL resolves plain and REFERENCE_ONLY datasets with datasetSources NONE`() {
        val plainSchema = schemaOf(dataset())
        plainSchema.storage.datasetSources.assert().isEqualTo(SupportMode.NONE)
        plainSchema.storage.datasetAccess.assert().isEqualTo(SupportMode.NONE)

        val refOnly = dataset(
            QueryDatasetAccessSource.of(
                alias = "s",
                aggregate = storeType,
                role = DatasetAccessSourceRole.LEFT,
                mode = DatasetJoinAccessMode.REFERENCE_ONLY,
                allowUnmatched = true,
                dependentColumns = setOf("store_name"),
            ),
        )
        val refSchema = schemaOf(refOnly)
        refSchema.storage.datasetSources.assert().isEqualTo(SupportMode.NONE)
        refSchema.storage.datasetAccess.assert().isEqualTo(SupportMode.NONE)
    }

    @Test
    fun `PostgreSQL refuses datasets declaring governed RESTRICT or MASK_COLUMNS sources at schema resolution`() {
        val restrict = dataset(
            QueryDatasetAccessSource.of(
                alias = "o",
                aggregate = orderType,
                role = DatasetAccessSourceRole.PRIMARY,
                mode = DatasetJoinAccessMode.RESTRICT,
                allowUnmatched = false,
                accessColumnPrefix = "__access_o_",
                rawAccessColumn = "__access_o__raw",
            ),
        )
        assertThrows<QuerySchemaValidationException> {
            schemaOf(restrict)
        }.message.assert().contains("governed sources [o]").contains("PostgreSQL does not read")

        val mask = dataset(
            QueryDatasetAccessSource.of(
                alias = "c",
                aggregate = customerType,
                role = DatasetAccessSourceRole.LEFT,
                mode = DatasetJoinAccessMode.MASK_COLUMNS,
                allowUnmatched = true,
                accessColumnPrefix = "__access_c_",
                rawAccessColumn = "__access_c__raw",
                dependentColumns = setOf("store_name"),
            ),
        )
        assertThrows<QuerySchemaValidationException> {
            schemaOf(mask)
        }.message.assert().contains("governed sources [c]").contains("PostgreSQL does not read")
    }

    @Test
    fun `plain table never fences while ordinary view fences raising numeric guards with explicit column projection`() {
        val ds = dataset()
        val schema = schemaOf(ds)
        val admitted = QueryAdmission.Trusted.list(
            ListQuery(
                AndFilter(
                    listOf(
                        EqualFilter(QueryField("order_id"), "o1"),
                        LessThanFilter(QueryField("amount"), 100.0),
                    ),
                ),
            ),
            schema,
        )

        val tableParams = SqlParameters()
        val tablePlan = PostgresDatasetAccessPlan.of(ds, admitted, baseTable, tableParams)
        tablePlan.fromSource.assert().isEqualTo("\"bi\".\"ds_orders\"")
        tablePlan.where.assert().contains("(\"amount\") - (\"amount\") = 'NaN'::numeric")
        tablePlan.where.count { it == '?' }.assert().isEqualTo(tableParams.statement("").parameters.size)

        val view =
            PostgresDatasetTable(baseTable.schema, baseTable.name, baseTable.columns.values.toList(), isView = true)
        val viewParams = SqlParameters()
        val viewPlan = PostgresDatasetAccessPlan.of(ds, admitted, view, viewParams)
        viewPlan.fromSource.assert()
            .contains("SELECT \"tenant_id\", \"order_id\", \"amount\", \"store_name\" FROM \"bi\".\"ds_orders\" WHERE ")
            .contains("OFFSET 0) AS _wow_view")
            .doesNotContain("SELECT *")
        viewPlan.where.assert()
            .doesNotContain("\"order_id\"")
            .contains("(_wow_view.\"amount\") - (_wow_view.\"amount\") = 'NaN'::numeric")
        (viewPlan.fromSource + viewPlan.where).count { it == '?' }
            .assert().isEqualTo(viewParams.statement("").parameters.size)
    }

    @Test
    @Suppress("LongMethod")
    fun `ordinary view fence pushes system and boolean field filters inside while keeping expression conjuncts outside`() {
        val scopedTable = PostgresDatasetTable(
            schema = "bi",
            name = "ds_scoped",
            columns = listOf(
                PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
                PostgresDatasetColumn("owner_id", "text", NOT_NULL),
                PostgresDatasetColumn("space_id", "text", NOT_NULL),
                PostgresDatasetColumn("order_id", "text", NOT_NULL),
                PostgresDatasetColumn("qty", "int4", NOT_NULL),
                PostgresDatasetColumn("amount", "numeric", NOT_NULL),
            ),
            isView = true,
        )
        val scopedDs = QueryDataset.of(DatasetName.of("bi", "scoped")) {
            tenant("tenant_id")
            owner("owner_id")
            space("space_id")
            identity("order_id")
            storage(WowJson.mapper.createObjectNode().put("table", "bi.ds_scoped"))
            field("tenant_id") { types(QueryValueType.STRING) }
            field("owner_id") { types(QueryValueType.STRING) }
            field("space_id") { types(QueryValueType.STRING) }
            field("order_id") { types(QueryValueType.STRING) }
            field("qty") { types(QueryValueType.INTEGER) }
            field("amount") { types(QueryValueType.DECIMAL) }
        }
        val schema = schemaOf(scopedDs, scopedTable)
        val expr = ExpressionFilter(
            AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(QueryField("qty")),
                AggregationExpression.Constant(2.0),
            ),
            ComparisonOperator.GT,
            0.0,
        )
        val filter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                OwnerIdFilter("u1"),
                SpaceIdFilter("s1"),
                IdFilter("o1"),
                IdsFilter(listOf("o1", "o2")),
                OrFilter(listOf(EqualFilter(QueryField("qty"), 1), EqualFilter(QueryField("qty"), 2))),
                NorFilter(listOf(EqualFilter(QueryField("qty"), 3))),
                OrFilter(
                    listOf(
                        EqualFilter(QueryField("qty"), 4),
                        AndFilter(listOf(EqualFilter(QueryField("qty"), 5), expr)),
                    ),
                ),
                NorFilter(listOf(AndFilter(listOf(EqualFilter(QueryField("qty"), 6))), expr)),
                LessThanFilter(QueryField("amount"), 100.0),
            ),
        )
        val admitted = QueryAdmission.Trusted.list(ListQuery(filter), schema)
        val params = SqlParameters()
        val plan = PostgresDatasetAccessPlan.of(scopedDs, admitted, scopedTable, params)
        plan.fromSource.assert()
            .contains("\"tenant_id\"")
            .contains("\"owner_id\"")
            .contains("\"space_id\"")
            .contains("OFFSET 0) AS _wow_view")
            .doesNotContain(" * ")
        plan.where.assert()
            .contains(" * ")
            .contains("(_wow_view.\"amount\") - (_wow_view.\"amount\") = 'NaN'::numeric")
        (plan.fromSource + plan.where).count { it == '?' }
            .assert().isEqualTo(params.statement("").parameters.size)
    }
}
