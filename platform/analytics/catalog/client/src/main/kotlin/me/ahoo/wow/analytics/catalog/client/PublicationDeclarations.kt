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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.query.dataset.DECLARABLE_TYPES
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.dataset.datasetMaskOf
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryFieldDeclarationBuilder
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import java.math.BigDecimal
import java.util.concurrent.TimeUnit

private val VALUE_TYPES: Map<String, QueryValueType> = DECLARABLE_TYPES.associateBy { it.value }

private val NUMERIC_FUNCTIONS: Map<String, AggregationFunction> = mapOf(
    "sum" to AggregationFunction.SUM,
    "avg" to AggregationFunction.AVG,
    "min" to AggregationFunction.MIN,
    "max" to AggregationFunction.MAX,
    "stddev" to AggregationFunction.STDDEV,
    "variance" to AggregationFunction.VARIANCE,
)

/** Refuses [declared] when it holds a member this node does not know, naming the members and none of their values. */
internal fun requireKnown(declared: UnknownAware, what: String) {
    val unknown = declared.unknownEntries().keys
    require(unknown.isEmpty()) { "$what carries unsupported properties ${unknown.sorted()}." }
}

/** The names of [fields] whose values are protected; a protection this node cannot apply as written is refused. */
internal fun protectedFields(fields: Map<String, PublicationField>): Set<String> =
    fields.filter { (name, field) ->
        requireKnownField(name, field)
        requireUnprotectedItems(name, field)
        maskOf(name, field) != null
    }.keys

/** Refuses the field at [path] when it, or what it says its values mean, holds a member this node does not know. */
private fun requireKnownField(path: String, field: PublicationField) {
    requireKnown(field, "Dataset field [$path]")
    field.semantic?.let { requireKnown(it, "Field semantic [${it.type}]") }
}

/** A mask covers a whole field, so the items of an array declare no protection of their own. */
private fun requireUnprotectedItems(name: String, field: PublicationField) {
    var path = "$name.items"
    var item = field.items
    while (item != null) {
        requireKnownField(path, item)
        require(item.sensitive == null) { "Dataset field [$path] cannot declare sensitivity on array items." }
        item = item.items
        path = "$path.items"
    }
}

/** How [declared], the field [name], is protected; null when it declares no sensitivity. */
private fun maskOf(name: String, declared: PublicationField): Pair<SensitivityLevel, QueryMask>? {
    val sensitive = declared.sensitive ?: return null
    requireKnown(sensitive, "Dataset field [$name.sensitive]")
    val level = requireNotNull(SensitivityLevel.fromWireNameOrConfidential(sensitive.level)) {
        "Dataset field [$name.sensitive.level] must be a non-blank sensitivity level."
    }
    return level to datasetMaskOf(name, sensitive.keepPrefix, sensitive.keepSuffix, sensitive.redact)
}

/** Declares [fields] on the dataset, with each one's group, exactness and protection. */
internal fun QueryDatasetBuilder.declareFields(fields: Map<String, PublicationField>) {
    fields.forEach { (name, declared) ->
        field(name) { declareAs(declared) }
        declared.group?.takeIf(String::isNotBlank)?.let { fieldGroup(name, it) }
        declared.exactNumber?.let { exactNumber(name, it) }
        maskOf(name, declared)?.let { (level, mask) -> sensitive(name, level, mask) }
    }
}

private fun QueryFieldDeclarationBuilder.declareAs(declared: PublicationField) {
    declared.kind?.let(::kindOf)?.let { kind(it) }
    val types = declared.types.mapNotNull { VALUE_TYPES[it.lowercase()] }
    if (types.isNotEmpty()) types(*types.toTypedArray())
    declared.nullable?.let { nullable(it) }
    declared.title?.let { title(it) }
    declared.description?.let { description(it) }
    declared.enumValues.forEach { enumValue(it.value, it.description) }
    declared.items?.let { item -> items { declareAs(item) } }
    declared.semantic?.let { declareSemantic(it) }
}

private fun kindOf(raw: String): QueryValueKind? =
    WireNames.entryOf<QueryValueKind>(raw.lowercase())
        ?: QueryValueKind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }

/** Declares what [declared] says a value means; a type this node does not know, or an incomplete one, says nothing. */
private fun QueryFieldDeclarationBuilder.declareSemantic(declared: PublicationSemantic) {
    when (declared.type.uppercase()) {
        "TEMPORAL_DATE", "TEMPORAL-DATE" -> semantic(Temporal.Date)
        "TEMPORAL_EPOCH", "TEMPORAL-EPOCH" -> {
            val unit = declared.timeUnit?.let { timeUnitOf(it, "TEMPORAL_EPOCH") } ?: TimeUnit.MILLISECONDS
            semantic(Temporal.Epoch.of(unit))
        }
        "TEMPORAL_FORMATTED", "TEMPORAL-FORMATTED" ->
            declared.pattern?.takeIf(String::isNotBlank)?.let { semantic(Temporal.Formatted.of(it)) }
        "DECIMAL" -> declared.scale?.let { decimal(it) }
        "MONEY" -> declareMoney(declared)
        "DURATION" -> declared.timeUnit?.let { duration(timeUnitOf(it, "DURATION")) }
        "REFERENCE" -> declareReference(declared)
    }
}

