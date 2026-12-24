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
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.TimeUnit

/**
 * Storage-neutral wire DTOs and [QueryDataset] conversion for the analytics catalog's publication feed
 * (`GET /analytics-catalog/publications`) and its on-disk Last-Known-Good (LKG) snapshot.
 */
@InternalWowApi
@OptIn(WowSpi::class)
object CatalogDatasetPublications {
    const val DEFAULT_CHANNEL: String = "stable"
    const val STATUS_PUBLISHED: String = "PUBLISHED"
    const val STATUS_NEEDS_REVISION: String = "NEEDS_REVISION"
    const val STATUS_RETIRED: String = "RETIRED"
    const val DEDUPLICATE_NONE: String = "NONE"
    private const val DECLARATIVE = "declarative"
    private val logger = KotlinLogging.logger {}

    /** The access policy modes a governed aggregate exports: none, `declarative` with its rule, `delegated`. */
    private val POLICY_MODES = setOf("", DECLARATIVE, "delegated")

    private val VALUE_TYPES: Map<String, QueryValueType> = listOf(
        QueryValueType.STRING,
        QueryValueType.INTEGER,
        QueryValueType.DECIMAL,
        QueryValueType.BOOLEAN,
    ).associateBy { it.value }

    /** Wire envelope returned by `GET /analytics-catalog/publications`. */
    @InternalWowApi
    data class Feed(
        val channel: String = DEFAULT_CHANNEL,
        val cursor: Long = 0L,
        val incremental: Boolean = false,
        val datasets: List<Descriptor> = emptyList(),
    )

    /** Wire DTO for one active resolved dataset descriptor in the catalog publication feed. */
    @InternalWowApi
    data class Descriptor(
        val name: String,
        val context: String,
        val dataset: String,
        val title: String? = null,
        val description: String? = null,
        val schema: Schema = Schema(),
        val scope: Scope = Scope(),
        val identity: String? = null,
        val eventTime: String? = null,
        val storage: Storage = Storage(),
        val accessSources: List<AccessSource> = emptyList(),
        val metrics: List<Metric> = emptyList(),
        val catalogVersion: Int = 0,
        val channel: String = DEFAULT_CHANNEL,
        val etag: String = "",
        val status: String = STATUS_PUBLISHED,
        val unavailable: String? = null,
        val tags: Set<String> = emptySet(),
        val updatedAt: Long = 0L,
    ) {
        val aggregateType: AggregateType get() = AggregateType(context, dataset)
    }

    @InternalWowApi
    data class Schema(val fields: Map<String, Field> = emptyMap())

    @InternalWowApi
    data class EnumValue(
        val value: String = "",
        val description: String? = null,
    )

    @InternalWowApi
    data class Field(
        val kind: String? = null,
        val types: List<String> = emptyList(),
        val nullable: Boolean? = null,
        val title: String? = null,
        val description: String? = null,
        val group: String? = null,
        val exactNumber: Boolean? = null,
        val semantic: Semantic? = null,
        val enumValues: List<EnumValue> = emptyList(),
        val items: Field? = null,
        val sensitive: Sensitivity? = null,
    )

    @InternalWowApi
    data class Semantic(
        val type: String = "",
        val contextName: String? = null,
        val aggregateName: String? = null,
        val tenantField: String? = null,
        val currency: String? = null,
        val currencyField: String? = null,
        val scale: Int? = null,
        val timeUnit: String? = null,
        val pattern: String? = null,
    )

    @InternalWowApi
    data class Sensitivity(
        val level: String? = null,
        val keepPrefix: Int = 0,
        val keepSuffix: Int = 0,
    )

    @InternalWowApi
    data class Scope(
        val tenant: String? = null,
        val owner: String? = null,
        val space: String? = null,
        val tenantless: Boolean = false,
    )

    @InternalWowApi
    data class Storage(
        val backend: String = "",
        val table: String = "",
        val deduplicate: String = DEDUPLICATE_NONE,
    )

