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

package me.ahoo.wow.analytics.catalog.server

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetAccessRole
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetDescriptor
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSchema
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetStorage
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.policy.AccessRuleJson
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryFieldDeclarationBuilder
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/**
 * Converts compiled catalog artifacts into storage-neutral [PublishedDatasetDescriptor] contracts and materializes
 * them into runtime [QueryDataset] instances.
 */
internal object PublishedDatasetDescriptors {
    private const val DIGEST_HEX_LENGTH = 16
    private val logger = KotlinLogging.logger {}

    /**
     * Resolves the active [PublishedDatasetDescriptor] of [state] for [channel] and optional [app], or `null` when
     * the dataset has never been published or is not mapped to [channel].
     */
    fun fromState(
        state: DatasetState,
        channel: String = DatasetDistribution.STABLE_CHANNEL,
        app: String? = null,
        updatedAt: Long = 0L,
    ): PublishedDatasetDescriptor? {
        if (state.status == DatasetStatus.DRAFT) return null
        val version = state.resolvedVersion(channel = channel, app = app)
            ?: state.published().takeIf { state.status == DatasetStatus.RETIRED }
            ?: return null
        val unavailable = DatasetPublicationWatcher.NEEDS_REVISION.takeIf {
            state.status != DatasetStatus.RETIRED && !state.serves(version.artifact)
        }
        return fromArtifact(
            artifact = version.artifact,
            channel = channel,
            status = state.status,
            unavailable = unavailable,
            tags = state.distribution.targets.tags,
            updatedAt = updatedAt,
        )
    }

    /**
     * Builds a storage-neutral [PublishedDatasetDescriptor] from a compiled [artifact], stripping ClickHouse physical
     * `ddl`, `select`, and raw warehouse column type strings.
     */
    fun fromArtifact(
        artifact: DatasetArtifact,
        channel: String = DatasetDistribution.STABLE_CHANNEL,
        status: DatasetStatus = DatasetStatus.PUBLISHED,
        unavailable: String? = null,
        tags: Set<String> = emptySet(),
        updatedAt: Long = 0L,
    ): PublishedDatasetDescriptor {
        val types = artifact.columns.associate { it.name to it.type }
        val scope = artifact.scope
        val fieldNames = (listOfNotNull(scope.tenant, scope.owner, scope.space) + artifact.fields.map { it.name })
            .distinct()
        val fields = linkedMapOf<String, PublishedDatasetField>()
        for (name in fieldNames) {
            val column = artifact.fields.firstOrNull { it.name == name }
            fields[name] = ClickHouseDatasetColumns.toField(
                type = types[name],
                title = column?.title,
                sensitivity = column?.sensitivity,
                reference = column?.reference,
                description = column?.description,
                group = column?.group,
                explicitSemantic = column?.semantic,
                enumValues = column?.enumValues.orEmpty(),
                exactNumber = column?.exactNumber,
            )
        }
        val publishedMetrics = artifact.metrics.map(::toPublishedMetric)
        val descriptor = PublishedDatasetDescriptor(
            name = AnalyticsCatalogContext.datasetIdOf(artifact.context, artifact.name),
            context = artifact.context,
            dataset = artifact.name,
            title = artifact.title,
            description = artifact.description,
            schema = PublishedDatasetSchema(fields),
            scope = scope,
            identity = artifact.identity,
            eventTime = artifact.eventTime,
            storage = PublishedDatasetStorage(
                backend = PublishedDatasetStorage.CLICKHOUSE_BACKEND,
                table = "${artifact.database}.${artifact.view}",
                deduplicate = PublishedDatasetStorage.DEDUPLICATE_NONE,
            ),
            accessSources = artifact.accessSources,
            metrics = publishedMetrics,
            catalogVersion = artifact.version,
            channel = channel,
            etag = "",
            status = status,
            unavailable = unavailable,
            tags = tags.toSortedSet(),
            updatedAt = updatedAt,
        )
        val digest = digestOf(WowJson.mapper.writeValueAsBytes(descriptor.copy(updatedAt = 0L)))
        return descriptor.copy(etag = "${artifact.version}-$digest")
    }

