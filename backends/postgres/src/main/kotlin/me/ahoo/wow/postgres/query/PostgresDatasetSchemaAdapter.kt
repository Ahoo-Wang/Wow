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

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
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
 * What a PostgreSQL table or view proves about a [QueryDataset] declaration, read from `pg_catalog`.
 *
 * Every declared field must map to an existing root column of a compatible PostgreSQL type; a scope or identity key,
 * and a non-null declaration of a scalar column, is refused on a column the catalog declares nullable, keys must be
 * scalars, and unsupported types or missing relations fail closed. Columns not declared on the dataset are never exposed.
 *
 * A column that may hold NULL ([PostgresDatasetColumn.mayHoldNull]: all but a table's `NOT NULL` one) offers
 * `PRESENCE`. One the catalog declares nullable does not order a cursor; one whose NULLs the catalog does not prove
 * ([PostgresDatasetNullability.UNPROVEN]: a view's, a materialized view's, a foreign table's) does, its keyset
 * carrying the NULL terms, so a dataset over a view keeps its cursor and its identity tie-breaker.
 */
internal class PostgresDatasetSchemaAdapter(
    private val dataset: QueryDataset,
    private val metadata: PostgresDatasetTableMetadata,
    private val maxOffsetWindow: Int? = PostgresDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
) : QueryStorageAdapter {
    override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts = resolved {
        val table = try {
            metadata.table()
        } catch (missing: PostgresTableMissingException) {
            throw missing.unavailable()
        }
        facts(logicalSchema, table)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun resolved(block: suspend () -> QueryStorageFacts): QueryStorageFacts = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: QuerySchemaException) {
        throw error
    } catch (error: Exception) {
        throw QuerySchemaUnavailableException("Failed to resolve PostgreSQL dataset [${dataset.name}].", error)
    }

    @Suppress("ThrowsCount")
    private fun facts(
        logicalSchema: LogicalQuerySchema,
        table: PostgresDatasetTable,
    ): QueryStorageFacts {
        val keys = dataset.scope.fields + listOfNotNull(dataset.identity)
        val paths = logicalSchema.values.filterKeys { it.segments.isNotEmpty() && it.segments.last() != ITEM }
        if (paths.keys.any { it.segments.size > 1 }) {
            throw invalid("declares a nested field; a dataset declares root columns only")
        }
        val maskedColumns = maskedColumnsOf(dataset)
        val bindings = paths.mapValues { (path, value) ->
            val name = (path.segments.single() as QueryPathSegment.Property).name
            val column = table.columns[name]
                ?: throw invalid("declares [$name], which relation [${table.schema}.${table.name}] has no column for")
            column.requireDeclared(value)
            if (QueryField(name) in keys) {
                if (column.nullability == PostgresDatasetNullability.NULLABLE) {
                    throw invalid("keys on the nullable column [$name]")
                }
                if (column.array) throw invalid("keys on the array column [$name]")
            }
            val native = QueryFieldBindingTemplate(path, setOf(QueryStorageType(column.family.name)))
            val capabilities = if (name in maskedColumns && !column.array) {
                (column.capabilities() - QueryCapability.CURSOR_SORT) + QueryCapability.PRESENCE
            } else {
                column.capabilities()
            }
            QueryValueBindings(capabilities.associateWith { native }, path, path)
        }
        // The inlined access columns of governed sources are read; the current access record of an aggregate the rows
        // are bound to is not, so a policy of that aggregate reads none of them.
        val datasetSources = if (dataset.scope.accessSources.isNotEmpty()) SupportMode.NATIVE else SupportMode.NONE
        return QueryStorageFacts(
            bindings = bindings,
            storage = storageSupport(maxOffsetWindow, datasetSources),
        )
    }

    private fun maskedColumnsOf(dataset: QueryDataset): Set<String> = dataset.scope.accessSources
        .filter { it.role == DatasetAccessSourceRole.LEFT && it.mode == DatasetJoinAccessMode.MASK_COLUMNS }
        .flatMapTo(linkedSetOf()) { it.dependentColumns }

    @Suppress("ThrowsCount", "CyclomaticComplexMethod")
    private fun PostgresDatasetColumn.requireDeclared(value: QueryValueSchema) {
        if (family == PostgresDatasetTypeFamily.UNSUPPORTED) {
            throw invalid("declares [$name] of the unsupported PostgreSQL type [$typeName]")
        }
        if (array) return requireDeclaredArray(value)
        if (value.kind != QueryValueKind.SCALAR) {
            throw invalid("declares [$name] as ${value.kind}; column [$typeName] is scalar")
        }
        val expected = when (family) {
            PostgresDatasetTypeFamily.STRING -> QueryValueType.STRING
            PostgresDatasetTypeFamily.INTEGER -> QueryValueType.INTEGER
            PostgresDatasetTypeFamily.FLOAT, PostgresDatasetTypeFamily.DECIMAL -> QueryValueType.DECIMAL
            PostgresDatasetTypeFamily.BOOLEAN -> QueryValueType.BOOLEAN
            PostgresDatasetTypeFamily.DATE, PostgresDatasetTypeFamily.TIMESTAMP -> QueryValueType.STRING
            PostgresDatasetTypeFamily.STRING_ARRAY, PostgresDatasetTypeFamily.UNSUPPORTED ->
                throw invalid("declares [$name] of the unsupported PostgreSQL type [$typeName]")
        }
        if (value.valueTypes != setOf(expected)) {
            throw invalid("declares [$name] as ${value.valueTypes}, but column type [$typeName] holds $expected")
        }
        if (temporal && value.semanticType != Temporal.Date) {
            throw invalid("must declare the temporal column [$name] with the TEMPORAL_DATE semantic")
        }
        if (nullability == PostgresDatasetNullability.NULLABLE && !value.nullable) {
            throw invalid("declares [$name] non-null, but its PostgreSQL column is nullable")
        }
    }

    private fun PostgresDatasetColumn.requireDeclaredArray(value: QueryValueSchema) {
        val strings = value.items?.takeIf { it.kind == QueryValueKind.SCALAR }?.valueTypes == setOf(QueryValueType.STRING)
        if (value.kind != QueryValueKind.ARRAY || !strings) {
            throw invalid("must declare the column [$name] of type [$typeName] as an array of strings")
        }
    }

    private fun invalid(message: String): QuerySchemaValidationException =
        QuerySchemaValidationException("Dataset [${dataset.name}] $message.")

    companion object {
        private val ITEM = QueryPathSegment.Item

        fun storageSupport(
            maxOffsetWindow: Int? = PostgresDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
            datasetSources: SupportMode = SupportMode.NONE,
        ): StorageSupport = StorageSupport.of(
            paging = PagingSupport.of(maxOffsetWindow = maxOffsetWindow),
            aggregation = AggregationSupport.of(
                denseFill = SupportMode.RESIDUAL,
                rootGroups = SupportMode.NONE,
            ),
            parallelArraySort = SupportMode.NONE,
            absentValues = AbsentValues.AS_MISSING,
            arrayEquality = SupportMode.NATIVE,
            datasetSources = datasetSources,
        )

        internal fun PostgresDatasetColumn.capabilities(): Set<QueryCapability> = buildSet {
            add(QueryCapability.EXACT_MATCH)
            if (array) {
                add(QueryCapability.PRESENCE)
                return@buildSet
            }
            add(QueryCapability.SORT)
            if (mayHoldNull) add(QueryCapability.PRESENCE)
            if (nullability != PostgresDatasetNullability.NULLABLE) add(QueryCapability.CURSOR_SORT)
            when (family) {
                PostgresDatasetTypeFamily.STRING -> {
                    add(QueryCapability.LITERAL_MATCH)
                    add(QueryCapability.RANGE)
                    add(QueryCapability.AGGREGATE_TERMS)
                }
                PostgresDatasetTypeFamily.INTEGER -> {
                    add(QueryCapability.RANGE)
                    add(QueryCapability.AGGREGATE_TERMS)
                    add(QueryCapability.AGGREGATE_NUMERIC)
                    add(QueryCapability.AGGREGATE_TEMPORAL)
                }
                PostgresDatasetTypeFamily.FLOAT, PostgresDatasetTypeFamily.DECIMAL -> {
                    add(QueryCapability.RANGE)
                    add(QueryCapability.AGGREGATE_NUMERIC)
                }
                PostgresDatasetTypeFamily.BOOLEAN -> add(QueryCapability.AGGREGATE_TERMS)
                PostgresDatasetTypeFamily.DATE, PostgresDatasetTypeFamily.TIMESTAMP -> {
                    add(QueryCapability.RANGE)
                    add(QueryCapability.AGGREGATE_TEMPORAL)
                }
                PostgresDatasetTypeFamily.STRING_ARRAY, PostgresDatasetTypeFamily.UNSUPPORTED -> Unit
            }
        }
    }
}
