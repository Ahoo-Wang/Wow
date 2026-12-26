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

package me.ahoo.wow.query.dataset

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryStorageType
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal

/**
 * Storage-neutral description of one flat dataset table/view column used by [DatasetSchemaBinding] to validate a
 * [QueryDataset] declaration and build its [QueryValueBindings].
 */
@InternalWowApi
class DatasetColumnSpec(
    val name: String,
    val typeName: String,
    val storageType: String,
    /** Expected logical scalar [QueryValueType], or `null` when the column is an array or unsupported. */
    val scalarValueType: QueryValueType?,
    val array: Boolean,
    val supported: Boolean,
    val temporal: Boolean,
    /** Whether the store's catalog declares the column nullable (refusing non-null declarations and keys). */
    val declaredNullable: Boolean,
    val capabilities: Set<QueryCapability>,
    /** Whether the stored column is itself a binary floating-point type (`FLOAT`/`Float32`/`Float64`). */
    val floating: Boolean = storageType == FLOAT_STORAGE_TYPE,
    /** Plain-field numeric aggregations whose storage arithmetic rounds over this column's stored values. */
    val rounding: Map<AggregationFunction, NumericArithmetic> = if (floating) FLOAT_ROUNDING else emptyMap(),
) {
    private companion object {
        const val FLOAT_STORAGE_TYPE = "FLOAT"
        val FLOAT_ROUNDING: Map<AggregationFunction, NumericArithmetic> = mapOf(
            AggregationFunction.SUM to NumericArithmetic.DOUBLE,
            AggregationFunction.AVG to NumericArithmetic.DOUBLE,
        )
    }
}

/**
 * Shared flat-column schema binder for SQL dataset backends (PostgreSQL and ClickHouse).
 *
 * Enforces the flat dataset contract: root columns only, every declared field backed by a compatible column,
 * non-null declarations and scope/identity keys backed by non-nullable scalar columns, temporal columns carrying
 * [Temporal.Date], and `LEFT + MASK_COLUMNS` dependent scalar columns dropping [QueryCapability.CURSOR_SORT] while
 * gaining [QueryCapability.PRESENCE].
 */
@InternalWowApi
object DatasetSchemaBinding {
    private val ITEM = QueryPathSegment.Item

    /** Columns of [dataset] that may be masked by a `LEFT + MASK_COLUMNS` governed source. */
    fun maskedColumnsOf(dataset: QueryDataset): Set<String> = dataset.scope.accessSources
        .filter(DatasetAccessSql::isMaskSource)
        .flatMapTo(LinkedHashSet()) { it.dependentColumns }

    /**
     * Validates [logicalSchema] against the flat columns provided by [columnOf] and produces their
     * [QueryValueBindings].
     */
    @Suppress("LongParameterList", "ThrowsCount")
    fun bind(
        dataset: QueryDataset,
        logicalSchema: LogicalQuerySchema,
        tableDescription: String,
        columnOf: (String) -> DatasetColumnSpec?,
        nullableLabel: String = "nullable",
        extraCheck: (String, DatasetColumnSpec) -> Unit = { _, _ -> },
    ): Map<QueryPathTemplate, QueryValueBindings> {
        val scopeKeys = dataset.scope.fields
        val keys = scopeKeys + listOfNotNull(dataset.identity)
        val paths = logicalSchema.values.filterKeys { it.segments.isNotEmpty() && it.segments.last() != ITEM }
        if (paths.keys.any { it.segments.size > 1 }) {
            throw invalid(dataset, "declares a nested field; a dataset declares root columns only")
        }
        val maskedColumns = maskedColumnsOf(dataset)
        return paths.mapValues { (path, value) ->
            val name = (path.segments.single() as QueryPathSegment.Property).name
            val column = columnOf(name)
                ?: throw invalid(dataset, "declares [$name], which $tableDescription has no column for")
            validateColumn(dataset, column, value, nullableLabel)
            val field = QueryField(name)
            if (field in keys) {
                if (column.declaredNullable) {
                    throw invalid(dataset, "keys on the $nullableLabel column [$name]")
                }
                if (column.array) {
                    throw invalid(dataset, "keys on the array column [$name]")
                }
                if (field in scopeKeys && !isAllowedScopeKey(column)) {
                    throw invalid(
                        dataset,
                        "keys on [$name] of type [${column.typeName}]; scope keys must be non-temporal strings or integers",
                    )
                }
            }
            extraCheck(name, column)
            val native = QueryFieldBindingTemplate(path, setOf(QueryStorageType(column.storageType)))
            val capabilities = if (name in maskedColumns && !column.array) {
                (column.capabilities - QueryCapability.CURSOR_SORT) + QueryCapability.PRESENCE
            } else {
                column.capabilities
            }
            QueryValueBindings(
                bindings = capabilities.associateWith { native },
                projectionPath = path,
                responsePath = path,
                rounding = column.rounding,
                floating = column.floating,
            )
        }
    }