    /** Materializes a storage-neutral [descriptor] into a runtime [QueryDataset] with declared catalog lineage. */
    @OptIn(WowSpi::class)
    fun toQueryDataset(descriptor: PublishedDatasetDescriptor): QueryDataset =
        QueryDataset.of(AggregateType(descriptor.context, descriptor.dataset)) {
            val scope = descriptor.scope
            scope.tenant?.let { tenant(it) } ?: tenantless()
            scope.owner?.let { owner(it) }
            scope.space?.let { space(it) }
            descriptor.identity?.let { identity(it) }
            descriptor.eventTime?.let { eventTime(it) }
            descriptor.title?.let { title(it) }
            descriptor.description?.takeIf(String::isNotBlank)?.let(::description)
            if (descriptor.tags.isNotEmpty()) tags(descriptor.tags)
            storage(
                WowJson.mapper.createObjectNode().apply {
                    put("table", descriptor.storage.table)
                    if (descriptor.storage.deduplicate != PublishedDatasetStorage.DEDUPLICATE_NONE) {
                        put("deduplicate", descriptor.storage.deduplicate)
                    }
                },
            )
            // Protection is compiled from wow_catalog's lineage, where loosening takes an approver.
            lineage(QueryDatasetLineage.DECLARED)
            descriptor.accessSources.forEach { source -> accessSource(toQueryAccessSource(source)) }
            applyFields(this, descriptor.schema.fields)
            descriptor.metrics.forEach { m ->
                val semanticMetric = toSemanticMetric(m)
                if (semanticMetric == null) {
                    logger.warn {
                        "Dataset [${descriptor.name}] skipped unreadable KPI [${m.name}] (metric=${m.metric})."
                    }
                } else {
                    metric(semanticMetric)
                }
            }
        }

    private fun applyFields(
        builder: me.ahoo.wow.query.dataset.QueryDatasetBuilder,
        fields: Map<String, PublishedDatasetField>,
    ) {
        fields.forEach { (name, declared) ->
            builder.field(name) { declareField(this, declared) }
            declared.group?.takeIf(String::isNotBlank)?.let { builder.fieldGroup(name, it) }
            declared.exactNumber?.let { builder.exactNumber(name, it) }
            val sensitivity = declared.sensitive ?: return@forEach
            val level = sensitivity.level ?: return@forEach
            builder.sensitive(name, level, QueryMask.Keep.of(sensitivity.keepPrefix, sensitivity.keepSuffix))
        }
    }

    private val VALUE_TYPES: Map<String, QueryValueType> = listOf(
        QueryValueType.STRING,
        QueryValueType.INTEGER,
        QueryValueType.DECIMAL,
        QueryValueType.BOOLEAN,
    ).associateBy { it.value }

    private fun declareField(builder: QueryFieldDeclarationBuilder, declared: PublishedDatasetField) {
        declared.kind?.let { builder.kind(it) }
        val valueTypes = declared.types.mapNotNull { VALUE_TYPES[it] }
        if (valueTypes.isNotEmpty()) {
            builder.types(*valueTypes.toTypedArray())
        }
        declared.nullable?.let { builder.nullable(it) }
        declared.title?.let { builder.title(it) }
        declared.description?.let { builder.description(it) }
        declared.enumValues.forEach { builder.enumValue(it.value, it.description) }
        declared.items?.let { item -> builder.items { declareField(this, item) } }
        applySemantic(builder, declared.semantic)
    }

    private fun toPublishedMetric(
        m: me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric,
    ): PublishedDatasetMetric = PublishedDatasetMetric(
        name = m.name,
        title = m.title,
        description = m.description,
        metric = m.kind.name.lowercase(),
        field = m.field,
        quantile = m.quantile,
        filter = m.filter,
        semantic = m.semantic?.let(PublishedDatasetSemantic::from),
        group = m.group,
    )

