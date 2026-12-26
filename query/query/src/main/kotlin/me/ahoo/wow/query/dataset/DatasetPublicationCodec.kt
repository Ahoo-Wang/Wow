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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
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
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.AccessSource
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.DEDUPLICATE_NONE
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Descriptor
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Field
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Metric
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Scope
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Semantic
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Storage
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.UnreadableProtectionException
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.policy.AccessRuleJson
import me.ahoo.wow.query.schema.NumericFormat
import me.ahoo.wow.query.schema.QueryFieldDeclarationBuilder
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Reference
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.TimeSpan
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.util.concurrent.TimeUnit

/**
 * Single publication decoder shared by the catalog node and remote host subscribers.
 *
 * A node serves the newest publication or withholds the dataset: any publication whose protection, time units,
 * percentile quantiles, or declaration cannot be decoded returns [Decoded.Withheld] (recording whether the refusal
 * came from protection vs general publication decoding) so callers withhold the dataset rather than serving an older
 * version.
 */
@InternalWowApi
@OptIn(WowSpi::class)
object DatasetPublicationCodec {
    private const val DECLARATIVE = "declarative"
    private val logger = KotlinLogging.logger {}

    /** The access policy modes a governed aggregate exports: none, `declarative` with its rule, `delegated`. */
    private val POLICY_MODES = setOf("", DECLARATIVE, "delegated")

    private val VALUE_TYPES: Map<String, QueryValueType> = DECLARABLE_TYPES.associateBy { it.value }

    private val NUMERIC_FUNCTIONS: Map<String, AggregationFunction> = mapOf(
        "sum" to AggregationFunction.SUM,
        "avg" to AggregationFunction.AVG,
        "min" to AggregationFunction.MIN,
        "max" to AggregationFunction.MAX,
        "stddev" to AggregationFunction.STDDEV,
        "variance" to AggregationFunction.VARIANCE,
    )

    /** Result of decoding a storage-neutral catalog publication. */
    @InternalWowApi
    sealed interface Decoded {
        /** A publication decoded into a servable [dataset], along with any unreadable non-critical [skippedKpis]. */
        @InternalWowApi
        class Servable(
            val dataset: QueryDataset,
            val skippedKpis: List<String>,
        ) : Decoded

        /**
         * A publication this node cannot decode cleanly; any previously served version must also be withheld.
         * [protection] is `true` when the failure came from reading row/column protection rather than general
         * publication parsing or structure.
         */
        @InternalWowApi
        class Withheld(
            val reason: String,
            val cause: Throwable?,
            val protection: Boolean,
        ) : Decoded
    }

    /** Decodes raw publication JSON bytes using the same wire contract as remote host subscribers. */
    @Suppress("TooGenericExceptionCaught") // Isolate any malformed publication so one bad dataset never aborts sync.
    fun decode(json: ByteArray): Decoded {
        val descriptor = try {
            WowJson.mapper.readValue(json, Descriptor::class.java)
        } catch (unreadable: RuntimeException) {
            return Decoded.Withheld(
                parseFailureReason(unreadable),
                cause = null,
                protection = false,
            )
        }
        return decode(descriptor)
    }

    /**
     * Value-free parse failure diagnostic: names only the exception class and, when a [JacksonException] carries a
     * known token stream location, the line/column or offset — never raw parser messages or payload snippets.
     */
    fun parseFailureReason(failure: Throwable): String {
        val name = failure.javaClass.name
        val location = (failure as? JacksonException)?.location ?: return name
        val position = when {
            location.lineNr > 0 && location.columnNr > 0 -> "line ${location.lineNr}, column ${location.columnNr}"
            location.lineNr > 0 -> "line ${location.lineNr}"
            location.columnNr > 0 -> "column ${location.columnNr}"
            location.byteOffset >= 0L -> "byte offset ${location.byteOffset}"
            location.charOffset >= 0L -> "char offset ${location.charOffset}"
            else -> return name
        }
        return "$name at $position"
    }

