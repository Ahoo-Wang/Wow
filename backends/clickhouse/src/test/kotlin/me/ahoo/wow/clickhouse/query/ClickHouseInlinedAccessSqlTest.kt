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
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.concurrent.CompletableFuture

/**
 * Verifies ClickHouse SQL compilation for wide-table views with inlined `__access_*` hidden columns,
 * single-aggregate `_state_flat` direct pushdown (eliminating outer semi-joins), and all `JoinAccessMode` modes.
 */
class ClickHouseInlinedAccessSqlTest {
    private val orderType = AggregateType("shop", "order")
    private val customerType = AggregateType("crm", "customer")
    private val storeType = AggregateType("org", "store")

    private val wideTable = ClickHouseTable(
        database = "wow_datasets",
        name = "ds_bi_orders_v1",
        engine = "View",
        columns = listOf(
            ClickHouseColumn("tenant_id", "String"),
            ClickHouseColumn("order_id", "String"),
            ClickHouseColumn("amount", "Int64"),
            ClickHouseColumn("vip_level", "Nullable(String)"),
            ClickHouseColumn("tags", "Array(String)"),
            ClickHouseColumn("store_name", "Nullable(String)"),
            ClickHouseColumn("__access_o__raw", "String"),
            ClickHouseColumn("__access_o_department", "Nullable(String)"),
            ClickHouseColumn("__access_c__raw", "Nullable(String)"),
            ClickHouseColumn("__access_c_region", "Nullable(String)"),
        ),
    )

    private val stateFlatTable = ClickHouseTable(
        database = "wow",
        name = "shop__order__state_flat",
        engine = "View",
        columns = listOf(
            ClickHouseColumn("tenant_id", "String"),
            ClickHouseColumn("aggregate_id", "String"),
            ClickHouseColumn("amount", "Int64"),
            ClickHouseColumn("access", "String"),
            ClickHouseColumn("access_owner", "Nullable(String)"),
            ClickHouseColumn("access_space", "Nullable(String)"),
            ClickHouseColumn("access_department", "Nullable(String)"),
        ),
    )

