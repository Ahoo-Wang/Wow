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
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.AbsentValues
import me.ahoo.wow.query.schema.AggregationSupport
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.PagingSupport
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QuerySchemaException
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryStorageType
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.schema.Temporal

/**
 * What a dataset's table proves about its declaration,
 * from `system.columns`. The declaration is the contract and the table only confirms it: every declared field must be
 * a root column of a supported type whose family matches the declared types, a non-null declaration needs a
 * non-`Nullable` column, and the scope and identity columns must be neither `Nullable` nor arrays; the column of the
 * aggregate ids of a dataset bound to an aggregate is a `String`, as the Sink's `aggregate_id` is. `FINAL` needs an
 * engine that merges rows. Any mismatch fails the compile: the dataset's queries are refused with it, and each one
 * compiles the dataset again. A column the declaration does not name is never exposed.
 */
internal class ClickHouseQuerySchemaAdapter(
    private val dataset: QueryDataset,
    private val storage: ClickHouseDatasetStorage,
    private val metadata: ClickHouseTableMetadata,
    private val maxOffsetWindow: Int? = ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
    /** Cold-start Sink status used as provisional facts before the Sink creates the table; null for other tables. */
    private val coldStart: ColdStartStatus? = null,
    /** Backing `_state` metadata in [storage.database] when [storage.table] is a `__state_flat` view. */
    private val backingState: ClickHouseTableMetadata? = null,
    /** Whether `EXISTS TABLE` on the backing `_state` table is refused with `ACCESS_DENIED` (497). */
    private val isBackingStateDenied: suspend (String) -> Boolean = { false },
) : QueryStorageAdapter {
    override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts = resolved {
        val (table, provisional, rebuilding) = try {
            val existing = metadata.table()
            coldStart?.markPresent()
            Triple(existing, false, false)
        } catch (missing: ClickHouseTableMissingException) {
            val status = coldStart ?: throw missing.unavailable()
            Triple(status.table, true, status.checkMissing())
        }
        if (!provisional && table.engine == VIEW_ENGINE && table.name.endsWith(STATE_FLAT_SUFFIX)) {
            requireBackingStateFinal(table)
        }
        facts(logicalSchema, table, provisional, rebuilding)
    }

    @Suppress("TooGenericExceptionCaught") // Any failure to read the table leaves the dataset unavailable.
    private suspend fun resolved(block: suspend () -> QueryStorageFacts): QueryStorageFacts = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: QuerySchemaException) {
        throw error
    } catch (error: QueryDatasetUnavailableException) {
        throw error
    } catch (error: Exception) {
        throw QuerySchemaUnavailableException("Failed to resolve ClickHouse dataset [${dataset.name}].", error)
    }

    private suspend fun requireBackingStateFinal(view: ClickHouseTable) {
        val loader = backingState ?: return
        val stateName = view.name.removeSuffix(STATE_FLAT_SUFFIX) + STATE_SUFFIX
        val stateTable = try {
            loader.table()
        } catch (_: ClickHouseTableMissingException) {
            if (isBackingStateDenied(stateName)) return
            throw invalid("reads view [${view.name}] whose backing table [$stateName] does not exist")
        }
        stateTable.finalProblem()?.let { problem ->
            throw invalid("reads view [${view.name}] whose backing $problem")
        }
    }

    private fun requireFinalSupport(table: ClickHouseTable) {
        if (storage.deduplicate != ClickHouseDatasetStorage.Deduplicate.FINAL) return
        table.finalProblem()?.let { reason ->
            throw invalid("deduplicates with FINAL, but $reason")
        }
    }

    @Suppress("ThrowsCount") // Each check states one way the table can contradict the declaration.
    private fun facts(
        logicalSchema: LogicalQuerySchema,
        table: ClickHouseTable,
        provisional: Boolean = false,
        rebuilding: Boolean = false,
    ): QueryStorageFacts {
        requireFinalSupport(table)
        val keys = dataset.scope.fields + listOfNotNull(dataset.identity)
        // An array column's elements are part of the column: their path ends in an item segment.
        val paths = logicalSchema.values.filterKeys { it.segments.isNotEmpty() && it.segments.last() != ITEM }
        if (paths.keys.any { it.segments.size > 1 }) {
            throw invalid("declares a nested field; a dataset declares root columns only")
        }
        val maskedByJoin = dataset.scope.accessSources
            .filter { it.mode == DatasetJoinAccessMode.MASK_COLUMNS }
            .flatMapTo(HashSet()) { it.dependentColumns }
        val bindings = paths.mapValues { (path, value) ->
            val name = (path.segments.single() as QueryPathSegment.Property).name
            val column = table.columns[name]
                ?: throw invalid("declares [$name], which table [${table.name}] has no column for")
            column.requireDeclared(value)
            if (QueryField(name) in keys) {
                if (column.nullable) throw invalid("keys on the Nullable column [$name]")
                if (column.array) throw invalid("keys on the array column [$name]")
            }
            if (QueryField(name) == dataset.scope.access?.id && column.family != ClickHouseTypeFamily.STRING) {
                throw invalid("holds its aggregate's ids in [$name], which is not a String column")
            }
            val native = QueryFieldBindingTemplate(path, setOf(QueryStorageType(column.family.name)))
            val capabilities = column.capabilities().let { caps ->
                if (name in maskedByJoin && !column.array) {
                    (caps - QueryCapability.CURSOR_SORT) + QueryCapability.PRESENCE
                } else {
                    caps
                }
            }
            QueryValueBindings(capabilities.associateWith { native }, path, path)
        }
        return QueryStorageFacts(
            bindings = bindings,
            approximateMetrics = setOf("PERCENTILE"),
            storage = storageSupport(maxOffsetWindow),
            provisional = provisional,
            rebuilding = rebuilding,
        )
    }

    @Suppress("ThrowsCount")
    private fun TypedColumn.requireDeclared(value: QueryValueSchema) {
        if (family == ClickHouseTypeFamily.UNSUPPORTED) {
            throw invalid("declares [$name] of the unsupported type [$type]")
        }
        if (array) return requireDeclaredArray(value)
        if (value.kind != QueryValueKind.SCALAR) {
            throw invalid("declares [$name] as ${value.kind}; column [$type] is scalar")
        }
        val expected = when (family) {
            ClickHouseTypeFamily.STRING, ClickHouseTypeFamily.ENUM -> QueryValueType.STRING
            ClickHouseTypeFamily.INTEGER -> QueryValueType.INTEGER
            ClickHouseTypeFamily.FLOAT, ClickHouseTypeFamily.DECIMAL -> QueryValueType.DECIMAL
            ClickHouseTypeFamily.BOOLEAN -> QueryValueType.BOOLEAN
            // Dates; arrays and unsupported types were handled above.
            else -> QueryValueType.STRING
        }
        if (value.valueTypes != setOf(expected)) {
            throw invalid("declares [$name] as ${value.valueTypes}, but column type [$type] holds $expected")
        }
        if (temporal && value.semanticType != Temporal.Date) {
            throw invalid("must declare the date column [$name] with the TEMPORAL_DATE semantic")
        }
        if (nullable && !value.nullable) throw invalid("declares [$name] non-null, but its column is Nullable")
    }

    private fun TypedColumn.requireDeclaredArray(value: QueryValueSchema) {
        val strings = value.items?.takeIf { it.kind == QueryValueKind.SCALAR }?.valueTypes == setOf(QueryValueType.STRING)
        if (value.kind != QueryValueKind.ARRAY || !strings) {
            throw invalid("must declare the column [$name] of type [$type] as an array of strings")
        }
    }

    private fun invalid(message: String): QuerySchemaValidationException =
        QuerySchemaValidationException("Dataset [${dataset.name}] $message.")

    companion object {
        private val ITEM = QueryPathSegment.Item
        internal const val VIEW_ENGINE = "View"
        internal const val STATE_FLAT_SUFFIX = "__state_flat"
        internal const val STATE_SUFFIX = "__state"

        /**
         * Paging (offset window bounded by [maxOffsetWindow]), HAVING, top-N, percentiles, distinct counts and
         * FIRST / LAST run natively; dense fill and every window (TOTAL, RANK, RUNNING, PREVIOUS) are the core's, so
         * they share one implementation with every storage. A `NULL` is a table's only missing value, and a dataset's
         * rows have no elements to expand. A dataset bound to an aggregate reads its rows by the aggregate's current
         * access records ([ClickHouseDatasetAccess]).
         */
        fun storageSupport(
            maxOffsetWindow: Int? = ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
        ): StorageSupport = StorageSupport.of(
            paging = PagingSupport.of(maxOffsetWindow = maxOffsetWindow),
            aggregation = AggregationSupport.of(
                denseFill = SupportMode.RESIDUAL,
                rootGroups = SupportMode.NONE,
            ),
            parallelArraySort = SupportMode.NONE,
            absentValues = AbsentValues.AS_MISSING,
            arrayEquality = SupportMode.NONE,
            datasetAccess = SupportMode.NATIVE,
        )

        /** Default [StorageSupport] with [ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW]. */
        val STORAGE_SUPPORT: StorageSupport = storageSupport()

        /**
         * A non-`Nullable` column stores a default for a missing value, so only a `Nullable` one proves presence (and
         * an array, whose missing value is an empty one); only a non-`Nullable` scalar one sorts a cursor. A date or
         * integer column groups by time (the Catalog keeps temporal aggregation for fields whose declaration encodes
         * an instant).
         */
        internal fun TypedColumn.capabilities(): Set<QueryCapability> = buildSet {
            add(QueryCapability.EXACT_MATCH)
            // An array matches by element and is empty or not; it never sorts.
            if (array) {
                add(QueryCapability.PRESENCE)
                return@buildSet
            }
            add(QueryCapability.SORT)
            if (nullable) add(QueryCapability.PRESENCE) else add(QueryCapability.CURSOR_SORT)
            when (family) {
                ClickHouseTypeFamily.STRING, ClickHouseTypeFamily.ENUM -> {
                    add(QueryCapability.LITERAL_MATCH)
                    add(QueryCapability.RANGE)
                    add(QueryCapability.AGGREGATE_TERMS)
                }
                ClickHouseTypeFamily.INTEGER -> {
                    add(QueryCapability.RANGE)
                    add(QueryCapability.AGGREGATE_TERMS)
                    add(QueryCapability.AGGREGATE_NUMERIC)
                    add(QueryCapability.AGGREGATE_TEMPORAL)
                }
                ClickHouseTypeFamily.FLOAT, ClickHouseTypeFamily.DECIMAL -> {
                    add(QueryCapability.RANGE)
                    add(QueryCapability.AGGREGATE_NUMERIC)
                }
                ClickHouseTypeFamily.BOOLEAN -> add(QueryCapability.AGGREGATE_TERMS)
                ClickHouseTypeFamily.DATE, ClickHouseTypeFamily.DATE_TIME -> {
                    add(QueryCapability.RANGE)
                    add(QueryCapability.AGGREGATE_TEMPORAL)
                }
                ClickHouseTypeFamily.STRING_ARRAY, ClickHouseTypeFamily.UNSUPPORTED -> Unit
            }
        }
    }
}