    @Suppress("ThrowsCount")
    private fun validateColumn(
        dataset: QueryDataset,
        column: DatasetColumnSpec,
        value: QueryValueSchema,
        nullableLabel: String,
    ) {
        if (!column.supported) {
            throw invalid(dataset, "declares [${column.name}] of the unsupported type [${column.typeName}]")
        }
        if (column.declaredNullable && !value.nullable) {
            throw invalid(dataset, "declares [${column.name}] non-null, but its column is $nullableLabel")
        }
        if (column.array) {
            val strings = value.items?.takeIf { it.kind == QueryValueKind.SCALAR }?.valueTypes ==
                setOf(QueryValueType.STRING)
            if (value.kind != QueryValueKind.ARRAY || !strings) {
                throw invalid(
                    dataset,
                    "must declare the column [${column.name}] of type [${column.typeName}] as an array of strings",
                )
            }
            return
        }
        if (value.kind != QueryValueKind.SCALAR) {
            throw invalid(dataset, "declares [${column.name}] as ${value.kind}; column [${column.typeName}] is scalar")
        }
        val expected = checkNotNull(column.scalarValueType) {
            "Supported scalar column [${column.name}] must declare a scalarValueType."
        }
        if (value.valueTypes != setOf(expected)) {
            throw invalid(
                dataset,
                "declares [${column.name}] as ${value.valueTypes}, but column type [${column.typeName}] holds $expected",
            )
        }
        if (column.temporal && value.semanticType != Temporal.Date) {
            throw invalid(dataset, "must declare the temporal column [${column.name}] with the TEMPORAL_DATE semantic")
        }
    }

    /** Validates [dataset]'s declared scope/identity key types for backends that do not use SQL column catalogs. */
    fun validateDeclaredKeys(dataset: QueryDataset, logicalSchema: LogicalQuerySchema) {
        val scopeKeys = dataset.scope.fields
        val keys = scopeKeys + listOfNotNull(dataset.identity)
        keys.forEach { key ->
            val value = logicalSchema.values[QueryPathTemplate.fromField(key)] ?: return@forEach
            if (value.kind == QueryValueKind.ARRAY) {
                throw invalid(dataset, "keys on the array column [${key.path}]")
            }
            if (key in scopeKeys) {
                val allowed = value.kind == QueryValueKind.UNKNOWN ||
                    (
                        value.kind == QueryValueKind.SCALAR && value.semanticType != Temporal.Date &&
                            (value.valueTypes.isEmpty() || value.valueTypes.all(::isScopeKeyScalarType))
                        )
                if (!allowed) {
                    throw invalid(
                        dataset,
                        "keys on [${key.path}] of unsupported type ${value.valueTypes}; " +
                            "scope keys must be non-temporal strings or integers",
                    )
                }
            }
        }
    }

    private fun isAllowedScopeKey(column: DatasetColumnSpec): Boolean =
        !column.temporal && column.scalarValueType != null && isScopeKeyScalarType(column.scalarValueType)

    private fun isScopeKeyScalarType(type: QueryValueType): Boolean =
        type == QueryValueType.STRING || type == QueryValueType.INTEGER

    private fun invalid(dataset: QueryDataset, message: String): QuerySchemaValidationException =
        QuerySchemaValidationException("Dataset [${dataset.name}] $message.")
}