    private fun wideDataset(vararg sources: QueryDatasetAccessSource): QueryDataset =
        QueryDataset.of(AggregateType("bi", "orders")) {
            tenant("tenant_id")
            identity("order_id")
            storage(WowJson.mapper.createObjectNode().put("table", "wow_datasets.ds_bi_orders_v1"))
            sources.forEach(::accessSource)
            field("tenant_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("order_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("amount") {
                types(QueryValueType.INTEGER)
                nullable(false)
            }
            field("vip_level") {
                types(QueryValueType.STRING)
                nullable(true)
            }
            field("tags") {
                items { types(QueryValueType.STRING) }
            }
            field("store_name") {
                types(QueryValueType.STRING)
                nullable(true)
            }
        }

    private fun admitList(
        dataset: QueryDataset,
        schema: QueryModelSchema,
        policyFilter: FilterExpression,
        callerFilter: FilterExpression = MatchAllFilter,
    ): AdmittedQuery<ListQuery> = admitDatasetList(dataset, schema, policyFilter, callerFilter)

    private fun admitAggregate(
        dataset: QueryDataset,
        schema: QueryModelSchema,
        policyFilter: FilterExpression,
        query: AggregationQuery,
    ): AdmittedQuery<AggregationQuery> = admitDatasetAggregate(dataset, schema, policyFilter, query)

    @Test
    fun `single-aggregate _state_flat pushes predicate directly onto access columns without semi-join`() {
        val dataset = QueryDataset.of(AggregateType("bi", "order_flat")) {
            tenant("tenant_id")
            identity("aggregate_id")
            access("shop.order", "aggregate_id")
            storage(WowJson.mapper.createObjectNode().put("table", "wow.shop__order__state_flat"))
            field("tenant_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("aggregate_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("amount") {
                types(QueryValueType.INTEGER)
                nullable(false)
            }
        }
        val schema = schemaOf(dataset, stateFlatTable)
        val admitted = admitList(
            dataset = dataset,
            schema = schema,
            policyFilter = AndFilter(
                listOf(
                    TenantIdFilter("t1"),
                    DatasetAccess.restriction(EqualFilter(QueryField("department"), "sales")),
                ),
            ),
        )
        val backingStateTable = ClickHouseTable(
            database = "wow",
            name = "shop__order__state",
            engine = "ReplacingMergeTree",
            columns = stateFlatTable.columns.values.map { it.column },
        )
        val access = ClickHouseDatasetAccess(
            dataset = dataset,
            database = "wow",
            state = ClickHouseTableMetadata(Duration.ofMinutes(1)) { backingStateTable },
            storage = ClickHouseDatasetStorage.of(dataset, "wow"),
        )
        runBlocking { access.load() }
        val sql = ClickHouseFilterCompiler(admitted, stateFlatTable, SqlParameters(), access)
            .compile(admitted.query.filter)
        sql.assert()
            .contains("`access` != ''")
            .contains("`access_department` IN ({p")
            .doesNotContain("IN (SELECT")
            .doesNotContain("__state FINAL")
    }

    @Test
    fun `wide-table INNER JOIN pushes both source predicates directly onto hidden access columns without semi-join`() {
        val dataset = wideDataset(
            QueryDatasetAccessSource.of(
                alias = "o",
                aggregate = orderType,
                role = DatasetAccessSourceRole.PRIMARY,
                mode = DatasetJoinAccessMode.RESTRICT,
                allowUnmatched = false,
                accessColumnPrefix = "__access_o_",
                rawAccessColumn = "__access_o__raw",
                dependentColumns = setOf("order_id", "amount"),
            ),
            QueryDatasetAccessSource.of(
                alias = "c",
                aggregate = customerType,
                role = DatasetAccessSourceRole.INNER,
                mode = DatasetJoinAccessMode.RESTRICT,
                allowUnmatched = false,
                accessColumnPrefix = "__access_c_",
                rawAccessColumn = "__access_c__raw",
                dependentColumns = setOf("vip_level", "tags"),
            ),
        )
        val schema = schemaOf(dataset, wideTable)
        val filter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                DatasetAccess.sourceRestriction("o", EqualFilter(QueryField("department"), "sales")),
                DatasetAccess.sourceRestriction("c", EqualFilter(QueryField("region"), "east")),
            ),
        )
        val admitted = admitList(dataset, schema, policyFilter = filter)
        val params = SqlParameters()
        val plan = ClickHouseAccessPlan.of(dataset, admitted, wideTable, wideTable.qualifiedName, params, null)
        plan.hasMaskedColumns.assert().isFalse()
        plan.fromSource.assert().isEqualTo(wideTable.qualifiedName)
        plan.where.assert()
            .contains("`__access_o__raw` != ''")
            .contains("`__access_o_department` IN (")
            .contains("`__access_c__raw`")
            .contains("`__access_c_region` IN (")
            .doesNotContain("IN (SELECT")
    }

    private fun leftMaskWideDataset() = wideDataset(
        QueryDatasetAccessSource.of(
            "o",
            orderType,
            DatasetAccessSourceRole.PRIMARY,
            DatasetJoinAccessMode.RESTRICT,
            false,
            "__access_o_",
            "__access_o__raw",
            setOf("order_id", "amount"),
        ),
        QueryDatasetAccessSource.of(
            "c",
            customerType,
            DatasetAccessSourceRole.LEFT,
            DatasetJoinAccessMode.MASK_COLUMNS,
            true,
            "__access_c_",
            "__access_c__raw",
            setOf("vip_level", "tags"),
        ),
        QueryDatasetAccessSource.of(
            "s",
            storeType,
            DatasetAccessSourceRole.LEFT,
            DatasetJoinAccessMode.REFERENCE_ONLY,
            true,
            dependentColumns = setOf("store_name"),
        ),
    )

