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

import com.mongodb.client.model.Filters
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.snapshot.MongoSnapshotReads
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.bson.Document
import org.bson.conversions.Bson
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * The snapshot document `MongoSnapshotStore` writes, as the query side reads it: each system
 * field of a snapshot record is a top-level field under its stored name ([PHYSICAL]), the state is the document
 * `state`, the access attributes the document `access`, the operators the documents `{id, tenant_id, acted_elsewhere}`
 * or null, and the schedules the
 * document of each rule by its key, `{type, ...}`. `_id` is the store's own and never part of a record.
 */
internal object MongoSnapshotDocuments : MongoQueryDocuments {
    /** The document's own key, which no query reads. */
    const val ID = "_id"

    /** The stored name of each top-level field of a snapshot record, in the record's order. */
    val PHYSICAL: Map<String, String> = linkedMapOf(
        SnapshotFields.TENANT_ID to "tenant_id",
        SnapshotFields.AGGREGATE_ID to "aggregate_id",
        SnapshotFields.VERSION to "version",
        SnapshotFields.OWNER_ID to "owner_id",
        SnapshotFields.SPACE_ID to "space_id",
        SnapshotFields.DELETED to "deleted",
        SnapshotFields.ACCESS to "access",
        SnapshotFields.FIRST_EVENT_TIME to "first_event_time",
        SnapshotFields.LAST_EVENT_TIME to "last_event_time",
        SnapshotFields.OPERATOR to "operator",
        SnapshotFields.FIRST_OPERATOR to "first_operator",
        SnapshotFields.SCHEDULES to "schedules",
        SnapshotFields.STATE to "state",
    )

    /** The record field of each stored top-level field. */
    val LOGICAL: Map<String, String> = PHYSICAL.entries.associate { (logical, physical) -> physical to logical }

    const val TENANT_ID = "tenant_id"
    const val AGGREGATE_ID = "aggregate_id"
    const val DELETED = "deleted"

    private val nodes: JsonNodeFactory = JsonNodeFactory.instance

    /** The key of a snapshot, its `_id`: the tenant, then the aggregate ID. */
    override val tieBreakers: List<String> = listOf(ID)

    /**
     * The `_id`, `{tenant, aggregate}`, and the scope indexes a snapshot collection is made with
     * ([MongoSnapshotStore.SCOPE_INDEXES], each led by the tenant and ended by `_id`, the [tieBreakers]).
     */
    override val indexLeads: Set<String> = setOf(TENANT_ID, AGGREGATE_ID) + MongoSnapshotStore.SCOPE_INDEXES.values

    /** [tenantId]'s snapshots, one range of their `_id`, which the default order then reads in index order. */
    override fun keysOf(tenantId: String): Bson = MongoSnapshotReads.tenantKeys(tenantId)

    /**
     * [tenantId]'s snapshots of [aggregateIds] as `_id` point lookups (`eq` for one, `$in` for several), so
     * `AggregateIdFilter` and `AggregateIdsFilter` seek straight to `_id` with or without a declared index.
     */
    override fun keysOf(tenantId: String, aggregateIds: Collection<String>): Bson? {
        val distinct = aggregateIds.distinct()
        if (distinct.isEmpty()) return null
        return distinct.singleOrNull()?.let { Filters.eq(ID, MongoSnapshotStore.keyOf(tenantId, it)) }
            ?: Filters.`in`(ID, distinct.map { MongoSnapshotStore.keyOf(tenantId, it) })
    }

    /**
     * [sort] read in the order of the `_id` index, `{t, a}`, which orders by the tenant, then the aggregate ID. Without
     * it every page would sort the tenant's documents in memory. A position value of either field that is not a string
     * is an invalid cursor.
     */
    override fun keyed(sort: List<Sort>, pinnedTenant: String?): MongoKeyedSort =
        if (pinnedTenant == null) keyedAcrossTenants(sort) else keyedWithin(pinnedTenant, sort)

    private fun isAcrossTenantTail(sort: List<Sort>): Boolean {
        val tenant = sort.getOrNull(sort.size - 2)
        val aggregate = sort.lastOrNull()
        return tenant?.field?.path == TENANT_ID && aggregate?.field?.path == AGGREGATE_ID &&
            tenant.direction == aggregate.direction
    }