    /** Decodes a storage-neutral publication [publication] into either [Decoded.Servable] or [Decoded.Withheld]. */
    @Suppress("TooGenericExceptionCaught") // Any decode failure must withhold the dataset rather than abort sync.
    fun decode(publication: Descriptor): Decoded {
        try {
            requireProtectionRead(publication)
        } catch (unreadable: RuntimeException) {
            val cause = unreadable as? IllegalArgumentException
                ?: IllegalArgumentException(unreadable.message ?: "Unreadable publication protection.", unreadable)
            val wrapped = UnreadableProtectionException(cause)
            return Decoded.Withheld(wrapped.message ?: "Unreadable publication protection.", wrapped, protection = true)
        }
        return try {
            val skippedIndexes = linkedSetOf<Int>()
            val candidate = QueryDataset.of(publication.aggregateType) {
                applyScope(this, publication.scope)
                publication.identity?.takeIf(String::isNotBlank)?.let(::identity)
                publication.eventTime?.takeIf(String::isNotBlank)?.let(::eventTime)
                publication.title?.let(::title)
                publication.description?.takeIf(String::isNotBlank)?.let(::description)
                if (publication.tags.isNotEmpty()) tags(publication.tags.toSortedSet())
                storage(buildStorageNode(publication.storage))
                // Trusted catalog endpoint boundary: catalog compiled protection from wow_catalog lineage.
                lineage(QueryDatasetLineage.DECLARED)
                publication.accessSources.forEach { source -> accessSource(toQueryAccessSource(source)) }
                applyFields(this, publication.schema.fields)
                applyMetrics(this, publication, skippedIndexes)
            }
            val unavailableReason = publication.unavailable?.takeIf(String::isNotBlank)
            val resolved = if (unavailableReason != null) {
                candidate.withUnavailable(unavailableReason)
            } else if (!hasDeclaredShape(publication.schema.fields)) {
                candidate
            } else {
                validateCandidate(candidate, publication, skippedIndexes)
            }
            val skippedKpis = publication.metrics.mapIndexedNotNull { index, metric ->
                metric.name.takeIf { index in skippedIndexes }
            }
            Decoded.Servable(resolved, skippedKpis)
        } catch (failure: RuntimeException) {
            Decoded.Withheld(failure.message ?: "Unreadable publication.", failure, protection = false)
        }
    }

    /**
     * Builds a dataset of [name] that answers every query with [reason] ([QueryDataset.unavailable]), holding nothing
     * else but [storage] without re-parsing wire JSON. Declares a tenant, owner, and space so any caller who could see
     * the dataset is told it is unavailable.
     */
    fun unavailableOf(name: AggregateType, storage: Storage, reason: String): QueryDataset =
        QueryDataset.of(name) {
            storage(buildStorageNode(storage))
            lineage(QueryDatasetLineage.DECLARED)
            listOf("tenant_id" to ::tenant, "owner_id" to ::owner, "space_id" to ::space).forEach { (col, declare) ->
                field(col) {}
                declare(col)
            }
        }.withUnavailable(reason)

    /** Builds an unavailable [QueryDataset] placeholder for [publication] answering every query with [reason]. */
    fun unavailableOf(publication: Descriptor, reason: String): QueryDataset =
        unavailableOf(publication.aggregateType, publication.storage, reason)

    /**
     * Converts a catalog quantile in `(0, 1)` to a `(0, 100)` percentile by exact decimal shift
     * (`0.95 -> 95.0`; avoids binary multiplication drift such as `0.07 * 100 = 7.000000000000001`).
     */
    internal fun percentileOf(quantile: Double): Double {
        require(quantile.isFinite() && quantile > 0.0 && quantile < 1.0) {
            "Percentile quantile must be finite and within (0, 1), got [$quantile]."
        }
        val percentile = BigDecimal.valueOf(quantile).movePointRight(2).toDouble()
        require(percentile.isFinite() && percentile > 0.0 && percentile < 100.0) {
            "Percentile must be finite and within (0, 100), got [$percentile] from quantile [$quantile]."
        }
        return percentile
    }