    @Test
    fun `wide-table LEFT JOIN MASK_COLUMNS wraps right columns and preserves main-table WHERE`() {
        val dataset = leftMaskWideDataset()
        val policyFilter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                DatasetAccess.sourceRestriction("o", EqualFilter(QueryField("department"), "sales")),
                DatasetAccess.sourceRestriction("c", InFilter(QueryField("region"), listOf("east"))),
            ),
        )
        val admitted = admitAggregate(
            dataset = dataset,
            schema = schemaOf(dataset, wideTable),
            policyFilter = policyFilter,
            query = AggregationQuery(
                filter = EqualFilter(QueryField("vip_level"), "S"),
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("amount")),
                        "gmv",
                    ),
                ),
            ),
        )
        val stmt = ClickHouseAggregationCompiler(admitted, wideTable, wideTable.qualifiedName, dataset = dataset)
            .compile(GroupWindow.All)
        stmt.sql.assert()
            .contains("`__access_o_department` IN (")
            .contains(
                "WITH ifNull((isNotNull(`__access_c__raw`) AND `__access_c__raw` != '' " +
                    "AND (`__access_c_region` IN (",
            )
            .contains("AS `_wow_g_0`")
            .contains("if(`_wow_g_0`, `vip_level`, NULL) AS `vip_level`")
            .contains("if(`_wow_g_0`, `tags`, emptyArrayString()) AS `tags`")
            .contains("`vip_level` = ")
            .doesNotContain("IN (SELECT")
        // Guard expression is computed once in WITH, never duplicated across the 2 masked columns.
        Regex("`__access_c_region` IN").findAll(stmt.sql).count().assert().isEqualTo(1)
    }

    @Test
    fun `wide-table LEFT JOIN RESTRICT supports allowUnmatched true and false`() {
        fun compileRestrict(allowUnmatched: Boolean, rightPredicate: FilterExpression): String {
            val dataset = wideDataset(
                QueryDatasetAccessSource.of(
                    alias = "c",
                    aggregate = customerType,
                    role = DatasetAccessSourceRole.LEFT,
                    mode = DatasetJoinAccessMode.RESTRICT,
                    allowUnmatched = allowUnmatched,
                    accessColumnPrefix = "__access_c_",
                    rawAccessColumn = "__access_c__raw",
                    dependentColumns = setOf("vip_level"),
                ),
            )
            val schema = schemaOf(dataset, wideTable)
            val admitted = admitList(
                dataset = dataset,
                schema = schema,
                policyFilter = DatasetAccess.sourceRestriction("c", rightPredicate),
            )
            val plan = ClickHouseAccessPlan.of(
                dataset,
                admitted,
                wideTable,
                wideTable.qualifiedName,
                SqlParameters(),
                null
            )
            return plan.where
        }

        // allowUnmatched = true -> isNull(__access_c__raw) OR (__access_c__raw != '' AND pred)
        compileRestrict(true, EqualFilter(QueryField("region"), "east")).assert()
            .contains("isNull(`__access_c__raw`) OR")
            .contains("`__access_c_region` IN (")
        // allowUnmatched = true with Denied right predicate still preserves unmatched rows.
        compileRestrict(true, MatchNoneFilter).assert().contains("isNull(`__access_c__raw`)")
        // allowUnmatched = false -> isNotNull(__access_c__raw) AND __access_c__raw != '' AND pred
        compileRestrict(false, EqualFilter(QueryField("region"), "east")).assert()
            .contains("isNotNull(`__access_c__raw`) AND `__access_c__raw` != ''")
            .doesNotContain("isNull(`__access_c__raw`) OR")
        compileRestrict(false, MatchAllFilter).assert().contains("isNotNull(`__access_c__raw`)")
        compileRestrict(false, MatchNoneFilter).assert().isEqualTo("0")

        // An access plan compiles only when every governed source has a grant.
        val restrictDataset = wideDataset(
            QueryDatasetAccessSource.of(
                alias = "c",
                aggregate = customerType,
                role = DatasetAccessSourceRole.LEFT,
                mode = DatasetJoinAccessMode.RESTRICT,
                allowUnmatched = false,
                accessColumnPrefix = "__access_c_",
                rawAccessColumn = "__access_c__raw",
                dependentColumns = setOf("vip_level"),
            ),
        )
        val noSourceGrant = admitList(
            dataset = restrictDataset,
            schema = schemaOf(restrictDataset, wideTable),
            policyFilter = MatchAllFilter,
        )
        assertThrows<me.ahoo.wow.query.error.QueryExecutionException> {
            ClickHouseAccessPlan.of(
                restrictDataset,
                noSourceGrant,
                wideTable,
                wideTable.qualifiedName,
                SqlParameters(),
                null,
            )
        }.message.assert().contains("Source [c] has no access decision.")

        // Explicit trusted admission grants every active source while enforcing LEFT + RESTRICT allowUnmatched = false.
        val trusted = me.ahoo.wow.query.admission.QueryAdmission.Trusted.list(
            ListQuery(MatchAllFilter),
            schemaOf(restrictDataset, wideTable),
        )
        ClickHouseAccessPlan.of(
            restrictDataset,
            trusted,
            wideTable,
            wideTable.qualifiedName,
            SqlParameters(),
            null,
        ).where.assert().contains("isNotNull(`__access_c__raw`)")
    }

    /** [wideTable] as a view gives it that rolls the source `c` up, its hidden columns replaced by the ones given. */
    private fun rolledUp(vararg hidden: Pair<String, String>) = ClickHouseTable(
        database = wideTable.database,
        name = wideTable.name,
        engine = wideTable.engine,
        columns = wideTable.columns.values.filterNot { it.name.startsWith("__access_c") }.map { it.column } +
            hidden.map { (name, type) -> ClickHouseColumn(name, type) },
    )

    private fun rolledUpPlan(
        table: ClickHouseTable,
        predicate: FilterExpression,
        mode: DatasetJoinAccessMode = DatasetJoinAccessMode.RESTRICT,
        allowUnmatched: Boolean = false,
    ): ClickHouseAccessPlan {
        val dataset = wideDataset(
            QueryDatasetAccessSource.of(
                alias = "c",
                aggregate = customerType,
                role = DatasetAccessSourceRole.LEFT,
                mode = mode,
                allowUnmatched = allowUnmatched,
                accessColumnPrefix = "__access_c_",
                rawAccessColumn = "__access_c__raw",
                dependentColumns = setOf("vip_level", "tags"),
            ),
        )
        val admitted = admitList(dataset, schemaOf(dataset, table), DatasetAccess.sourceRestriction("c", predicate))
        return ClickHouseAccessPlan.of(dataset, admitted, table, table.qualifiedName, SqlParameters(), null)
    }

    @Test
    fun `a rolled-up source's predicate is compiled once, of each access record as a whole`() {
        val table = rolledUp(
            "__access_o__raw" to "String",
            "__access_c__records" to
                "Array(Tuple(access String, access_region Nullable(String), access_teams Array(Int64)))",
        )
        val raw = "if(empty(`__access_c__records`), NULL, " +
            "if(has(tupleElement(`__access_c__records`, 'access'), ''), '', '1'))"
        val east = EqualFilter(QueryField("region"), "east")
        val rule = AndFilter(listOf(east, InFilter(QueryField("teams"), listOf(7L))))
        rolledUpPlan(table, rule).where.assert().isEqualTo(
            "(isNotNull($raw) AND $raw != '' AND " +
                "(arrayAll((`__access_c_access`, `__access_c_access_region`, `__access_c_access_teams`) -> " +
                "ifNull((`__access_c_access_region` IN ({p1:String}) " +
                "AND hasAny(`__access_c_access_teams`, [{p3:Int64}])), 0), " +
                "tupleElement(`__access_c__records`, 'access'), " +
                "tupleElement(`__access_c__records`, 'access_region'), " +
                "tupleElement(`__access_c__records`, 'access_teams'))))",
        )
        val masked = rolledUpPlan(table, east, DatasetJoinAccessMode.MASK_COLUMNS)
        masked.hasMaskedColumns.assert().isTrue()
        Regex("arrayAll").findAll(masked.fromSource).count().assert().isEqualTo(1)
        // An order without records is unmatched, though the array it holds is no NULL.
        rolledUpPlan(table, MatchNoneFilter, allowUnmatched = true).where.assert().isEqualTo("isNull($raw)")
        rolledUpPlan(table, MatchAllFilter).where.assert().isEqualTo("isNotNull($raw)")
        // An attribute no record holds is refused, as one a table has no column of is.
        assertThrows<QuerySchemaValidationException> {
            rolledUpPlan(table, EqualFilter(QueryField("level"), 1L))
        }.message.assert().contains("[level]")
    }

    @Test
    fun `a view that holds no access of a source is refused, whatever the predicate`() {
        listOf(
            rolledUp(),
            // Another source's records, records without names, and records that are no array.
            rolledUp("__access_x__records" to "Array(Tuple(access String))"),
            rolledUp("__access_c__records" to "Array(Tuple(String, Nullable(String)))"),
            rolledUp("__access_c__records" to "Tuple(access String)"),
        ).forEach { table ->
            listOf(MatchAllFilter, MatchNoneFilter, EqualFilter(QueryField("region"), "east")).forEach { predicate ->
                assertThrows<QuerySchemaValidationException> { rolledUpPlan(table, predicate) }
                    .message.assert().contains("[__access_c__raw]", "[c]")
            }
        }
    }

    @Test
    fun `declaring a field with reserved __access_ prefix is rejected by QueryDataset`() {
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(AggregateType("bi", "bad")) {
                tenant("tenant_id")
                field("tenant_id") { types(QueryValueType.STRING) }
                field("__access_o_department") { types(QueryValueType.STRING) }
            }
        }.message.assert().contains("__access_")
    }

    private fun nonNullMaskFixture(): Pair<ClickHouseTable, QueryDataset> {
        val table = ClickHouseTable(
            database = "bi",
            name = "ds_non_null",
            engine = "View",
            columns = listOf(
                ClickHouseColumn("tenant_id", "String"),
                ClickHouseColumn("order_id", "String"),
                ClickHouseColumn("amount", "Int64"),
                ClickHouseColumn("tier", "LowCardinality(String)"),
                ClickHouseColumn("city", "String"),
                ClickHouseColumn("__access_o__raw", "String"),
                ClickHouseColumn("__access_o_department", "Nullable(String)"),
                ClickHouseColumn("__access_c__raw", "Nullable(String)"),
                ClickHouseColumn("__access_c_region", "Nullable(String)"),
            ),
        )
        val dataset = QueryDataset.of(AggregateType("bi", "non_null_mask")) {
            tenant("tenant_id")
            identity("order_id")
            storage(WowJson.mapper.createObjectNode().put("table", "bi.ds_non_null"))
            accessSource(
                QueryDatasetAccessSource.of(
                    "o",
                    orderType,
                    DatasetAccessSourceRole.PRIMARY,
                    DatasetJoinAccessMode.RESTRICT,
                    false,
                    "__access_o_",
                    "__access_o__raw",
                    setOf("order_id", "amount"),
                ),
            )
            accessSource(
                QueryDatasetAccessSource.of(
                    "c",
                    customerType,
                    DatasetAccessSourceRole.LEFT,
                    DatasetJoinAccessMode.MASK_COLUMNS,
                    true,
                    "__access_c_",
                    "__access_c__raw",
                    setOf("tier", "city"),
                ),
            )
            field("tenant_id") { types(QueryValueType.STRING) }
            field("order_id") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.INTEGER) }
            field("tier") { types(QueryValueType.STRING) }
            field("city") { types(QueryValueType.STRING) }
        }
        return table to dataset
    }

    @Test
    fun `ClickHouseAccessPlan wraps LowCardinality and non-null masked columns and rejects missing hidden columns`() {
        val (nonNullTable, dataset) = nonNullMaskFixture()
        val schema = schemaOf(dataset, nonNullTable)
        val masked = admitList(
            dataset = dataset,
            schema = schema,
            policyFilter = AndFilter(
                listOf(
                    DatasetAccess.sourceRestriction("o", EqualFilter(QueryField("department"), "sales")),
                    DatasetAccess.sourceRestriction("o", EqualFilter(QueryField("department"), "ops")),
                    DatasetAccess.sourceRestriction("c", EqualFilter(QueryField("region"), "east")),
                ),
            ),
        )
        val plan = ClickHouseAccessPlan.of(
            dataset,
            masked,
            nonNullTable,
            nonNullTable.qualifiedName,
            SqlParameters(),
            null,
        )
        plan.hasMaskedColumns.assert().isTrue()
        plan.effectiveTable.column("tier").type.assert().isEqualTo("LowCardinality(Nullable(String))")
        plan.effectiveTable.column("city").type.assert().isEqualTo("Nullable(String)")

        val allowAll = admitList(
            dataset = dataset,
            schema = schema,
            policyFilter = AndFilter(
                listOf(
                    DatasetAccess.sourceRestriction("o", MatchAllFilter),
                    DatasetAccess.sourceRestriction("c", MatchAllFilter),
                ),
            ),
        )
        val unmaskedPlan = ClickHouseAccessPlan.of(
            dataset,
            allowAll,
            nonNullTable,
            nonNullTable.qualifiedName,
            SqlParameters(),
            null,
        )
        unmaskedPlan.hasMaskedColumns.assert().isFalse()
        unmaskedPlan.where.assert().isEqualTo("1")

        val brokenTable = ClickHouseTable(
            database = "bi",
            name = "ds_missing",
            engine = "View",
            columns = listOf(ClickHouseColumn("tenant_id", "String"), ClickHouseColumn("order_id", "String")),
        )
        assertThrows<RuntimeException> {
            ClickHouseAccessPlan.of(dataset, allowAll, brokenTable, brokenTable.qualifiedName, SqlParameters(), null)
        }.message.assert().contains("__access_c__raw")
    }

    @Test
    fun `AccessPredicates hasColumns verifies every supported filter operator`() {
        val allOperators = AndFilter(
            listOf(
                MatchAllFilter,
                MatchNoneFilter,
                EqualFilter(QueryField("department"), "sales"),
                InFilter(QueryField("department"), listOf("sales")),
                ContainsAllFilter(QueryField("department"), listOf("sales")),
                StartsWithFilter(QueryField("department"), "sa"),
                IsEmptyFilter(QueryField("department")),
                IsNullFilter(QueryField("department")),
                IsNotNullFilter(QueryField("department")),
                ExistsFilter(QueryField("department")),
                OrFilter(listOf(EqualFilter(QueryField("department"), "a"))),
                NorFilter(listOf(EqualFilter(QueryField("department"), "b"))),
            ),
        )
        AccessPredicates.hasColumns(allOperators, wideTable, "__access_o_").assert().isTrue()
        AccessPredicates.hasColumns(EqualFilter(QueryField("unknown_attr"), "x"), wideTable, "__access_o_")
            .assert().isFalse()
    }

    @Test
    fun `AccessPredicates handles Int operands, cross-type mismatches, unsupported operands, and ContainsAllFilter`() {
        val typedTable = ClickHouseTable(
            database = "bi",
            name = "ds_typed",
            engine = "View",
            columns = listOf(
                ClickHouseColumn("__access_o__raw", "String"),
                ClickHouseColumn("__access_o_department", "Nullable(String)"),
                ClickHouseColumn("__access_o_level", "Nullable(Int64)"),
                ClickHouseColumn("__access_o_active", "Nullable(Bool)"),
                ClickHouseColumn("__access_o_groups", "Array(String)"),
            ),
        )
        val predicates = AccessPredicates(SqlParameters(), typedTable, "__access_o_", "__access_o__raw")
        predicates.compile(EqualFilter(QueryField("level"), 3)).assert().contains("`__access_o_level` IN ({p")
        predicates.compile(EqualFilter(QueryField("level"), "not-a-number")).assert().isEqualTo("0")
        predicates.compile(EqualFilter(QueryField("active"), "yes")).assert().isEqualTo("0")
        assertThrows<QuerySchemaValidationException> {
            predicates.compile(EqualFilter(QueryField("department"), null))
        }.message.assert().contains("[null]")
        assertThrows<QuerySchemaValidationException> {
            predicates.compile(EqualFilter(QueryField("level"), 1.5))
        }.message.assert().contains("[Double]")
        predicates.compile(ContainsAllFilter(QueryField("groups"), listOf("g1", "g2"))).assert()
            .contains("hasAll(`__access_o_groups`")
        predicates.compile(ContainsAllFilter(QueryField("groups"), listOf(1L))).assert().isEqualTo("0")
        predicates.compile(ContainsAllFilter(QueryField("department"), listOf("sales"))).assert()
            .contains("`__access_o_department` = {p")
    }

    @Test
    fun `backend loads _state when inlined view or _state lacks the policy's access column`() {
        val fullState = ClickHouseTable(
            database = "wow",
            name = "shop__order__state",
            engine = "ReplacingMergeTree",
            columns = stateFlatTable.columns.values.map { it.column },
        )
        val staleColumns = stateFlatTable.columns.values
            .filterNot { it.name == "access_department" }
            .map { it.column }

        assertMissingAccessColumnFallback(
            storageJson = """{"table":"wow.shop__order__state_flat"}""",
            resolved = ClickHouseTable("wow", "shop__order__state_flat", "View", staleColumns),
            fullState = fullState,
            admit = { dataset, table, policy -> admitList(dataset, schemaOf(dataset, table), policy) },
        )
        assertMissingAccessColumnFallback(
            storageJson = """{"table":"wow.shop__order__state","deduplicate":"FINAL"}""",
            resolved = ClickHouseTable("wow", "shop__order__state", "ReplacingMergeTree", staleColumns),
            fullState = fullState,
            admit = { dataset, table, policy -> admitList(dataset, schemaOf(dataset, table), policy) },
        )
    }
}