    /**
     * Across tenants only a sort that ends with the tenant and the aggregate ID, in one direction, is `_id`'s order:
     * those two fields are `_id` in that direction, and their position values the key they make.
     */
    private fun keyedAcrossTenants(sort: List<Sort>): MongoKeyedSort {
        if (!isAcrossTenantTail(sort)) return MongoKeyedSort(sort) { it }
        return MongoKeyedSort(sort.dropLast(2) + Sort(QueryField(ID), sort.last().direction)) { values ->
            val (tenantId, aggregateId) = values.takeLast(2)
            // A position of another query or a damaged one holds something else there: a caller's bad cursor.
            if (tenantId !is String || aggregateId !is String) throw QueryViolation.InvalidCursor.rejection()
            values.dropLast(2) + MongoSnapshotStore.keyOf(tenantId, aggregateId)
        }
    }

    /**
     * Within [tenantId] the tenant is a constant that orders nothing, so it leaves [sort], and the aggregate ID,
     * wherever it stands, orders as `_id` does — matching `_id_`, single-field declared indexes ending in `_id`
     * (including view-engine `[field DESC, aggregateId DESC]` sorts, #9479), and declared indexes naming `aggregateId`
     * behind another key ([MongoQueryIndexes.plan]).
     *
     * `_id` is unique, so fields after it break no ties: they leave [MongoKeyedSort.sort], which the index then
     * gives, and stay in [MongoKeyedSort.afterSort], which so compares a position exactly even if one of them changed
     * between pages. A position of another tenant is compared by its own `_id` where [sort] ends with the tenant and
     * the aggregate ID in one direction, so a range outside [tenantId]'s keys scans nothing, and by [sort] otherwise.
     */
    private fun keyedWithin(tenantId: String, sort: List<Sort>): MongoKeyedSort {
        val tenant = sort.indexOfFirst { it.field.path == TENANT_ID }
        val aggregate = sort.indexOfFirst { it.field.path == AGGREGATE_ID }
        val identity = listOf(tenant, aggregate).filter { it >= 0 }
        val acrossTenantTail = isAcrossTenantTail(sort)

        // The keyset sort and its position values change alike, so they stay aligned.
        fun <T> List<T>.onKey(key: (T) -> T): List<T> =
            mapIndexed { index, item -> if (index == aggregate) key(item) else item }
                .filterIndexed { index, _ -> index != tenant }

        val afterSort = sort.onKey { it.copy(field = QueryField(ID)) }
        val idIndex = afterSort.indexOfFirst { it.field.path == ID }
        val orderSort = if (idIndex >= 0) afterSort.take(idIndex + 1) else afterSort
        return MongoKeyedSort(orderSort, afterSort) { values ->
            if (identity.any { values[it] !is String }) throw QueryViolation.InvalidCursor.rejection()
            when {
                tenant < 0 || values[tenant] == tenantId ->
                    values.onKey { MongoSnapshotStore.keyOf(tenantId, it as String) }
                acrossTenantTail ->
                    values.onKey { MongoSnapshotStore.keyOf(values[tenant] as String, it as String) }
                else -> null
            }
        }
    }

    private val LOGICAL_OPERATORS: Set<String> = setOf(SnapshotFields.OPERATOR, SnapshotFields.FIRST_OPERATOR)
    private val PHYSICAL_OPERATORS: Set<String> = setOf(MongoSnapshotStore.OPERATOR, MongoSnapshotStore.FIRST_OPERATOR)

    /** [path], a logical path of the snapshot model, where the document stores it: its root and operator fields renamed. */
    override fun physical(path: QueryPathTemplate): QueryPathTemplate =
        renamePath(path, PHYSICAL, LOGICAL_OPERATORS, MongoOperators.PHYSICAL)

    /** [path], a path of the document, as the logical path it stores. */
    override fun logical(path: QueryPathTemplate): QueryPathTemplate =
        renamePath(path, LOGICAL, PHYSICAL_OPERATORS, MongoOperators.LOGICAL)

    /**
     * The snapshot record of [document], the shape of `SnapshotRecord.toQueryRecord()`: each record field the
     * document holds, in the record's order, its values as JSON (a decimal exactly). A field a native
     * projection left out is absent.
     */
    override fun record(document: Document): ObjectNode = nodes.objectNode().apply {
        PHYSICAL.forEach { (logical, physical) ->
            if (!document.containsKey(physical)) return@forEach
            when (logical) {
                SnapshotFields.OPERATOR, SnapshotFields.FIRST_OPERATOR ->
                    set(logical, MongoOperators.record(document.get(physical, Document::class.java)))
                else -> set(logical, ExactBson.node(document[physical]))
            }
        }
    }