    /** Compiles a publication KPI [metric] into a `wow-query-api` [AggregationMetric], or `null` if skipped. */
    internal fun toAggregationMetric(metric: Metric, strictQuantile: Boolean = false): AggregationMetric? {
        if (metric.name.isBlank() || metric.unknownEntries().isNotEmpty()) return null
        val metricFilter = resolveFilter(metric.filter) ?: return null
        val normalized = metric.metric.lowercase()
        NUMERIC_FUNCTIONS[normalized]?.let { fn ->
            val f = metric.field?.takeIf(String::isNotBlank) ?: return null
            return AggregationMetric.Numeric.of(
                fn,
                AggregationExpression.Field.of(QueryField(f)),
                metric.name,
                metricFilter,
            )
        }
        return when (normalized) {
            "count" -> AggregationMetric.Count.of(metric.name, metricFilter)
            "distinct_count", "distinct-count" -> metric.field?.takeIf(String::isNotBlank)?.let {
                AggregationMetric.DistinctCount.of(
                    AggregationExpression.Field.of(QueryField(it)),
                    metric.name,
                    metricFilter,
                )
            }
            "percentile" -> resolvePercentile(metric, metricFilter, strictQuantile)
            else -> null
        }
    }

    /** Translates a wire [Semantic] into its runtime [QuerySemanticType], refusing unrecognized time units. */
    fun toQuerySemanticType(semantic: Semantic?): QuerySemanticType? {
        if (semantic == null) return null
        return when (semantic.type.uppercase()) {
            "TEMPORAL_DATE", "TEMPORAL-DATE" -> Temporal.Date
            "TEMPORAL_EPOCH", "TEMPORAL-EPOCH" -> decodeEpoch(semantic)
            "TEMPORAL_FORMATTED", "TEMPORAL-FORMATTED" ->
                semantic.pattern?.takeIf(String::isNotBlank)?.let(Temporal.Formatted::of)
            "DECIMAL" -> semantic.scale?.let(NumericFormat::Decimal)
            "MONEY" -> decodeMoney(semantic)
            "DURATION" -> semantic.timeUnit?.let { TimeSpan(requireTimeUnit(it, "DURATION")) }
            "REFERENCE" -> decodeReference(semantic)
            else -> null
        }
    }

    private fun decodeEpoch(semantic: Semantic): Temporal.Epoch =
        Temporal.Epoch.of(semantic.timeUnit?.let { requireTimeUnit(it, "TEMPORAL_EPOCH") } ?: TimeUnit.MILLISECONDS)

    private fun decodeMoney(semantic: Semantic): NumericFormat.Money? = runCatching {
        NumericFormat.Money.of(
            currency = semantic.currency?.takeIf(String::isNotBlank),
            currencyField = semantic.currencyField?.takeIf(String::isNotBlank),
            scale = semantic.scale,
        )
    }.getOrNull()

    private fun decodeReference(semantic: Semantic): Reference? {
        val contextName = semantic.contextName?.takeIf(String::isNotBlank) ?: return null
        val aggregateName = semantic.aggregateName?.takeIf(String::isNotBlank) ?: return null
        return Reference(
            contextName = contextName,
            aggregateName = aggregateName,
            tenantField = semantic.tenantField?.takeIf(String::isNotBlank),
        )
    }

    private fun hasDeclaredShape(fields: Map<String, Field>): Boolean =
        fields.values.any { it.kind != null || it.types.isNotEmpty() || it.items != null }

