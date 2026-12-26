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
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.dataset.DatasetColumnSpec
import me.ahoo.wow.query.dataset.DatasetSchemaBinding
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.AbsentValues
import me.ahoo.wow.query.schema.AggregationSupport
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.PagingSupport
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QuerySchemaException
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode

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
    private val relations: ClickHouseDatasetRelations,
    private val maxOffsetWindow: Int? = ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
    /** Cold-start Sink status used as provisional facts before the Sink creates the table; null for other tables. */
    private val coldStart: ColdStartStatus? = null,
) : QueryStorageAdapter {
    override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts = resolved {
        val (table, provisional, rebuilding) = try {
            val existing = relations.get().table
            coldStart?.markPresent()
            Triple(existing, false, false)
        } catch (missing: ClickHouseTableMissingException) {
            val status = coldStart?.takeIf { missing.matches(storage.database, storage.table) }
                ?: throw missing.unavailable()
            Triple(status.table, true, status.checkMissing())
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

    private fun requireFinalSupport(table: ClickHouseTable) {
        if (storage.deduplicate != ClickHouseDatasetStorage.Deduplicate.FINAL) return
        table.absentLocalTarget?.let { (localDb, localTable) ->
            throw QueryDatasetUnavailableException.sourceTableMissing(
                dataset.name,
                table.database,
                table.name,
                missingSource = "$localDb.$localTable",
            )
        }
        table.finalProblem()?.let { reason ->
            throw invalid("deduplicates with FINAL, but $reason")
        }
    }

    private fun facts(
        logicalSchema: LogicalQuerySchema,
        table: ClickHouseTable,
        provisional: Boolean = false,
        rebuilding: Boolean = false,
    ): QueryStorageFacts {
        requireFinalSupport(table)
        val bindings = DatasetSchemaBinding.bind(
            dataset = dataset,
            logicalSchema = logicalSchema,
            tableDescription = "table [${table.name}]",
            columnOf = { name -> table.columns[name]?.toSpec() },
            nullableLabel = "Nullable",
            extraCheck = { name, _ ->
                val column = table.column(name)
                if (QueryField(name) == dataset.scope.access?.id && column.family != ClickHouseTypeFamily.STRING) {
                    throw invalid("holds its aggregate's ids in [$name], which is not a String column")
                }
            },
        )
        return QueryStorageFacts(
            bindings = bindings,
            approximateMetrics = setOf("PERCENTILE"),
            storage = storageSupport(maxOffsetWindow),
            provisional = provisional,
            rebuilding = rebuilding,
        )
    }

    private fun TypedColumn.toSpec(): DatasetColumnSpec = DatasetColumnSpec(
        name = name,
        typeName = type,
        storageType = family.name,
        scalarValueType = when (family) {
            ClickHouseTypeFamily.STRING,
            ClickHouseTypeFamily.ENUM,
            ClickHouseTypeFamily.DATE,
            ClickHouseTypeFamily.DATE_TIME,
            -> QueryValueType.STRING
            ClickHouseTypeFamily.INTEGER -> QueryValueType.INTEGER
            ClickHouseTypeFamily.FLOAT, ClickHouseTypeFamily.DECIMAL -> QueryValueType.DECIMAL
            ClickHouseTypeFamily.BOOLEAN -> QueryValueType.BOOLEAN
            ClickHouseTypeFamily.STRING_ARRAY, ClickHouseTypeFamily.UNSUPPORTED -> null
        },
        array = array,
        supported = family != ClickHouseTypeFamily.UNSUPPORTED,
        temporal = temporal,
        declaredNullable = nullable,
        capabilities = capabilities(),
        rounding = when {
            family == ClickHouseTypeFamily.FLOAT -> FLOAT_ROUNDING
            family == ClickHouseTypeFamily.DECIMAL ||
                family == ClickHouseTypeFamily.INTEGER && integerBits() > INT32_BITS -> AVG_DOUBLE_ROUNDING
            else -> emptyMap()
        },
    )

    private fun TypedColumn.integerBits(): Int =
        baseType.removePrefix("U").removePrefix("Int").toIntOrNull() ?: 0

    private fun invalid(message: String): QuerySchemaValidationException =
        QuerySchemaValidationException("Dataset [${dataset.name}] $message.")

    companion object {
        internal const val VIEW_ENGINE = "View"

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
            omitsComputedOverflow = true,
        )

        private const val INT32_BITS = 32
        private val FLOAT_ROUNDING: Map<AggregationFunction, NumericArithmetic> = mapOf(
            AggregationFunction.SUM to NumericArithmetic.DOUBLE,
            AggregationFunction.AVG to NumericArithmetic.DOUBLE,
        )
        private val AVG_DOUBLE_ROUNDING: Map<AggregationFunction, NumericArithmetic> = mapOf(
            AggregationFunction.AVG to NumericArithmetic.DOUBLE,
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