    @InternalWowApi
    data class AccessSource(
        val alias: String = "",
        val context: String = "",
        val aggregate: String = "",
        val joinKind: String = "INNER",
        val role: String = "",
        val accessMode: String = "",
        val allowUnmatched: Boolean = true,
        val accessColumnPrefix: String? = null,
        val rawAccessColumn: String? = null,
        val dependentColumns: List<String> = emptyList(),
        val ownership: String = "",
        val policyMode: String = "",
        val policyDigest: String = "",
        val policyRule: String = "",
        val service: String = "",
    )

    @InternalWowApi
    data class MetricFilter(
        val field: String = "",
        val value: String? = null,
        val values: List<String> = emptyList(),
    )

    @InternalWowApi
    data class Metric(
        val name: String = "",
        val title: String? = null,
        val description: String? = null,
        val metric: String = "",
        val field: String? = null,
        val quantile: Double? = null,
        val filter: MetricFilter? = null,
        val semantic: Semantic? = null,
        val group: String? = null,
    ) {
        /** Compiles this publication KPI into a `wow-query-api` [AggregationMetric], or `null` if invalid/unsupported. */
        fun toAggregationMetric(): AggregationMetric? {
            if (name.isBlank()) return null
            val metricFilter = resolveFilter() ?: return null
            val normalized = metric.lowercase()
            NUMERIC_FUNCTIONS[normalized]?.let { fn ->
                val f = field?.takeIf(String::isNotBlank) ?: return null
                return AggregationMetric.Numeric.of(
                    fn,
                    AggregationExpression.Field.of(QueryField(f)),
                    name,
                    metricFilter
                )
            }
            return when (normalized) {
                "count" -> AggregationMetric.Count.of(name, metricFilter)
                "distinct_count", "distinct-count" -> field?.takeIf(String::isNotBlank)?.let {
                    AggregationMetric.DistinctCount.of(
                        AggregationExpression.Field.of(QueryField(it)),
                        name,
                        metricFilter
                    )
                }
                "percentile" -> resolvePercentile(metricFilter)
                else -> null
            }
        }

        private fun resolveFilter(): FilterExpression? {
            val f = filter ?: return MatchAllFilter
            if (f.field.isBlank()) return null
            return when {
                f.value != null -> EqualFilter(QueryField(f.field), f.value)
                f.values.isNotEmpty() -> InFilter(QueryField(f.field), f.values)
                else -> null
            }
        }

        private fun resolvePercentile(metricFilter: FilterExpression): AggregationMetric? {
            val f = field?.takeIf(String::isNotBlank) ?: return null
            val q = quantile?.takeIf { it.isFinite() && it > 0.0 && it < 1.0 } ?: return null
            return AggregationMetric.Percentile.of(AggregationExpression.Field.of(QueryField(f)), q, name, metricFilter)
        }

        private companion object {
            val NUMERIC_FUNCTIONS: Map<String, AggregationFunction> = mapOf(
                "sum" to AggregationFunction.SUM,
                "avg" to AggregationFunction.AVG,
                "min" to AggregationFunction.MIN,
                "max" to AggregationFunction.MAX,
                "stddev" to AggregationFunction.STDDEV,
                "variance" to AggregationFunction.VARIANCE,
            )
        }
    }

    /** On-disk Last-Known-Good (LKG) publication snapshot for cold-start resilience when the catalog is unreachable. */
    @InternalWowApi
    data class LkgSnapshot(
        val channel: String = DEFAULT_CHANNEL,
        val cursor: Long = 0L,
        val savedAt: Long = 0L,
        val datasets: List<Descriptor> = emptyList(),
    )

    /** A publication this node refuses because it cannot read what protects the rows or the values ([toQueryDataset]). */
    @InternalWowApi
    class UnreadableProtectionException(cause: IllegalArgumentException) :
        IllegalArgumentException(cause.message, cause)