    /** Compiles [candidate]'s schema (withholding on failure) and drops any KPI that cannot resolve against it. */
    private fun validateCandidate(
        candidate: QueryDataset,
        publication: Descriptor,
        skippedIndexes: MutableSet<Int>,
    ): QueryDataset {
        candidate.declaration.compiled()
        if (candidate.metrics.isEmpty()) return candidate
        val check = DatasetMetricCheck(candidate)
        val indexByName = publication.metrics.mapIndexedNotNull { index, metric ->
            (metric.name to index).takeIf { index !in skippedIndexes }
        }.toMap()
        val runnable = mutableListOf<SemanticMetricDescriptor>()
        candidate.metrics.forEach { descriptor ->
            val refusal = check.refusal(descriptor.metric)
            if (refusal == null) {
                runnable += descriptor
            } else {
                indexByName[descriptor.name]?.let { skippedIndexes += it }
                logger.warn {
                    "Dataset [${publication.name}] skipped KPI [${descriptor.name}] that does not resolve: $refusal"
                }
            }
        }
        return if (runnable.size == candidate.metrics.size) candidate else candidate.withMetrics(runnable)
    }

    private fun applyMetrics(
        builder: QueryDatasetBuilder,
        publication: Descriptor,
        skippedIndexes: MutableSet<Int>,
    ) {
        val seenNames = HashSet<String>()
        publication.metrics.forEachIndexed { index, m ->
            val semantic = toQuerySemanticType(m.semantic)
            if (m.metric.equals("percentile", ignoreCase = true) && m.name.isNotBlank() && !m.field.isNullOrBlank()) {
                m.quantile?.let(::percentileOf)
            }
            val descriptor = try {
                toAggregationMetric(m, strictQuantile = true)?.let { agg ->
                    SemanticMetricDescriptor.of(
                        name = m.name,
                        metric = agg,
                        title = m.title,
                        description = m.description,
                        semantic = semantic,
                        group = m.group?.takeIf(String::isNotBlank),
                    )
                }
            } catch (invalid: IllegalArgumentException) {
                skippedIndexes += index
                logger.warn {
                    "Dataset [${publication.name}] skipped malformed KPI [${m.name}] (metric=${m.metric}): " +
                        invalid.message
                }
                return@forEachIndexed
            }
            when {
                descriptor == null -> {
                    skippedIndexes += index
                    logger.warn {
                        "Dataset [${publication.name}] skipped unreadable KPI [${m.name}] (metric=${m.metric})."
                    }
                }
                !seenNames.add(descriptor.name) -> {
                    skippedIndexes += index
                    logger.warn {
                        "Dataset [${publication.name}] skipped duplicate KPI [${m.name}] (metric=${m.metric})."
                    }
                }
                else -> builder.metric(descriptor)
            }
        }
    }

    private fun resolveFilter(filter: CatalogDatasetPublications.MetricFilter?): FilterExpression? {
        val f = filter ?: return MatchAllFilter
        if (f.unknownEntries().isNotEmpty()) return null
        if (f.field.isBlank()) return null
        if (f.value != null && f.values.isNotEmpty()) return null
        return when {
            f.value != null -> EqualFilter(QueryField(f.field), f.value)
            f.values.isNotEmpty() -> InFilter(QueryField(f.field), f.values)
            else -> null
        }
    }

    private fun resolvePercentile(
        metric: Metric,
        metricFilter: FilterExpression,
        strictQuantile: Boolean,
    ): AggregationMetric? {
        val f = metric.field?.takeIf(String::isNotBlank) ?: return null
        val q = metric.quantile ?: return null
        val percentile = if (strictQuantile) {
            percentileOf(q)
        } else {
            runCatching { percentileOf(q) }.getOrNull() ?: return null
        }
        return AggregationMetric.Percentile.of(
            AggregationExpression.Field.of(QueryField(f)),
            percentile,
            metric.name,
            metricFilter,
        )
    }

