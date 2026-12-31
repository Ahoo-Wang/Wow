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

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.backend.RecordProjection
import me.ahoo.wow.query.backend.orderOf
import me.ahoo.wow.query.backend.parseInstant
import me.ahoo.wow.query.backend.toQueryRecord
import me.ahoo.wow.query.dataset.DatasetSchemaBinding
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.AggregationSupport
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryStorageFamily
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.alternativesOrSelf
import me.ahoo.wow.query.schema.operationValues
import me.ahoo.wow.query.schema.storageFamilies
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The in-memory reference query storage: the snapshots of every aggregate type it holds, and the
 * [InMemoryQueryBackend] of each, which passes `QueryBackendSpec` (`:query-tck`). A snapshot replaces the
 * stored one of its ref only with a higher version, as a snapshot store does; a rebuilt one ([rewrite]) also replaces
 * one of the same version, and one moved back ([retract]) replaces any or removes it. The host serves the snapshot
 * queries of a node on the memory backend from it when `wow.query.memory.enabled` is on: for local runs, demos and
 * tests, whose data does not outlive the node.
 *
 * [delay] holds every primitive back that long before it answers, so tests can let a query outlive its timeout.
 */
@WowSpi
class InMemoryQueryStorage(
    private val delay: Duration = Duration.ZERO,
) : QueryBindings<AggregateType> {
    private val snapshots = ConcurrentHashMap<AggregateType, ConcurrentHashMap<AggregateRef, SnapshotRecord>>()
    private val order = ConcurrentHashMap<AggregateType, CopyOnWriteArrayList<AggregateRef>>()
    private val backends = ConcurrentHashMap<AggregateType, QueryBackendBinding<InMemoryQueryBackend>>()

    /** Stores [snapshot] unless a snapshot of the same or a higher version is stored; returns whether it was. */
    fun save(snapshot: SnapshotRecord): Boolean = put(snapshot) { current -> current.version < snapshot.version }

    /**
     * Stores [snapshot], rebuilt from the log, in place of the stored one, as a snapshot store's `rewrite` does: unless
     * a higher version is stored; returns whether it was.
     */
    fun rewrite(snapshot: SnapshotRecord): Boolean = put(snapshot) { current -> current.version <= snapshot.version }

    /**
     * Follows a snapshot store's `retract` of [ref] that changed its row: stores [snapshot] whatever version is stored,
     * or removes the record of [ref] when [snapshot] is null. Fails when [snapshot] is of another aggregate.
     */
    fun retract(ref: AggregateRef, snapshot: SnapshotRecord?) {
        if (snapshot != null) {
            require(snapshot.ref == ref) { "A retract of $ref takes a snapshot of its own, not of ${snapshot.ref}." }
            put(snapshot) { true }
            return
        }
        // Left out of the order within the ref's own compute: a put after it registers the ref again, so no stored
        // snapshot is ever missing from the order.
        snapshots[ref.type]?.computeIfPresent(ref) { _, _ ->
            order[ref.type]?.remove(ref)
            null
        }
    }

    /** The records of [type], in the order their aggregates were first stored, each a fresh tree. */
    fun records(type: AggregateType): List<ObjectNode> {
        val byRef = snapshots[type] ?: return emptyList()
        return order[type].orEmpty().mapNotNull { byRef[it]?.toQueryRecord() }
    }

    override fun binding(key: AggregateType): QueryBackendBinding<InMemoryQueryBackend> =
        backends.computeIfAbsent(key) {
            QueryBackendBinding(
                InMemoryQueryBackend(QueryModelRef.Snapshot(it), { records(it) }, delay),
                InMemoryReferenceStorageAdapter,
            )
        }

    private fun put(snapshot: SnapshotRecord, replaces: (current: SnapshotRecord) -> Boolean): Boolean {
        val type = snapshot.ref.type
        val byRef = snapshots.computeIfAbsent(type) { ConcurrentHashMap() }
        var written = false
        byRef.compute(snapshot.ref) { _, current ->
            if (current == null || replaces(current)) {
                written = true
                snapshot
            } else {
                current
            }
        }
        // Concurrent writes of one new ref each reach here: only one of them may register it.
        if (written) order.computeIfAbsent(type) { CopyOnWriteArrayList() }.addIfAbsent(snapshot.ref)
        return written
    }
}