private fun QueryFieldDeclarationBuilder.declareMoney(declared: PublicationSemantic) {
    val currency = declared.currency?.takeIf(String::isNotBlank)
    val currencyField = declared.currencyField?.takeIf(String::isNotBlank)
    val scale = declared.scale
    // A money format this node cannot read says nothing of the value: it is served as the number it is.
    runCatching {
        if (currency != null && currencyField == null) {
            money(currency, scale)
        } else if (currency == null && currencyField != null && scale != null) {
            moneyByField(currencyField, scale)
        }
    }
}

private fun QueryFieldDeclarationBuilder.declareReference(declared: PublicationSemantic) {
    val contextName = declared.contextName?.takeIf(String::isNotBlank) ?: return
    val aggregateName = declared.aggregateName?.takeIf(String::isNotBlank) ?: return
    reference(contextName, aggregateName, declared.tenantField?.takeIf(String::isNotBlank))
}

private fun timeUnitOf(raw: String, semanticType: String): TimeUnit =
    raw.trim().uppercase().takeIf(String::isNotEmpty)?.let { runCatching { TimeUnit.valueOf(it) }.getOrNull() }
        ?: throw IllegalArgumentException("Unknown timeUnit [$raw] for $semanticType.")

/** The semantic type [declared] gives a KPI's value, as a field's is read. */
private fun semanticOf(declared: PublicationSemantic?): QuerySemanticType? {
    if (declared == null) return null
    val built = QueryFieldDeclarationBuilder().apply { declareSemantic(declared) }.build()
    return (built.semanticType as? DeclarationValue.Set)?.value
}

/**
 * Declares the KPIs this node reads, and returns why it leaves each other one out, by its place in [metrics]. A time
 * unit it does not know, or a percentile quantile out of range, is refused whatever else the KPI holds: it withholds
 * the publication.
 */
internal fun QueryDatasetBuilder.declareMetrics(metrics: List<PublicationMetric>): Map<Int, String> {
    val skipped = LinkedHashMap<Int, String>()
    val names = HashSet<String>()
    metrics.forEachIndexed { index, declared ->
        val semantic = semanticOf(declared.semantic)
        requirePercentileInRange(declared)
        val kpi = "KPI [${declared.name}] (metric=${declared.metric})"
        val descriptor = try {
            aggregationOf(declared)?.let {
                SemanticMetricDescriptor.of(
                    name = declared.name,
                    metric = it,
                    title = declared.title,
                    description = declared.description,
                    semantic = semantic,
                    group = declared.group?.takeIf(String::isNotBlank),
                )
            }
        } catch (invalid: IllegalArgumentException) {
            skipped[index] = "malformed $kpi: ${invalid.message}"
            return@forEachIndexed
        }
        when {
            descriptor == null -> skipped[index] = "unreadable $kpi."
            !names.add(descriptor.name) -> skipped[index] = "duplicate $kpi."
            else -> metric(descriptor)
        }
    }
    return skipped
}

private fun requirePercentileInRange(declared: PublicationMetric) {
    val percentile = declared.metric.equals("percentile", ignoreCase = true)
    if (percentile && declared.name.isNotBlank() && !declared.field.isNullOrBlank()) {
        declared.quantile?.let(::percentileOf)
    }
}

/** The aggregation of [declared], or null when this node cannot read it. A name or path out of form is refused. */
private fun aggregationOf(declared: PublicationMetric): AggregationMetric? {
    if (declared.name.isBlank() || declared.unknownEntries().isNotEmpty()) return null
    if (!declared.semantic?.unknownEntries().isNullOrEmpty()) return null
    val filter = filterOf(declared.filter) ?: return null
    val kind = declared.metric.lowercase()
    if (kind == "count") return AggregationMetric.Count.of(declared.name, filter)
    val field = declared.field?.takeIf(String::isNotBlank) ?: return null

    // Read only for a kind this node knows: an unknown KPI is left out, whatever its field says.
    fun expression() = AggregationExpression.Field.of(QueryField(field))
    NUMERIC_FUNCTIONS[kind]?.let { return AggregationMetric.Numeric.of(it, expression(), declared.name, filter) }
    return when (kind) {
        "distinct_count", "distinct-count" -> AggregationMetric.DistinctCount.of(expression(), declared.name, filter)
        "percentile" -> declared.quantile?.let {
            AggregationMetric.Percentile.of(expression(), percentileOf(it), declared.name, filter)
        }
        else -> null
    }
}

private fun filterOf(declared: PublicationMetricFilter?): FilterExpression? {
    val filter = declared ?: return MatchAllFilter
    if (filter.unknownEntries().isNotEmpty() || filter.field.isBlank()) return null
    if (filter.value != null && filter.values.isNotEmpty()) return null
    return when {
        filter.value != null -> EqualFilter.of(QueryField(filter.field), filter.value)
        filter.values.isNotEmpty() -> InFilter.of(QueryField(filter.field), filter.values)
        else -> null
    }
}

/**
 * A quantile in `(0, 1)` as a percentile in `(0, 100)`, by an exact decimal shift: `0.95` is `95.0`, and `0.07` is not
 * the `7.000000000000001` that a binary multiplication gives.
 */
private fun percentileOf(quantile: Double): Double {
    require(quantile.isFinite() && quantile > 0.0 && quantile < 1.0) {
        "Percentile quantile must be finite and within (0, 1), got [$quantile]."
    }
    val percentile = BigDecimal.valueOf(quantile).movePointRight(2).toDouble()
    require(percentile > 0.0 && percentile < 100.0) {
        "Percentile must be finite and within (0, 100), got [$percentile] from quantile [$quantile]."
    }
    return percentile
}