    /**
     * Converts a storage-neutral catalog publication [descriptor] into a runtime [QueryDataset]. A publication whose
     * protection this node cannot read is refused ([UnreadableProtectionException]), never served with less of it: an
     * access source without its alias, context or aggregate, or with a policy rule it cannot apply; a scope whose tenant
     * column and `tenantless` disagree, or that names a column the publication does not declare; a sensitive identity or
     * event time; a mask it cannot apply. Any other publication it cannot read is an [IllegalArgumentException]. A
     * field of a sensitivity level this node does not know is read as [SensitivityLevel.CONFIDENTIAL], as every reader
     * of `wow_catalog` reads it: masked and never compared.
     */
    fun toQueryDataset(descriptor: Descriptor): QueryDataset {
        try {
            requireProtectionRead(descriptor)
        } catch (unreadable: IllegalArgumentException) {
            throw UnreadableProtectionException(unreadable)
        }
        val dataset = QueryDataset.of(descriptor.aggregateType) {
            applyScope(this, descriptor.scope)
            descriptor.identity?.takeIf(String::isNotBlank)?.let(::identity)
            descriptor.eventTime?.takeIf(String::isNotBlank)?.let(::eventTime)
            descriptor.title?.let(::title)
            descriptor.description?.takeIf(String::isNotBlank)?.let(::description)
            if (descriptor.tags.isNotEmpty()) tags(descriptor.tags)
            storage(buildStorageNode(descriptor.storage))
            // Trusted catalog endpoint boundary: catalog compiled protection from wow_catalog lineage.
            lineage(QueryDatasetLineage.DECLARED)
            descriptor.accessSources.forEach { source -> accessSource(toQueryAccessSource(source)) }
            applyFields(this, descriptor.schema.fields)
            descriptor.metrics.forEach { m ->
                val agg = m.toAggregationMetric()
                if (agg == null) {
                    logger.warn {
                        "Dataset [${descriptor.name}] skipped unreadable KPI [${m.name}] (metric=${m.metric})."
                    }
                } else {
                    metric(
                        SemanticMetricDescriptor.of(
                            name = m.name,
                            metric = agg,
                            title = m.title,
                            description = m.description,
                            semantic = toQuerySemanticType(m.semantic),
                            group = m.group?.takeIf(String::isNotBlank),
                        ),
                    )
                }
            }
        }
        return descriptor.unavailable?.takeIf(String::isNotBlank)?.let(dataset::withUnavailable) ?: dataset
    }

    /**
     * A dataset of [descriptor]'s name that answers every query with [reason] ([QueryDataset.unavailable]), and holds
     * nothing else of the publication but its storage. It declares a tenant, an owner and a space of its
     * own, so that whoever could see the dataset sees that it is unavailable ([DatasetVisibility.DEFAULT]).
     */
    fun toUnavailableDataset(descriptor: Descriptor, reason: String): QueryDataset =
        QueryDataset.of(descriptor.aggregateType) {
            storage(buildStorageNode(descriptor.storage))
            lineage(QueryDatasetLineage.DECLARED)
            listOf("tenant_id" to ::tenant, "owner_id" to ::owner, "space_id" to ::space).forEach { (name, declare) ->
                field(name) {}
                declare(name)
            }
        }.withUnavailable(reason)

    /** Reads all that protects [descriptor]'s rows and values, before the rest of it: what fails here is its protection. */
    private fun requireProtectionRead(descriptor: Descriptor) {
        val fields = descriptor.schema.fields
        requireScope(descriptor.scope)
        listOfNotNull(descriptor.scope.tenant, descriptor.scope.owner, descriptor.scope.space)
            .firstOrNull { it.isNotBlank() && it !in fields }
            ?.let { throw IllegalArgumentException("The publication's scope names the undeclared field [$it].") }
        QueryDatasetScope.of(tenantless = true, accessSources = descriptor.accessSources.map(::toQueryAccessSource))
        val sensitive = fields.filterValues { maskOf(it) != null }.keys
        listOfNotNull(descriptor.identity, descriptor.eventTime).forEach { key ->
            require(sensitive.none { it == key || key.startsWith("$it.") || it.startsWith("$key.") }) {
                "The publication's identity or event time [$key] is sensitive, and is compared raw."
            }
        }
    }