/**
 * The query backend of one record set: an aggregate type's snapshots in an [InMemoryQueryStorage], or a dataset's
 * rows in an [InMemoryDatasetStorage]. It evaluates every filter operator but
 * full-text search, sort, offset and keyset pages, bounded counts, projection and aggregation; HAVING, top-N by a
 * metric, dense fill and windows are left to the core ([InMemoryQueryStorageAdapter]). [timeouts] records the timeout
 * of every query it received, so a test can see that the timeout reached the backend.
 */
@WowSpi
class InMemoryQueryBackend internal constructor(
    override val ref: QueryModelRef,
    private val records: suspend () -> List<ObjectNode>,
    private val delay: Duration,
    /** The current access record of each row's aggregate, for a dataset bound to one ([InMemoryDatasetStorage]). */
    private val access: RowAccess? = null,
    /** The governed sources of a dataset that declares any ([InMemoryDatasetStorage]). */
    private val sources: InMemoryDatasetSources? = null,
) : QueryBackend {
    override val cursorPositions: CursorPositionCodec = CursorPositionCodec.EXACT

    private val received = CopyOnWriteArrayList<Duration?>()

    /** The timeout of every query this backend received, in order; `null` for a query without one. */
    val timeouts: List<Duration?>
        get() = received.toList()

    private suspend fun receive(query: AdmittedQuery<*>) {
        received += query.timeout
        if (!delay.isZero) delay(delay.toMillis())
    }

    /** The records [filter] reads, as its caller sees them, and what is left of [filter] to evaluate on them. */
    private suspend fun view(query: AdmittedQuery<*>, filter: FilterExpression): InMemoryDatasetSources.View =
        sources?.view(records(), query, filter, InMemoryFilters(query, access))
            ?: InMemoryDatasetSources.View(records(), filter)

    private suspend fun matched(query: AdmittedQuery<Queryable<*>>): List<ObjectNode> {
        val filters = InMemoryFilters(query, access)
        val view = view(query, query.query.filter)
        val matched = view.rows.filter { filters.matches(view.filter, RecordScope(it)) }
        requireFiniteSortKeys(query, matched)
        return matched.sortedWith(comparator(query, query.query.sort).then(tieBreaker(query)))
    }

    /** Refuses any non-finite float value read by a sort key, even on a single matched row before `LIMIT`. */
    private fun requireFiniteSortKeys(query: AdmittedQuery<Queryable<*>>, rows: List<ObjectNode>) {
        if (rows.isEmpty() || query.query.sort.isEmpty()) return
        query.query.sort.forEach { order ->
            val field = query.field(order.field)
            rows.forEach { row ->
                if (row.valuesAt(field.physicalField).flattened().any(JsonNode::isNonFiniteNumber)) {
                    throw QueryExecutionException(InMemoryFilters.fieldNonFiniteMessage(order.field.path))
                }
            }
        }
    }

    /**
     * The order of records tied on [query]'s sort, by its [tie breakers][AdmittedQuery.tieBreakers], each read as its
     * field stores it, so a list and a cursor order the same records alike; without any, ties keep the stored order.
     */
    private fun tieBreaker(query: AdmittedQuery<*>): Comparator<ObjectNode> {
        val ties = query.tieBreakers.map { it to query.tieTemporal(it.field) }
        return Comparator { left, right ->
            ties.firstNotNullOfOrNull { (tie, temporal) ->
                val ascending = tie.direction == Sort.Direction.ASC
                fun ObjectNode.key() = valuesAt(tie.field).sortKey(ascending, temporal)
                val comparison = orderOf(left.key(), right.key(), temporal)
                (if (ascending) comparison else -comparison).takeIf { it != 0 }
            } ?: 0
        }
    }

    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = flow {
        receive(query)
        val rows = matched(query)
        val limited = query.query.limit?.let(rows::take) ?: rows
        limited.forEach { emit(project(query, it)) }
    }

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage {
        receive(query)
        val rows = matched(query)
        return when (window) {
            is PageWindow.Offset -> {
                val total = if (!window.withTotal) {
                    null
                } else {
                    window.totalLimit?.let { minOf(rows.size.toLong(), it + 1L) } ?: rows.size.toLong()
                }
                BackendPage(
                    rows.drop(
                        window.offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    ).take(window.limit).map { project(query, it) },
                    total
                )
            }
            is PageWindow.Keyset -> keysetPage(query, rows, window)
        }
    }

    private fun keysetPage(
        query: AdmittedQuery<Queryable<*>>,
        rows: List<ObjectNode>,
        window: PageWindow.Keyset,
    ): BackendPage {
        val sort = query.query.sort
        val after = window.after?.let { decodeAfter(query, sort, it) }
        val page = rows.filter { after == null || isAfter(query, sort, it, after) }.take(window.limit)
        return BackendPage(
            page.map { project(query, it) },
            positions = page.map { row -> encodePosition(query, sort, row) },
        )
    }

    private fun decodeAfter(
        query: AdmittedQuery<Queryable<*>>,
        sort: List<Sort>,
        position: CursorPosition,
    ): List<JsonNode?> {
        if (position.values.size != sort.size) throw QueryViolation.InvalidCursor.rejection()
        return position.values.mapIndexed { index, value ->
            if (value != null && query.field(sort[index].field).temporal == Temporal.Date) {
                if (value !is String || parseInstant(value) == null) {
                    throw QueryViolation.InvalidCursor.rejection()
                }
            }
            value.positionNode()
        }
    }

    /**
     * The position of [row] under [sort]. A date is its instant, whatever its text, as the sort compares it: two records
     * of one instant and one identity share a position, which the core refuses, instead of one of them being skipped.
     */
    private fun encodePosition(
        query: AdmittedQuery<Queryable<*>>,
        sort: List<Sort>,
        row: ObjectNode,
    ): CursorPosition = CursorPosition(
        sort.map { order ->
            val value = sortKey(query, order, row).positionValue()
            if (value != null && query.field(order.field).temporal == Temporal.Date) {
                (value as? String)?.let(::parseInstant)?.toString()
                    ?: throw QueryExecutionException("Query result [${order.field.path}] holds an unreadable date.")
            } else {
                value
            }
        },
    )

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long {
        receive(query)
        val filters = InMemoryFilters(query, access)
        val view = view(query, query.query.filter)
        val matches = view.rows.count { filters.matches(view.filter, RecordScope(it)) }
        // As `count(*)` over `LIMIT limit + 1`: never more than one past the limit.
        return query.query.limit?.let { minOf(matches.toLong(), it + 1L) } ?: matches.toLong()
    }

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> = flow {
        receive(query)
        val view = view(query, query.query.filter)
        InMemoryAggregation(query, access).run(view.rows, window, view.filter).forEach { emit(it) }
    }

    private fun sortKey(query: AdmittedQuery<*>, sort: Sort, record: ObjectNode): JsonNode? {
        val field = query.field(sort.field)
        return record.valuesAt(field.physicalField).sortKey(sort.direction == Sort.Direction.ASC, field.temporal)
    }

    /** The order of two sort keys of [sort]'s field, read as the field stores them. */
    private fun orderOf(query: AdmittedQuery<*>, sort: Sort, left: JsonNode?, right: JsonNode?): Int =
        orderOf(left, right, query.field(sort.field).temporal)

    private fun comparator(query: AdmittedQuery<*>, sort: List<Sort>): Comparator<ObjectNode> =
        Comparator { left, right ->
            sort.firstNotNullOfOrNull { order ->
                val comparison = orderOf(query, order, sortKey(query, order, left), sortKey(query, order, right))
                (if (order.direction == Sort.Direction.ASC) comparison else -comparison).takeIf { it != 0 }
            } ?: 0
        }

    /** Whether [record] sorts strictly after the position [after] under [sort]. */
    private fun isAfter(
        query: AdmittedQuery<*>,
        sort: List<Sort>,
        record: ObjectNode,
        after: List<JsonNode?>
    ): Boolean {
        sort.forEachIndexed { index, order ->
            val comparison = orderOf(query, order, sortKey(query, order, record), after[index])
            val directed = if (order.direction == Sort.Direction.ASC) comparison else -comparison
            if (directed != 0) return directed > 0
        }
        return false
    }

    private fun project(query: AdmittedQuery<Queryable<*>>, record: ObjectNode): ObjectNode {
        val projection = query.query.projection
        fun paths(fields: List<QueryField<*>>) = fields.map { query.field(it).physicalField.path.split('.') }
        return RecordProjection.project(record, paths(projection.include), paths(projection.exclude))
    }
}