    /**
     * [path], a physical path admission resolved, checked before it reaches a MongoDB document: every segment is
     * non-empty, holds no NUL and does not start with `$`, so no path can name an operator (`$where`, `$function`)
     * or address anything but a field. The query protocol's field pattern already rules these out; this is the
     * backend's own guard.
     */
    fun checked(path: String): String {
        val valid = path.isNotEmpty() && path.split('.').all { segment ->
            segment.isNotEmpty() && !segment.startsWith('$') && '\u0000' !in segment
        }
        if (!valid) throw QueryExecutionException("A field path MongoDB cannot address reached the backend.")
        return path
    }
}

/**
 * How a query backend reads one kind of MongoDB document as the records of a query model: a snapshot
 * ([MongoSnapshotDocuments]) or a stream of the log ([MongoEventDocuments]).
 */
internal interface MongoQueryDocuments {
    /**
     * Storage-specific stored fields that end a list's or an offset page's sort in place of the admitted model's
     * [me.ahoo.wow.query.admission.AdmittedQuery.tieBreakers] (such as a snapshot's composite `_id`), or `null` to
     * use [me.ahoo.wow.query.admission.AdmittedQuery.tieBreakers] directly.
     */
    val tieBreakers: List<String>? get() = null

    /**
     * The condition the collection's documents of this kind meet, which every query adds to its filter: null when
     * every document of the collection is one (a log collection also holds placeholders).
     */
    val scope: Bson? get() = null

    /**
     * The documents of [tenantId] as a condition on their key, which a query of one tenant adds so its tie-breakers
     * are read from the key's index; null when the key is not the tenant's.
     */
    fun keysOf(tenantId: String): Bson? = null

    /**
     * The documents of [tenantId]'s aggregates [aggregateIds] as a condition on what leads their key's index, which a
     * query pinned to them adds; null when nothing more than their fields leads it.
     */
    fun keysOf(tenantId: String, aggregateIds: Collection<String>): Bson? = null

    /** The stored fields no record reads, which a native projection that keeps the rest leaves out. */
    val unread: List<String> get() = emptyList()

    /**
     * The stored fields the collection's own indexes lead with, after the tenant or as the tenant: a query is scoped to
     * its tenant, so a sort by one of them reads in an index's order. None by default.
     */
    val indexLeads: Set<String> get() = emptySet()

    /** [path], a logical path of the model, where the document stores it. */
    fun physical(path: QueryPathTemplate): QueryPathTemplate

    /** [path], a path of the document, as the logical path it stores. */
    fun logical(path: QueryPathTemplate): QueryPathTemplate

    /** The record of [document]; a field a native projection left out is absent. */
    fun record(document: Document): ObjectNode

    /**
     * [sort], a query's physical sort, as MongoDB reads it best, the query's documents all [pinnedTenant]'s when it is
     * not null: by default as it is.
     */
    fun keyed(sort: List<Sort>, pinnedTenant: String? = null): MongoKeyedSort = MongoKeyedSort(sort) { it }
}

/**
 * A query's sort as MongoDB sorts by it ([sort]), the keyset sort its position values align to ([afterSort], which may
 * retain fields after a unique `_id` so keyset predicates remain exact), and the position values of a cursor's own
 * sort as [afterSort]'s ([values]): null for a position [afterSort] cannot compare, which the cursor's own sort then
 * does.
 */
internal class MongoKeyedSort(
    val sort: List<Sort>,
    val afterSort: List<Sort> = sort,
    val values: (List<Any?>) -> List<Any?>?,
)

/** [filter] within [scope], when there is one. */
internal fun scoped(filter: Bson, scope: Bson?): Bson = scope?.let { Filters.and(it, filter) } ?: filter

/**
 * [path] with its first segment renamed as [names] says, when it names one, and its second segment renamed as
 * [operatorFields] says when its root is one of [operators].
 */
internal fun renamePath(
    path: QueryPathTemplate,
    names: Map<String, String>,
    operators: Set<String>,
    operatorFields: Map<String, String>,
): QueryPathTemplate {
    val root = path.segments.firstOrNull() as? QueryPathSegment.Property ?: return path
    val renamedRoot = names[root.name] ?: root.name
    val second = path.segments.getOrNull(1) as? QueryPathSegment.Property
    val renamedSecond = if (root.name in operators && second != null) operatorFields[second.name] else null
    if (renamedRoot == root.name && (renamedSecond == null || renamedSecond == second?.name)) return path
    return QueryPathTemplate(
        buildList(path.segments.size) {
            add(QueryPathSegment.Property(renamedRoot))
            if (renamedSecond != null) {
                add(QueryPathSegment.Property(renamedSecond))
                addAll(path.segments.drop(2))
            } else {
                addAll(path.segments.drop(1))
            }
        },
    )
}