private fun schemaOf(dataset: QueryDataset, table: ClickHouseTable): QueryModelSchema {
    val storage = ClickHouseDatasetStorage.of(dataset, "wow")
    val metadata = ClickHouseTableMetadata(Duration.ofMinutes(1)) { table }
    val adapter = ClickHouseQuerySchemaAdapter(dataset, storage, metadata)
    return ClickHouseQueryFixtures.schema(adapter, dataset)
}

private class CapturingBackend(override val aggregateType: AggregateType) : QueryBackend {
    override val cursorPositions: CursorPositionCodec = CursorPositionCodec.JSON
    var lastList: AdmittedQuery<ListQuery>? = null
    var lastAggregate: AdmittedQuery<AggregationQuery>? = null

    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> {
        lastList = query
        return emptyFlow()
    }

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
        error("unused")

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long = 0L

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> {
        lastAggregate = query
        return emptyFlow()
    }
}

private fun admitDatasetList(
    dataset: QueryDataset,
    schema: QueryModelSchema,
    policyFilter: FilterExpression,
    callerFilter: FilterExpression = MatchAllFilter,
): AdmittedQuery<ListQuery> = runBlocking {
    val backend = CapturingBackend(dataset.name)
    val gw = DefaultDatasetQueryGateway(
        dataset = dataset,
        backend = backend,
        schemaProvider = object : QueryModelSchemaProvider {
            override suspend fun schema(): QueryModelSchema = schema
        },
        policies = listOf(QueryPolicy { _, _ -> policyFilter }),
    )
    gw.list(ListQuery(callerFilter), QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1"))).toList()
    checkNotNull(backend.lastList)
}

private fun admitDatasetAggregate(
    dataset: QueryDataset,
    schema: QueryModelSchema,
    policyFilter: FilterExpression,
    query: AggregationQuery,
): AdmittedQuery<AggregationQuery> = runBlocking {
    val backend = CapturingBackend(dataset.name)
    val gw = DefaultDatasetQueryGateway(
        dataset = dataset,
        backend = backend,
        schemaProvider = object : QueryModelSchemaProvider {
            override suspend fun schema(): QueryModelSchema = schema
        },
        policies = listOf(QueryPolicy { _, _ -> policyFilter }),
    )
    gw.aggregate(query, QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1"))).toList()
    checkNotNull(backend.lastAggregate)
}

private fun assertMissingAccessColumnFallback(
    storageJson: String,
    resolved: ClickHouseTable,
    fullState: ClickHouseTable,
    admit: (QueryDataset, ClickHouseTable, FilterExpression) -> AdmittedQuery<ListQuery>,
) {
    val dataset = QueryDataset.of(AggregateType("bi", "order_missing_access_col")) {
        tenant("tenant_id")
        identity("aggregate_id")
        access("shop.order", "aggregate_id")
        storage(WowJson.mapper.readTree(storageJson) as ObjectNode)
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("aggregate_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("amount") {
            types(QueryValueType.INTEGER)
            nullable(false)
        }
    }
    val storage = ClickHouseDatasetStorage.of(dataset, "wow")
    val admitted = admit(
        dataset,
        resolved,
        AndFilter(
            listOf(
                TenantIdFilter("t1"),
                DatasetAccess.restriction(EqualFilter(QueryField("department"), "sales")),
            ),
        ),
    )
    val executedSql = mutableListOf<String>()
    val client = mockk<Client>()
    every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
        executedSql += firstArg<String>()
        val response = mockk<QueryResponse>(relaxed = true)
        every { response.inputStream } returns ByteArrayInputStream(ByteArray(0))
        CompletableFuture.completedFuture(response)
    }
    val access = ClickHouseDatasetAccess(
        dataset = dataset,
        database = "wow",
        state = ClickHouseTableMetadata(Duration.ofMinutes(1)) { fullState },
        storage = storage,
    )
    access.hasInlinedAccess(resolved).assert().isTrue()
    val backend = ClickHouseDatasetQueryBackend(
        dataset = dataset,
        storage = storage,
        executor = ClickHouseExecutor(client),
        metadata = ClickHouseTableMetadata(Duration.ofMinutes(1)) { resolved },
        access = access,
    )
    runBlocking { backend.stream(admitted).toList() }
    executedSql.single().assert()
        .contains("IN (SELECT tenant_id, aggregate_id FROM `wow`.`shop__order__state` FINAL")
        .contains("`access_department` IN ({p")
}