/**
 * The facts the in-memory evaluator compiles a schema with: every logical path is stored under its own name, and
 * granted each capability the strict storage-family table ([storageFamilies]) allows for its values, full-text search
 * excepted; HAVING, top-N by a metric, dense fill and the windows are RESIDUAL, so the core computes them. A query
 * policy is evaluated over a record with them ([me.ahoo.wow.query.admission.QueryAdmission], a model no backend
 * serves), where nothing stands in for a store; the in-memory stores' models take [InMemoryReferenceStorageAdapter].
 */
internal object InMemoryQueryStorageAdapter :
    QueryStorageAdapter by InMemoryStorageAdapter(InMemoryStorageAdapter.SUPPORT)

/**
 * The facts of the in-memory reference's snapshot and event models ([InMemoryQueryStorage], [InMemoryEventQueryStorage]),
 * which a `memoryQueries` spec and a node on the memory store read in place of PostgreSQL or MongoDB. It grants a
 * capability when at least one of those stores grants it, and answers it as that store does; where the two differ, the
 * query contract (the query TCK) takes either answer. So it refuses what both refuse:
 * - a date string, such as an `Instant` of a state, only exists: no equality, range, sort or grouping by it, as both
 *   store it as text;
 * - a sort by two independent arrays ([StorageSupport.parallelArraySort] NONE).
 *
 * A sort and a grouping by an array are granted, as MongoDB grants them and PostgreSQL does not: an array sorts by its
 * least element ascending, its greatest descending, and groups once per element.
 */