    private fun requireScope(scope: Scope) {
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
            maskOf(declared)?.let { (level, mask) -> builder.sensitive(fieldName, level, mask) }
        }
    }

    /** How [declared] is protected; null when it is not. */
    private fun maskOf(declared: Field): Pair<SensitivityLevel, QueryMask>? {
        val sensitive = declared.sensitive ?: return null
        val raw = sensitive.level?.takeIf(String::isNotBlank) ?: return null
        // A level added within 10.x protects no more than masking: read as the strongest this node enforces.
        val level = parseSensitivityLevel(raw) ?: SensitivityLevel.CONFIDENTIAL
        return level to QueryMask.Keep.of(sensitive.keepPrefix, sensitive.keepSuffix)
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

    /** Translates a wire [Semantic] into its runtime [QuerySemanticType], or `null` when absent/unrecognized. */
    fun toQuerySemanticType(semantic: Semantic?): QuerySemanticType? {
        if (semantic == null) return null
        return when (semantic.type.uppercase()) {
            "TEMPORAL_DATE", "TEMPORAL-DATE" -> Temporal.Date
            "TEMPORAL_EPOCH", "TEMPORAL-EPOCH" -> Temporal.Epoch.of(
                parseTimeUnit(semantic.timeUnit) ?: TimeUnit.MILLISECONDS
            )
            "TEMPORAL_FORMATTED", "TEMPORAL-FORMATTED" ->
                semantic.pattern?.takeIf(String::isNotBlank)?.let(Temporal.Formatted::of)
            "DECIMAL" -> semantic.scale?.let(NumericFormat::Decimal)
            "MONEY" -> runCatching {
                NumericFormat.Money.of(
                    currency = semantic.currency?.takeIf(String::isNotBlank),
                    currencyField = semantic.currencyField?.takeIf(String::isNotBlank),
                    scale = semantic.scale,
                )
            }.getOrNull()
            "DURATION" -> parseTimeUnit(semantic.timeUnit)?.let(::TimeSpan)
            "REFERENCE" -> {
                val contextName = semantic.contextName
                val aggregateName = semantic.aggregateName
                if (!contextName.isNullOrBlank() && !aggregateName.isNullOrBlank()) {
                    Reference(
                        contextName = contextName,
                        aggregateName = aggregateName,
                        tenantField = semantic.tenantField?.takeIf(String::isNotBlank),
                    )
                } else {
                    null
                }
            }
            else -> null
        }
    }

    private fun parseTimeUnit(raw: String?): TimeUnit? =
        raw?.uppercase()?.let { runCatching { TimeUnit.valueOf(it) }.getOrNull() }

    private fun parseKind(raw: String): QueryValueKind? =
        WireNames.entryOf<QueryValueKind>(raw.lowercase())
            ?: QueryValueKind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }

    private fun parseSensitivityLevel(raw: String): SensitivityLevel? =
        WireNames.entryOf<SensitivityLevel>(raw.lowercase())
            ?: SensitivityLevel.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }

    private fun toQueryAccessSource(source: AccessSource): QueryDatasetAccessSource {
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
        DatasetAccessSourceRole.entries.firstOrNull { it.name.equals(rawRole, ignoreCase = true) }
            ?: if (joinKind.equals("LEFT", ignoreCase = true)) {
                DatasetAccessSourceRole.LEFT
            } else {
                DatasetAccessSourceRole.INNER
            }

    private fun parseAccessMode(rawMode: String): DatasetJoinAccessMode =
        DatasetJoinAccessMode.entries.firstOrNull { it.name.equals(rawMode, ignoreCase = true) }
            ?: DatasetJoinAccessMode.RESTRICT
}