    /** Reads all that protects [descriptor]'s rows and values, before the rest of it: what fails here is its protection. */
    private fun requireProtectionRead(descriptor: Descriptor) {
        val fields = descriptor.schema.fields
        requireScope(descriptor.scope)
        listOfNotNull(descriptor.scope.tenant, descriptor.scope.owner, descriptor.scope.space)
            .firstOrNull { it.isNotBlank() && it !in fields }
            ?.let { throw IllegalArgumentException("The publication's scope names the undeclared field [$it].") }
        QueryDatasetScope.of(tenantless = true, accessSources = descriptor.accessSources.map(::toQueryAccessSource))
        val sensitive = fields.entries.mapNotNull { (name, field) ->
            requireFieldProtectionRead(name, field)
            name.takeIf { maskOf(name, field) != null }
        }.toSet()
        listOfNotNull(descriptor.identity, descriptor.eventTime).forEach { key ->
            require(sensitive.none { it == key || key.startsWith("$it.") || it.startsWith("$key.") }) {
                "The publication's identity or event time [$key] is sensitive, and is compared raw."
            }
        }
    }

    private fun requireFieldProtectionRead(path: String, field: Field) {
        require(field.unknownEntries().isEmpty()) {
            "Dataset field [$path] carries unsupported properties ${field.unknownEntries().keys.sorted()}."
        }
        var current = field.items
        var currentPath = "$path.items"
        while (current != null) {
            require(current.unknownEntries().isEmpty()) {
                "Dataset field [$currentPath] carries unsupported properties ${current.unknownEntries().keys.sorted()}."
            }
            require(current.sensitive == null) {
                "Dataset field [$currentPath] cannot declare sensitivity on array items."
            }
            current = current.items
            currentPath = "$currentPath.items"
        }
    }

    private fun requireScope(scope: Scope) {
        require(scope.unknownEntries().isEmpty()) {
            "The publication's scope carries unsupported properties ${scope.unknownEntries().keys.sorted()}."
        }
        val tenant = scope.tenant?.takeIf(String::isNotBlank)
        require((tenant == null) == scope.tenantless) {
            "The publication's scope names a tenant column only when it is not tenantless: " +
                "this one names ${if (tenant == null) "none and is not" else "one and is"} tenantless."
        }
    }

    private fun applyScope(builder: QueryDatasetBuilder, scope: Scope) {
        scope.tenant?.takeIf(String::isNotBlank)?.let(builder::tenant) ?: builder.tenantless()
        scope.owner?.takeIf(String::isNotBlank)?.let(builder::owner)
        scope.space?.takeIf(String::isNotBlank)?.let(builder::space)
    }

    private fun buildStorageNode(storage: Storage): ObjectNode = WowJson.mapper.createObjectNode().apply {
        storage.backend.takeIf(String::isNotBlank)?.let { put(QueryDataset.STORAGE_BACKEND, it) }
        storage.table.takeIf(String::isNotBlank)?.let { put("table", it) }
        if (storage.deduplicate.isNotBlank() && storage.deduplicate != DEDUPLICATE_NONE) {
            put("deduplicate", storage.deduplicate)
        }
    }

    private fun applyFields(builder: QueryDatasetBuilder, fields: Map<String, Field>) {
        fields.forEach { (fieldName, declared) ->
            builder.field(fieldName) { declareField(this, declared) }
            declared.group?.takeIf(String::isNotBlank)?.let { builder.fieldGroup(fieldName, it) }
            declared.exactNumber?.let { builder.exactNumber(fieldName, it) }
            maskOf(fieldName, declared)?.let { (level, mask) -> builder.sensitive(fieldName, level, mask) }
        }
    }

    /** How [declared] is protected; null only when no sensitivity block is present. */
    private fun maskOf(field: String, declared: Field): Pair<SensitivityLevel, QueryMask>? {
        val sensitive = declared.sensitive ?: return null
        require(sensitive.unknownEntries().isEmpty()) {
            "Dataset field [$field.sensitive] carries unsupported properties ${sensitive.unknownEntries().keys.sorted()}."
        }
        val level = requireNotNull(SensitivityLevel.fromWireNameOrConfidential(sensitive.level)) {
            "Dataset field [$field.sensitive.level] must be a non-blank sensitivity level."
        }
        return level to datasetMaskOf(field, sensitive.keepPrefix, sensitive.keepSuffix, sensitive.redact)
    }