    private fun applySemantic(builder: QueryFieldDeclarationBuilder, semantic: PublishedDatasetSemantic?) {
        if (semantic == null) return
        if (semantic.type.equals(PublishedDatasetSemantic.REFERENCE, ignoreCase = true)) {
            applyReferenceSemantic(builder, semantic)
        } else {
            resolveSemanticType(semantic)?.let(builder::semantic)
        }
    }

    private fun applyReferenceSemantic(builder: QueryFieldDeclarationBuilder, semantic: PublishedDatasetSemantic) {
        val contextName = semantic.contextName
        val aggregateName = semantic.aggregateName
        if (!contextName.isNullOrBlank() && !aggregateName.isNullOrBlank()) {
            builder.reference(contextName, aggregateName, semantic.tenantField?.takeIf(String::isNotBlank))
        }
    }

    private val NUMERIC_METRIC_FUNCTIONS: Map<String, AggregationFunction> = mapOf(
        "sum" to AggregationFunction.SUM,
        "avg" to AggregationFunction.AVG,
        "min" to AggregationFunction.MIN,
        "max" to AggregationFunction.MAX,
        "stddev" to AggregationFunction.STDDEV,
        "variance" to AggregationFunction.VARIANCE,
    )

    private fun toSemanticMetric(metric: PublishedDatasetMetric): SemanticMetricDescriptor? {
        if (metric.name.isBlank()) return null
        val filter = resolveMetricFilter(metric.filter) ?: return null
        val agg = resolveAggregationMetric(metric, filter) ?: return null
        return SemanticMetricDescriptor.of(
            name = metric.name,
            metric = agg,
            title = metric.title,
            description = metric.description,
            semantic = metric.semantic?.let(::resolveSemanticType),
            group = metric.group?.takeIf(String::isNotBlank),
        )
    }

    private fun resolveMetricFilter(filter: me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricFilter?): FilterExpression? {
        val f = filter ?: return MatchAllFilter
        if (f.field.isBlank()) return null
        return when {
            f.value != null -> EqualFilter.of(QueryField(f.field), f.value!!)
            f.values.isNotEmpty() -> InFilter.of(QueryField(f.field), f.values)
            else -> null
        }
    }

    private fun resolveAggregationMetric(metric: PublishedDatasetMetric, filter: FilterExpression): AggregationMetric? {
        val normalized = metric.metric.lowercase()
        NUMERIC_METRIC_FUNCTIONS[normalized]?.let { fn ->
            val field = metric.field?.takeIf(String::isNotBlank) ?: return null
            return AggregationMetric.Numeric.of(
                fn,
                AggregationExpression.Field.of(QueryField(field)),
                metric.name,
                filter
            )
        }
        return when (normalized) {
            "count" -> AggregationMetric.Count.of(metric.name, filter)
            "distinct_count", "distinct-count" -> metric.field?.takeIf(String::isNotBlank)?.let { field ->
                AggregationMetric.DistinctCount.of(
                    AggregationExpression.Field.of(QueryField(field)),
                    metric.name,
                    filter
                )
            }
            "percentile" -> {
                val field = metric.field?.takeIf(String::isNotBlank) ?: return null
                val q = metric.quantile?.takeIf { it.isFinite() && it > 0.0 && it < 1.0 } ?: return null
                AggregationMetric.Percentile.of(
                    AggregationExpression.Field.of(QueryField(field)),
                    q,
                    metric.name,
                    filter
                )
            }
            else -> null
        }
    }

