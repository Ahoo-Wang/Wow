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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.RebuildingAware
import me.ahoo.wow.query.backend.RebuildingTracker
import me.ahoo.wow.query.dataset.DatasetFloatPlan
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.QueryModelRef
import tools.jackson.databind.node.ObjectNode

/**
 * The four query primitives over one dataset's table, compiled to parameterized SQL ([ClickHouseFilterCompiler],
 * [ClickHouseRecordCompiler], [ClickHouseAggregationCompiler]); a dataset that deduplicates reads `FINAL`. A dataset
 * bound to an aggregate reads an access policy's restriction on that aggregate's current access records, the Sink's
 * `_state` in the database the Sink writes to ([ClickHouseDatasetAccess]). Every statement runs under the
 * query's timeout as `max_execution_time`, and a count stops after `limit + 1` matches.
 *
 * A record carries the dataset's declared fields at its root, decimals exact and dates as ISO-8601
 * instants. A list and an offset page end their sort with the record's key, so ties page stably; a keyset page
 * orders by the cursor sort, whose fields are non-`Nullable` scalar columns (the only ones
 * granted cursor sort), and reads each row's position from extra columns: a date as epoch milliseconds, a decimal as
 * its exact text, anything else as its JSON value.
 */
internal class ClickHouseDatasetQueryBackend internal constructor(
    val dataset: QueryDataset,
    private val storage: ClickHouseDatasetStorage,
    private val executor: ClickHouseExecutor,
    private val relations: ClickHouseDatasetRelations,
    /** The current access records of the aggregate the dataset is bound to; null for a dataset bound to none. */
    private val access: ClickHouseDatasetAccess? = null,
    /** The furthest record an offset page may reach (`offset + limit`); `null` removes the storage bound. */
    private val maxOffsetWindow: Int? = ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
    /** Cold-start status shared with [ClickHouseQuerySchemaAdapter] for known Sink tables; null for other tables. */
    private val coldStart: ColdStartStatus? = null,
) : QueryBackend, RebuildingAware {
    override val ref: QueryModelRef = QueryModelRef.Dataset(dataset.name)
    override val cursorPositions: CursorPositionCodec = CursorPositionCodec.JSON
    private val fields: List<String> = dataset.declaration.fields.keys.map(QueryField<*>::path)

    override fun isRebuilding(): Boolean = coldStart?.rebuilding == true

    override suspend fun checkRebuilding(): Boolean {
        val status = coldStart ?: return false
        return try {
            relations.get()
            status.markPresent()
            false
        } catch (missing: ClickHouseTableMissingException) {
            if (!missing.matches(storage.database, storage.table)) throw missing.unavailable()
            status.checkMissing()
        }
    }

    /** The dataset's relation, or `null` when a provisional query finds the cold-start Sink table not created yet. */
    private suspend fun relationOrMissing(query: AdmittedQuery<*>): ClickHouseDatasetRelation? = try {
        relations.get().also {
            coldStart?.markPresent()
            query.markPresent()
        }
    } catch (missing: ClickHouseTableMissingException) {
        if (!query.provisional || !missing.matches(storage.database, storage.table)) throw missing.unavailable()
        if (coldStart?.checkMissing() == true) {
            query.markRebuilding()
            currentCoroutineContext()[RebuildingTracker]?.markRebuilding()
        }
        null
    }

    private fun emptyPage(window: PageWindow): BackendPage = when (window) {
        is PageWindow.Offset -> BackendPage(emptyList(), total = if (window.withTotal) 0L else null)
        is PageWindow.Keyset -> BackendPage(emptyList(), positions = emptyList())
    }

    private suspend inline fun <T> execute(
        relation: ClickHouseDatasetRelation,
        block: () -> T,
    ): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // 60 / 81 / 497 map to 409 unavailability.
        error: Exception,
    ) {
        throw relations.classify(error, relation)
    }

    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = flow {
        val relation = relationOrMissing(query) ?: return@flow
        val select = ClickHouseRecordCompiler(
            dataset,
            query,
            relation.table,
            source(relation.table),
            access,
            relation.access,
            fields,
        )
        emitAll(
            executor.rows(select.records(query.query.limit, 0), query.timeout)
                .catch { error -> throw relations.classify(error, relation) }
                .map(select::record),
        )
    }

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage {
        if (window is PageWindow.Offset) DatasetFloatPlan.requireOffsetWindow(window, maxOffsetWindow)
        val relation = relationOrMissing(query) ?: return emptyPage(window)
        val select = ClickHouseRecordCompiler(
            dataset,
            query,
            relation.table,
            source(relation.table),
            access,
            relation.access,
            fields,
        )
        return when (window) {
            is PageWindow.Offset -> offsetPage(query, window, relation, select)
            is PageWindow.Keyset -> {
                val statement = select.keyset(window)
                val rows = execute(relation) { executor.all(statement, query.timeout) }
                val positions = rows.map(select::position)
                BackendPage(rows.map(select::record), positions = positions)
            }
        }
    }

    /**
     * An offset page in a single scan when [PageWindow.Offset.withTotal] is set: `count() OVER ()` carries the total on
     * each returned row, avoiding a second table scan (and a second `FINAL` merge or access semi-join). An empty page
     * at offset 0 proves the total is 0 without a count query; only an empty page past a positive offset, or a zero
     * limit, falls back to [count].
     */
    private suspend fun offsetPage(
        query: AdmittedQuery<Queryable<*>>,
        window: PageWindow.Offset,
        relation: ClickHouseDatasetRelation,
        select: ClickHouseRecordCompiler,
    ): BackendPage {
        if (window.limit == 0) {
            val total = if (window.withTotal) count(query, query.query.filter, window.totalLimit, relation) else null
            return BackendPage(emptyList(), total)
        }
        val statement = select.records(window.limit, window.offset, window.withTotal)
        val rows = execute(relation) { executor.all(statement, query.timeout) }
        val total = if (!window.withTotal) {
            null
        } else {
            rows.firstOrNull()?.let(select::total) ?: if (window.offset == 0L) {
                0L
            } else {
                count(query, query.query.filter, window.totalLimit, relation)
            }
        }
        return BackendPage(rows.map(select::record), total)
    }

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long {
        val relation = relationOrMissing(query) ?: return 0L
        return count(query, query.query.filter, query.query.limit, relation)
    }

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> = flow {
        val relation = relationOrMissing(query) ?: return@flow
        val statement = ClickHouseAggregationCompiler(
            query,
            relation.table,
            source(relation.table),
            access,
            relation.access,
            dataset,
        ).compile(window)
        emitAll(
            executor.rows(statement, query.timeout)
                .catch { error -> throw relations.classify(error, relation) },
        )
    }

    /** The matches of [filter], counting no more than `limit + 1` of them when [limit] is set. */
    private suspend fun count(
        admitted: AdmittedQuery<*>,
        filter: FilterExpression,
        limit: Int?,
        relation: ClickHouseDatasetRelation,
    ): Long {
        val parameters = SqlParameters()
        val plan = ClickHouseAccessPlan.of(
            dataset,
            admitted,
            relation.table,
            source(relation.table),
            parameters,
            access,
            relation.access,
            filter,
        )
        val matches = "SELECT 1 FROM ${plan.fromSource} WHERE ${plan.where}"
        val sql = if (limit == null) {
            "SELECT count() AS total FROM ${plan.fromSource} WHERE ${plan.where}"
        } else {
            "SELECT count() AS total FROM ($matches LIMIT ${limit.toLong() + 1})"
        }
        val statement = parameters.statement(sql)
        val row = execute(relation) { executor.all(statement, admitted.timeout) }.single()
        return row.get("total").longValue()
    }

    private fun source(table: ClickHouseTable): String = when (storage.deduplicate) {
        ClickHouseDatasetStorage.Deduplicate.FINAL -> "${table.qualifiedName} FINAL"
        ClickHouseDatasetStorage.Deduplicate.NONE -> table.qualifiedName
    }

    override fun toString(): String = "ClickHouseDatasetQueryBackend(${dataset.name} on ${storage.database}.${storage.table})"
}
