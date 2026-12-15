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

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetAccessRole
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetServingMode
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetDescriptor
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSchema
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetStorage
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.policy.AccessRuleJson
import me.ahoo.wow.query.schema.QueryFieldDeclarationBuilder
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Converts compiled catalog artifacts into storage-neutral [PublishedDatasetDescriptor] contracts and materializes
 * them into runtime [QueryDataset] instances.
 */
@OptIn(ExperimentalWowApi::class)
internal object PublishedDatasetDescriptors {
    private const val DIGEST_HEX_LENGTH = 16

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
            state.status == DatasetStatus.NEEDS_REVISION && !state.stillServing
        }
        return fromArtifact(
            artifact = version.artifact,
            channel = channel,
            status = state.status,
            servingMode = state.distribution.servingMode,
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
        servingMode: DatasetServingMode = DatasetServingMode.CATALOG_HOSTED,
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
            )
        }
        val descriptor = PublishedDatasetDescriptor(
            name = AnalyticsCatalogContext.datasetIdOf(artifact.context, artifact.name),
            context = artifact.context,
            dataset = artifact.name,
            title = artifact.title,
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
            metrics = emptyList(),
            catalogVersion = artifact.version,
            channel = channel,
            etag = "",
            status = status,
            servingMode = servingMode,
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
            descriptor.accessSources.forEach { source ->
                accessSource(toQueryAccessSource(source))
            }
            descriptor.schema.fields.forEach { (name, declared) ->
                field(name) { declareField(this, declared) }
                val sensitivity = declared.sensitive ?: return@forEach
                val level = sensitivity.level ?: return@forEach
                sensitive(name, level, QueryMask.Keep.of(sensitivity.keepPrefix, sensitivity.keepSuffix))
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
        declared.items?.let { item -> builder.items { declareField(this, item) } }
        when (val semantic = declared.semantic) {
            null -> Unit
            else -> when (semantic.type) {
                PublishedDatasetSemantic.TEMPORAL_DATE -> builder.semantic(Temporal.Date)
                PublishedDatasetSemantic.REFERENCE -> {
                    val contextName = semantic.contextName
                    val aggregateName = semantic.aggregateName
                    if (contextName != null && aggregateName != null) {
                        builder.reference(contextName, aggregateName)
                    }
                }
            }
        }
    }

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
        )
    }

    /** First 64 bits (16 hex digits) of the SHA-256 digest of [bytes]. */
    fun digestOf(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).take(DIGEST_HEX_LENGTH)
}