    private fun declareField(builder: QueryFieldDeclarationBuilder, declared: Field) {
        declared.kind?.let(::parseKind)?.let(builder::kind)
        val types = declared.types.mapNotNull { VALUE_TYPES[it.lowercase()] }
        if (types.isNotEmpty()) builder.types(*types.toTypedArray())
        declared.nullable?.let(builder::nullable)
        declared.title?.let(builder::title)
        declared.description?.let(builder::description)
        declared.enumValues.forEach { builder.enumValue(it.value, it.description) }
        declared.items?.let { item -> builder.items { declareField(this, item) } }
        toQuerySemanticType(declared.semantic)?.let(builder::semantic)
    }

    private fun requireTimeUnit(raw: String, semanticType: String): TimeUnit =
        raw.trim().uppercase().takeIf(String::isNotEmpty)?.let { runCatching { TimeUnit.valueOf(it) }.getOrNull() }
            ?: throw IllegalArgumentException("Unknown timeUnit [$raw] for $semanticType.")

    private fun parseKind(raw: String): QueryValueKind? =
        WireNames.entryOf<QueryValueKind>(raw.lowercase())
            ?: QueryValueKind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }

    private fun toQueryAccessSource(source: AccessSource): QueryDatasetAccessSource {
        require(source.unknownEntries().isEmpty()) {
            "Access source [${source.alias}] carries unsupported properties ${source.unknownEntries().keys.sorted()}."
        }
        require(source.alias.isNotBlank() && source.context.isNotBlank() && source.aggregate.isNotBlank()) {
            "An access source of the publication has no alias, context or aggregate."
        }
        val declarative = source.policyMode == DECLARATIVE
        require(source.policyMode in POLICY_MODES && declarative == source.policyRule.isNotBlank()) {
            "Access source [${source.alias}] has a policy this node cannot apply: a declarative policy carries its " +
                "rule, and no other does."
        }
        val role = parseAccessRole(source.role, source.joinKind)
        val mode = parseAccessMode(source.accessMode)
        val ownership = WireNames.entryOf<Ownership>(source.ownership) ?: Ownership.OWNER
        val rule = source.policyRule.takeIf { declarative }?.let(AccessRuleJson::fromJson)
        return QueryDatasetAccessSource.of(
            alias = source.alias,
            aggregate = AggregateType(source.context, source.aggregate),
            role = role,
            mode = mode,
            allowUnmatched = source.allowUnmatched,
            accessColumnPrefix = source.accessColumnPrefix,
            rawAccessColumn = source.rawAccessColumn,
            dependentColumns = source.dependentColumns.toSet(),
            accessRule = rule,
            ownership = ownership,
            service = source.service.takeIf(String::isNotBlank),
        )
    }

    private fun parseAccessRole(rawRole: String, joinKind: String): DatasetAccessSourceRole =
        WireNames.entryOf<DatasetAccessSourceRole>(rawRole.lowercase())
            ?: DatasetAccessSourceRole.entries.firstOrNull { it.name.equals(rawRole, ignoreCase = true) }
            ?: if (joinKind.equals("LEFT", ignoreCase = true)) {
                DatasetAccessSourceRole.LEFT
            } else {
                DatasetAccessSourceRole.INNER
            }

    private fun parseAccessMode(rawMode: String): DatasetJoinAccessMode =
        WireNames.entryOf<DatasetJoinAccessMode>(rawMode.lowercase())
            ?: DatasetJoinAccessMode.entries.firstOrNull { it.name.equals(rawMode, ignoreCase = true) }
            ?: DatasetJoinAccessMode.RESTRICT
}