internal object InMemoryReferenceStorageAdapter :
    QueryStorageAdapter by InMemoryStorageAdapter(InMemoryStorageAdapter.REFERENCE_SUPPORT, dateStrings = false)

/**
 * The facts of [InMemoryQueryStorageAdapter] for a dataset ([InMemoryDatasetStorage]): its access restriction, read on
 * the current access record of each aggregate the storage holds, and its governed sources' ([InMemoryDatasetSources]).
 * A column a `MASK_COLUMNS` source may empty is known to hold `NULL` and orders no cursor, as on ClickHouse.
 */
internal fun inMemoryDatasetStorageAdapter(dataset: QueryDataset): QueryStorageAdapter = InMemoryStorageAdapter(
    InMemoryStorageAdapter.DATASET_SUPPORT,
    masked = DatasetSchemaBinding.maskedColumnsOf(dataset).mapTo(hashSetOf()) {
        QueryPathTemplate.fromField(QueryField(it))
    },
    dataset = dataset,
)

/**
 * The in-memory storage's facts, under [support]; a date string ([Temporal.Date]) compares, sorts and groups as its
 * instant when [dateStrings], and only exists otherwise.
 */
internal class InMemoryStorageAdapter(
    private val support: StorageSupport,
    private val dateStrings: Boolean = true,
    /** The paths a dataset's source may empty: each holds `NULL` where it does, and orders no cursor. */
    private val masked: Set<QueryPathTemplate> = emptySet(),
    private val dataset: QueryDataset? = null,
) : QueryStorageAdapter {
    override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
        dataset?.let { DatasetSchemaBinding.validateDeclaredKeys(it, logicalSchema) }
        return QueryStorageFacts(
            bindings = logicalSchema.values.filterKeys { it.segments.isNotEmpty() }.mapValues { (path, value) ->
                val capabilities = capabilitiesOf(value).let {
                    if (path in masked) it - QueryCapability.CURSOR_SORT else it
                }
                QueryValueBindings(capabilities.associateWith { QueryFieldBindingTemplate(path, null) }, path, path)
            },
            storage = support,
        )
    }

    private fun capabilitiesOf(value: QueryValueSchema): Set<QueryCapability> {
        val capabilities = linkedSetOf(QueryCapability.PRESENCE)
        if (value.alternativesOrSelf().any { it.kind == QueryValueKind.ARRAY }) {
            capabilities += QueryCapability.ELEMENT_SCOPE
        }
        val scalars = value.operationValues().filter { it.kind != QueryValueKind.NULL }
        if (scalars.isEmpty() || scalars.any { it.kind != QueryValueKind.SCALAR }) return capabilities
        if (!dateStrings && scalars.any { it.semanticType == Temporal.Date }) return capabilities
        VALUE_CAPABILITIES.forEach { capability ->
            if (grants(capability, scalars.map { it.storageFamilies(capability) })) capabilities += capability
        }
        return capabilities
    }

    /** Whether the storage families each scalar needs for [capability] are all held, a cursor's within one kind. */
    private fun grants(capability: QueryCapability, families: List<List<Set<QueryStorageFamily>>>): Boolean =
        families.all { sets -> sets.isNotEmpty() && sets.all(Set<*>::isNotEmpty) } &&
            (capability != QueryCapability.CURSOR_SORT || families.withinOneCursorFamily())

    /**
     * Whether every value a cursor reads is of one kind: numbers, strings, booleans or dates. A cursor resumes after a
     * position by comparing values, which MongoDB does within one kind alone (a `$gt` over a number matches no string),
     * so MongoDB orders a cursor by no value whose types span two kinds, and the reference grants nothing MongoDB
     * refuses (#6968): a field declared a string or an integer sorts a list and a page, not a cursor.
     */
    private fun List<List<Set<QueryStorageFamily>>>.withinOneCursorFamily(): Boolean =
        CURSOR_FAMILIES.any { family -> all { sets -> sets.all(family::containsAll) } }

    companion object {
        /** The kinds a cursor orders within, as MongoDB orders one: a number of any width, text, a boolean, a date. */
        private val CURSOR_FAMILIES = listOf(
            setOf(QueryStorageFamily.INTEGRAL, QueryStorageFamily.SIGNED_INTEGRAL, QueryStorageFamily.NUMERIC),
            setOf(QueryStorageFamily.STRING, QueryStorageFamily.EXACT_STRING),
            setOf(QueryStorageFamily.BOOLEAN),
            setOf(QueryStorageFamily.DATE),
        )

        private val VALUE_CAPABILITIES = listOf(
            QueryCapability.EXACT_MATCH,
            QueryCapability.LITERAL_MATCH,
            QueryCapability.RANGE,
            QueryCapability.SORT,
            QueryCapability.CURSOR_SORT,
            QueryCapability.AGGREGATE_TERMS,
            QueryCapability.AGGREGATE_NUMERIC,
            QueryCapability.AGGREGATE_TEMPORAL,
        )

        /** What the in-memory storage computes itself and what it leaves to the core. */
        val SUPPORT: StorageSupport = StorageSupport.of(
            aggregation = AggregationSupport.of(
                having = SupportMode.RESIDUAL,
                topN = SupportMode.RESIDUAL,
                denseFill = SupportMode.RESIDUAL,
            ),
            omitsComputedOverflow = true,
        )

        /** [SUPPORT], with no sort by two independent arrays, which PostgreSQL and MongoDB both refuse. */
        val REFERENCE_SUPPORT: StorageSupport = StorageSupport.of(
            aggregation = SUPPORT.aggregation,
            parallelArraySort = SupportMode.NONE,
            omitsComputedOverflow = true,
        )

        /** [SUPPORT], and the access restriction of a dataset, both of an aggregate it is bound to and of its sources. */
        val DATASET_SUPPORT: StorageSupport = StorageSupport.of(
            aggregation = SUPPORT.aggregation,
            datasetAccess = SupportMode.NATIVE,
            datasetSources = SupportMode.NATIVE,
            omitsComputedOverflow = true,
        )
    }
}
