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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseColumn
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
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.time.Duration

/**
 * Verifies ClickHouse SQL compilation for a bound `_state_flat` dataset combined with a `MASK_COLUMNS` access source:
 * an active mask disables direct pushdown onto unprojected `access_*` columns and falls back to the `_state FINAL`
 * semi-join, while an inactive mask keeps direct pushdown.
 */
class ClickHouseMaskedStateFlatSqlTest {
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

    private val dataset: QueryDataset = QueryDataset.of(DatasetName.of("bi", "order_flat_masked")) {
        tenant("tenant_id")
        identity("aggregate_id")
        access("shop.order", "aggregate_id")
        storage(WowJson.mapper.createObjectNode().put("table", "wow.shop__order__state_flat"))
        accessSource(
            QueryDatasetAccessSource.of(
                alias = "m",
                aggregate = AggregateType("crm", "customer"),
                role = DatasetAccessSourceRole.LEFT,
                mode = DatasetJoinAccessMode.MASK_COLUMNS,
                allowUnmatched = true,
                accessColumnPrefix = "access_",
                rawAccessColumn = "access",
                dependentColumns = setOf("amount"),
            ),
        )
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

    private fun planFor(
        access: ClickHouseDatasetAccess,
        accessState: StateRead,
        maskPredicate: FilterExpression,
    ): ClickHouseAccessPlan {
        val storage = ClickHouseDatasetStorage.of(dataset, "wow")
        val adapter = ClickHouseQuerySchemaAdapter(
            dataset,
            storage,
            ClickHouseQueryFixtures.relations(dataset, Duration.ofMinutes(1)) {
                ClickHouseDatasetRelation(stateFlatTable, access = accessState)
            },
        )
        val schema = ClickHouseQueryFixtures.schema(adapter, dataset)
        val policyFilter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                DatasetAccess.sourceRestriction("m", maskPredicate),
                DatasetAccess.restriction(EqualFilter(QueryField("department"), "sales")),
            ),
        )
        val admitted = admitList(schema, policyFilter)
        return ClickHouseAccessPlan.of(
            dataset,
            admitted,
            stateFlatTable,
            stateFlatTable.qualifiedName,
            SqlParameters(),
            access,
            accessState,
        )
    }

    private fun admitList(schema: QueryModelSchema, policyFilter: FilterExpression): AdmittedQuery<ListQuery> =
        runBlocking {
            var captured: AdmittedQuery<ListQuery>? = null
            val backend = object : QueryBackend {
                override val ref: QueryModelRef = QueryModelRef.Dataset(dataset.name)
                override val cursorPositions: CursorPositionCodec = CursorPositionCodec.JSON
                override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> {
                    captured = query
                    return emptyFlow()
                }
                override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
                    error("unused")
                override suspend fun count(query: AdmittedQuery<CountQuery>): Long = 0L
                override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> =
                    emptyFlow()
            }
            val gateway = DefaultDatasetQueryGateway(
                dataset = dataset,
                backend = backend,
                schemaProvider = object : QueryModelSchemaProvider {
                    override suspend fun schema(): QueryModelSchema = schema
                },
                policies = listOf(QueryPolicy { _, _ -> policyFilter }),
            )
            gateway.list(ListQuery(MatchAllFilter), QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1")))
                .toList()
            checkNotNull(captured)
        }

    @Test
    fun `bound _state_flat falls back to semi-join under active mask and keeps direct pushdown when unmasked`() {
        val backingStateTable = ClickHouseTable(
            database = "wow",
            name = "shop__order__state",
            engine = "ReplacingMergeTree",
            columns = stateFlatTable.columns.values.map { it.column },
        )
        val access = ClickHouseDatasetAccess(
            dataset = dataset,
            database = "wow",
            storage = ClickHouseDatasetStorage.of(dataset, "wow"),
        )
        val accessState = StateRead.Readable(backingStateTable)

        val maskedPlan = planFor(access, accessState, MatchNoneFilter)
        maskedPlan.hasMaskedColumns.assert().isTrue()
        maskedPlan.effectiveTable.columns.keys.assert().doesNotContain("access", "access_department")
        maskedPlan.fromSource.assert().contains("if(`_wow_g_0`, `amount`, NULL) AS `amount`")
        maskedPlan.where.assert()
            .contains("IN (SELECT tenant_id, aggregate_id FROM `wow`.`shop__order__state` FINAL")
            .doesNotContain("`access` != ''")

        val unmaskedPlan = planFor(access, accessState, MatchAllFilter)
        unmaskedPlan.hasMaskedColumns.assert().isFalse()
        unmaskedPlan.where.assert()
            .contains("`access` != ''")
            .contains("`access_department` IN ({p")
            .doesNotContain("IN (SELECT")
    }
}
