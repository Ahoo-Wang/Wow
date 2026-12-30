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

import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.resolve.AggregationResolution
import me.ahoo.wow.query.resolve.QueryResolver
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.PrioritizedQuerySchemaDeclaration
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaMerger
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QuerySensitivityPolicy
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryStorageFamilyRules
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.alternativesOrSelf
import me.ahoo.wow.query.schema.operationValues
import me.ahoo.wow.query.schema.storageFamilies
import java.time.Instant

/**
 * The mask a dataset's [field] declares, whatever declares the dataset: it keeps [keepPrefix] and [keepSuffix]
 * characters, or with [redact] keeps nothing of a value of any type, and then takes neither.
 */
@WowSpi
fun datasetMaskOf(field: String, keepPrefix: Int, keepSuffix: Int, redact: Boolean): QueryMask {
    val keep = QueryMask.Keep.of(keepPrefix, keepSuffix)
    if (!redact) return keep
    require(keepPrefix == 0 && keepSuffix == 0) {
        "Dataset field [$field] cannot combine [${QueryDatasetProperties.REDACT}] with " +
            "[${QueryDatasetProperties.KEEP_PREFIX}] or [${QueryDatasetProperties.KEEP_SUFFIX}]."
    }
    return QueryMask.REDACT
}

/** Compiles a dataset's standalone [QuerySchemaDeclaration] into a [LogicalQuerySchema]. */
internal fun QuerySchemaDeclaration.compiled(
    sensitivity: QuerySensitivityPolicy = QuerySensitivityPolicy.DEFAULT,
): LogicalQuerySchema = QuerySchemaMerger().merge(
    QuerySchemaDeclaration(emptyMap()),
    listOf(PrioritizedQuerySchemaDeclaration(0, this)),
    sensitivity,
    extensionRoots = null,
)

/**
 * This dataset once its declaration has compiled into a query schema, without the predefined metrics that do not run
 * against that schema, each given to [onRefused] with why. A declaration that does not compile throws: a dataset built
 * from another system's declaration is refused before it is served, not at its first query.
 */
@WowSpi
fun QueryDataset.withRunnableMetrics(onRefused: (SemanticMetricDescriptor, String) -> Unit): QueryDataset {
    declaration.compiled()
    if (metrics.isEmpty()) return this
    val check = DatasetMetricCheck(this)
    val runnable = metrics.filter { descriptor ->
        val refusal = check.refusal(descriptor.metric)
        if (refusal != null) onRefused(descriptor, refusal)
        refusal == null
    }
    return if (runnable.size == metrics.size) this else withMetrics(runnable)
}

/**
 * Validates candidate dataset KPIs against [dataset]'s declared schema using the same [AggregationResolution] and
 * [QueryResolver] rules that runtime query admission applies, granting the broadest storage capabilities and display
 * sensitivity policy so no KPI runnable on any storage or node setting is dropped.
 */
@OptIn(WowSpi::class)
internal class DatasetMetricCheck(dataset: QueryDataset) {
    private val schema: QueryModelSchema = dataset.declaration
        .compiled(sensitivity = QuerySensitivityPolicy(displayComparable = true, displayAggregationFilterable = true))
        .let { logical ->
            QueryStorageFacts(
                bindings = logical.values.filterKeys { it.segments.isNotEmpty() }.mapValues { (path, value) ->
                    val capabilities = capabilitiesOf(value)
                    QueryValueBindings(capabilities.associateWith { QueryFieldBindingTemplate(path, null) }, path, path)
                },
                storage = StorageSupport.NATIVE,
            ).compile(QueryModel.DATASET, logical, dataset.profile)
        }

    /** Returns why [metric] cannot run against the dataset's declared schema, or `null` when it resolves. */
    fun refusal(metric: AggregationMetric): String? = try {
        AggregationResolution(QueryResolver(schema, Instant.EPOCH), Instant.EPOCH)
            .aggregate(AggregationQuery(metrics = listOf(metric)))
        null
    } catch (refused: QueryRequestException) {
        refused.message
    } catch (refused: QuerySchemaValidationException) {
        refused.message
    }

    private companion object {
        private val RULES = QueryStorageFamilyRules.of(dateOperands = true, strictValueTypes = false)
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

        private fun capabilitiesOf(value: QueryValueSchema): Set<QueryCapability> {
            val capabilities = linkedSetOf(QueryCapability.PRESENCE)
            if (value.alternativesOrSelf().any { it.kind == QueryValueKind.ARRAY }) {
                capabilities += QueryCapability.ELEMENT_SCOPE
            }
            val values = value.operationValues().filter { it.kind != QueryValueKind.NULL }
            if (values.isEmpty()) return capabilities
            if (values.all { it.kind == QueryValueKind.UNKNOWN }) {
                capabilities += VALUE_CAPABILITIES
                return capabilities
            }
            if (values.any { it.kind != QueryValueKind.SCALAR }) return capabilities
            VALUE_CAPABILITIES.forEach { capability ->
                val families = values.map { it.storageFamilies(capability, RULES) }
                if (families.all { sets -> sets.isNotEmpty() && sets.all(Set<*>::isNotEmpty) }) {
                    capabilities += capability
                }
            }
            // SQL dataset backends grant AGGREGATE_NUMERIC on integer/decimal columns regardless of TEMPORAL_DATE.
            if (QueryCapability.AGGREGATE_NUMERIC !in capabilities && values.all(::isNumericScalar)) {
                capabilities += QueryCapability.AGGREGATE_NUMERIC
            }
            return capabilities
        }

        private fun isNumericScalar(value: QueryValueSchema): Boolean =
            value.valueTypes.isNotEmpty() &&
                value.valueTypes.all { it == QueryValueType.INTEGER || it == QueryValueType.DECIMAL }
    }
}
