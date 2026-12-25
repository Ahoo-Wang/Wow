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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetDescriptor
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSchema
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetStorage
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.CatalogDatasetPublications
import me.ahoo.wow.query.dataset.DatasetPublicationCodec
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.spi.json.WowJson
import java.security.MessageDigest
import java.util.HexFormat

/** Result of decoding a [PublishedDatasetDescriptor] through the shared [DatasetPublicationCodec]. */
internal sealed interface DecodedPublication {
    class Servable(val dataset: QueryDataset, val skippedKpis: List<String>) : DecodedPublication
    class Withheld(val reason: String, val cause: Throwable?, val protection: Boolean) : DecodedPublication
}

/**
 * Converts compiled catalog artifacts into storage-neutral [PublishedDatasetDescriptor] contracts and materializes
 * them into runtime [QueryDataset] instances through the same wire JSON decoder ([DatasetPublicationCodec]) that
 * remote hosts use.
 */
internal object PublishedDatasetDescriptors {
    private const val DIGEST_HEX_LENGTH = 16

    /**
     * Resolves the active [PublishedDatasetDescriptor] of [state] for [channel] and optional [app], or `null` when
     * the dataset is a draft, retired, or not mapped to [channel].
     */
    fun fromState(
        state: DatasetState,
        channel: String = DatasetDistribution.STABLE_CHANNEL,
        app: String? = null,
        updatedAt: Long = 0L,
    ): PublishedDatasetDescriptor? {
        if (state.status == DatasetStatus.DRAFT || state.status == DatasetStatus.RETIRED) return null
        val version = state.resolvedVersion(channel = channel, app = app) ?: return null
        val unavailable = DatasetPublicationWatcher.NEEDS_REVISION.takeIf { !state.serves() }
        return fromArtifact(
            artifact = version.artifact,
            channel = channel,
            status = state.status,
            unavailable = unavailable,
            tags = state.distribution.targets.tags,
            updatedAt = updatedAt,
        )
    }

    /** Tells a subscriber it is given this dataset no more: its name alone. */
    fun withdrawal(
        state: DatasetState,
        channel: String = DatasetDistribution.STABLE_CHANNEL,
        updatedAt: Long = 0L,
    ): PublishedDatasetDescriptor = PublishedDatasetDescriptor(
        name = AnalyticsCatalogContext.datasetIdOf(state.context, state.name),
        context = state.context,
        dataset = state.name,
        schema = PublishedDatasetSchema(emptyMap()),
        scope = DatasetScope(),
        storage = PublishedDatasetStorage(backend = "", table = ""),
        catalogVersion = 0,
        channel = channel,
        etag = "",
        status = DatasetStatus.RETIRED,
        updatedAt = updatedAt,
    )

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

    /** Decodes [descriptor] through the shared wire JSON codec ([DatasetPublicationCodec]). */
    @OptIn(InternalWowApi::class)
    fun decode(descriptor: PublishedDatasetDescriptor): DecodedPublication =
        when (val decoded = DatasetPublicationCodec.decode(WowJson.mapper.writeValueAsBytes(descriptor))) {
            is DatasetPublicationCodec.Decoded.Servable ->
                DecodedPublication.Servable(decoded.dataset, decoded.skippedKpis)
            is DatasetPublicationCodec.Decoded.Withheld ->
                DecodedPublication.Withheld(decoded.reason, decoded.cause, decoded.protection)
        }

    /** Builds an unavailable [QueryDataset] placeholder from [name] and optional [descriptor] without re-parsing JSON. */
    @OptIn(InternalWowApi::class)
    fun unavailableDataset(
        name: AggregateType,
        reason: String,
        descriptor: PublishedDatasetDescriptor? = null,
    ): QueryDataset {
        val storage = descriptor?.storage?.let {
            CatalogDatasetPublications.Storage(
                backend = it.backend,
                table = it.table,
                deduplicate = it.deduplicate,
            )
        } ?: CatalogDatasetPublications.Storage()
        return DatasetPublicationCodec.unavailableOf(name, storage, reason)
    }

    /** Materializes a storage-neutral [descriptor] into a runtime [QueryDataset], throwing if withheld. */
    fun toQueryDataset(descriptor: PublishedDatasetDescriptor): QueryDataset = when (val decoded = decode(descriptor)) {
        is DecodedPublication.Servable -> decoded.dataset
        is DecodedPublication.Withheld -> throw (
            decoded.cause as? RuntimeException ?: IllegalArgumentException(decoded.reason, decoded.cause)
            )
    }

    private fun toPublishedMetric(m: DatasetMetric): PublishedDatasetMetric = PublishedDatasetMetric(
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

    /** First 64 bits (16 hex digits) of the SHA-256 digest of [bytes]. */
    private fun digestOf(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).take(DIGEST_HEX_LENGTH)
}
