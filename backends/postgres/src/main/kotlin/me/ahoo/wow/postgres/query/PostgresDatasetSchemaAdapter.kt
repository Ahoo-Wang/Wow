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
import me.ahoo.wow.query.dataset.DatasetColumnSpec
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetSchemaBinding
import me.ahoo.wow.query.dataset.ExpiringSingleFlight
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.AbsentValues
import me.ahoo.wow.query.schema.AggregationSupport
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.PagingSupport
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QuerySchemaException
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode

/**
 * What a PostgreSQL table or view proves about a [QueryDataset] declaration, read from `pg_catalog`.
 *
 * Every declared field must map to an existing root column of a compatible PostgreSQL type; a scope or identity key,
 * and a non-null declaration of a column, is refused on a column the catalog declares nullable, keys must be
 * scalars, and unsupported types or missing relations fail closed. Columns not declared on the dataset are never exposed.
 *
 * A column that may hold NULL ([PostgresDatasetColumn.mayHoldNull]: all but a table's `NOT NULL` one) offers
 * `PRESENCE`. One the catalog declares nullable does not order a cursor; one whose NULLs the catalog does not prove
 * ([PostgresDatasetNullability.UNPROVEN]: a view's, a materialized view's, a foreign table's) does, its keyset
 * carrying the NULL terms, so a dataset over a view keeps its cursor and its identity tie-breaker.
 */
internal class PostgresDatasetSchemaAdapter(
    private val dataset: QueryDataset,
    private val metadata: ExpiringSingleFlight<PostgresDatasetTable>,
    private val maxOffsetWindow: Int? = PostgresDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
) : QueryStorageAdapter {
    override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts = resolved {
        val governed = dataset.scope.accessSources.filter { it.mode != DatasetJoinAccessMode.REFERENCE_ONLY }
        if (governed.isNotEmpty()) {
            val aliases = governed.joinToString(", ") { it.alias }
            throw QueryViolation.StorageUnsupported(
                "dataset [${dataset.name}] declares governed sources [$aliases], which PostgreSQL does not read " +
                    "(publish it on ClickHouse, or declare them REFERENCE_ONLY)",
            ).rejection()
        }
        val table = try {
            metadata.get()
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

    private fun facts(
        logicalSchema: LogicalQuerySchema,
        table: PostgresDatasetTable,
    ): QueryStorageFacts {
        val bindings = DatasetSchemaBinding.bind(
            dataset = dataset,
            logicalSchema = logicalSchema,
            tableDescription = "relation [${table.schema}.${table.name}]",
            columnOf = { name -> table.columns[name]?.toSpec() },
        )
        return QueryStorageFacts(
            bindings = bindings,
            storage = storageSupport(maxOffsetWindow),
        )
    }

    private fun PostgresDatasetColumn.toSpec(): DatasetColumnSpec = DatasetColumnSpec(
        name = name,
        typeName = typeName,
        storageType = family.name,
        scalarValueType = when (family) {
            PostgresDatasetTypeFamily.STRING,
            PostgresDatasetTypeFamily.DATE,
            PostgresDatasetTypeFamily.TIMESTAMP,
            -> QueryValueType.STRING
            PostgresDatasetTypeFamily.INTEGER -> QueryValueType.INTEGER
            PostgresDatasetTypeFamily.FLOAT, PostgresDatasetTypeFamily.DECIMAL -> QueryValueType.DECIMAL
            PostgresDatasetTypeFamily.BOOLEAN -> QueryValueType.BOOLEAN
            PostgresDatasetTypeFamily.STRING_ARRAY, PostgresDatasetTypeFamily.UNSUPPORTED -> null
        },
        array = array,
        supported = family != PostgresDatasetTypeFamily.UNSUPPORTED,
        temporal = temporal,
        declaredNullable = nullability == PostgresDatasetNullability.NULLABLE,
        capabilities = capabilities(),
    )

    companion object {

        fun storageSupport(
            maxOffsetWindow: Int? = PostgresDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
        ): StorageSupport = StorageSupport.of(
            paging = PagingSupport.of(maxOffsetWindow = maxOffsetWindow),
            aggregation = AggregationSupport.of(
                denseFill = SupportMode.RESIDUAL,
                rootGroups = SupportMode.NONE,
            ),
            parallelArraySort = SupportMode.NONE,
            absentValues = AbsentValues.AS_MISSING,
            arrayEquality = SupportMode.NATIVE,
            datasetSources = SupportMode.NONE,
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