    private fun resolveSemanticType(semantic: PublishedDatasetSemantic): QuerySemanticType? = when (semantic.type.uppercase()) {
        PublishedDatasetSemantic.TEMPORAL_DATE, "TEMPORAL-DATE" -> Temporal.Date
        PublishedDatasetSemantic.TEMPORAL_EPOCH, "TEMPORAL-EPOCH" ->
            Temporal.Epoch.of(parseTimeUnit(semantic.timeUnit) ?: TimeUnit.MILLISECONDS)
        PublishedDatasetSemantic.TEMPORAL_FORMATTED, "TEMPORAL-FORMATTED" ->
            semantic.pattern?.takeIf(String::isNotBlank)?.let(Temporal.Formatted::of)
        PublishedDatasetSemantic.DECIMAL -> semantic.scale?.let { scale ->
            decodeSemantic(WowJson.mapper.createObjectNode().put("type", "decimal").put("scale", scale), "decimal")
        }
        PublishedDatasetSemantic.MONEY -> decodeMoneySemantic(semantic)
        PublishedDatasetSemantic.DURATION -> semantic.timeUnit?.lowercase()?.let { unit ->
            decodeSemantic(WowJson.mapper.createObjectNode().put("type", "duration").put("timeUnit", unit), "integer")
        }
        else -> null
    }

    private fun decodeMoneySemantic(semantic: PublishedDatasetSemantic): QuerySemanticType? {
        val node = WowJson.mapper.createObjectNode().put("type", "money")
        semantic.currency?.let { node.put("currency", it) }
        semantic.currencyField?.let { node.put("currencyField", it) }
        val resolvedScale = semantic.scale ?: semantic.currency?.let {
            runCatching { java.util.Currency.getInstance(it).defaultFractionDigits }.getOrNull()
        }
        if (resolvedScale != null) node.put("scale", resolvedScale)
        return decodeSemantic(node, "decimal")
    }

    private fun decodeSemantic(node: ObjectNode, valueType: String): QuerySemanticType? {
        val doc = WowJson.mapper.createObjectNode().apply {
            putObject("scope").put("tenantless", true)
            putObject("storage").put("table", "t")
            putObject("fields").putObject("v").apply {
                putArray("types").add(valueType)
                set("semantic", node)
            }
        }
        val parsed = runCatching {
            QueryDataset.parse(AggregateType("catalog", "semantic"), WowJson.mapper.writeValueAsString(doc))
        }.getOrNull() ?: return null
        val field = parsed.declaration.fields.values.singleOrNull() ?: return null
        return (field.semanticType as? DeclarationValue.Set)?.value
    }

    private fun parseTimeUnit(raw: String?): TimeUnit? =
        raw?.uppercase()?.let { runCatching { TimeUnit.valueOf(it) }.getOrNull() }

    /** Converts a catalog [PublishedDatasetAccessSource] into a runtime [QueryDatasetAccessSource]. */
    @OptIn(WowSpi::class)
    private fun toQueryAccessSource(source: PublishedDatasetAccessSource): QueryDatasetAccessSource {
        val role = when (source.role) {
            DatasetAccessRole.PRIMARY -> DatasetAccessSourceRole.PRIMARY
            DatasetAccessRole.INNER -> DatasetAccessSourceRole.INNER
            DatasetAccessRole.LEFT -> DatasetAccessSourceRole.LEFT
        }
        val mode = when (source.accessMode) {
            JoinAccessMode.MASK_COLUMNS -> DatasetJoinAccessMode.MASK_COLUMNS
            JoinAccessMode.RESTRICT -> DatasetJoinAccessMode.RESTRICT
            JoinAccessMode.REFERENCE_ONLY -> DatasetJoinAccessMode.REFERENCE_ONLY
        }
        val ownership = WireNames.entryOf<Ownership>(source.ownership) ?: Ownership.OWNER
        val rule = source.policyRule.takeIf { it.isNotBlank() && source.policyMode == "declarative" }
            ?.let(AccessRuleJson::fromJson)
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

    /** First 64 bits (16 hex digits) of the SHA-256 digest of [bytes]. */
    private fun digestOf(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).take(DIGEST_HEX_LENGTH)
}
