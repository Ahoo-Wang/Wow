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

@file:OptIn(ExperimentalWowApi::class)

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.client.DecodedPublication
import me.ahoo.wow.analytics.catalog.client.Publication
import me.ahoo.wow.analytics.catalog.client.PublicationAccessSource
import me.ahoo.wow.analytics.catalog.client.PublicationCodec
import me.ahoo.wow.analytics.catalog.client.PublicationField
import me.ahoo.wow.analytics.catalog.client.PublicationMetric
import me.ahoo.wow.analytics.catalog.client.PublicationMetricFilter
import me.ahoo.wow.analytics.catalog.client.PublicationSchema
import me.ahoo.wow.analytics.catalog.client.PublicationScope
import me.ahoo.wow.analytics.catalog.client.PublicationSemantic
import me.ahoo.wow.analytics.catalog.client.PublicationStorage
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.QueryDataset

/**
 * The publications of the catalog's compiled datasets, as its nodes and the services that subscribe read them: each is
 * decoded by the one [PublicationCodec].
 */
@OptIn(InternalWowApi::class)
internal object PublishedDatasetDescriptors {
    private const val CLICKHOUSE_BACKEND = "clickhouse"

    /**
     * The publication of [state] for [channel] and optional [app], or `null` when the dataset is a draft, retired, or
     * not mapped to [channel]. It is unavailable when the version they give is served no more ([DatasetState.serves])
     * or no query node could read it ([unreadable]), whatever another channel gives.
     */
    fun fromState(
        state: DatasetState,
        channel: String = DatasetDistribution.STABLE_CHANNEL,
        app: String? = null,
        updatedAt: Long = 0L,
    ): Publication? {
        if (state.status == DatasetStatus.DRAFT || state.status == DatasetStatus.RETIRED) return null
        val version = state.resolvedVersion(channel = channel, app = app) ?: return null
        val artifact = version.artifact
        val unavailable = DatasetPublicationWatcher.NEEDS_REVISION
            .takeIf { !state.serves(artifact.version) || unreadable(artifact).isNotEmpty() }
        return fromArtifact(
            artifact = artifact,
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
    ): Publication = Publication(
        name = AnalyticsCatalogContext.datasetIdOf(state.context, state.name),
        context = state.context,
        dataset = state.name,
        schema = PublicationSchema(emptyMap()),
        scope = PublicationScope(),
        storage = PublicationStorage(),
        channel = channel,
        status = DatasetStatus.RETIRED.name,
        updatedAt = updatedAt,
    )

    /** The publication of a compiled [artifact]: none of its `ddl`, `select` or warehouse column types. */
    fun fromArtifact(
        artifact: DatasetArtifact,
        channel: String = DatasetDistribution.STABLE_CHANNEL,
        status: DatasetStatus = DatasetStatus.PUBLISHED,
        unavailable: String? = null,
        tags: Set<String> = emptySet(),
        updatedAt: Long = 0L,
    ): Publication {
        val types = artifact.columns.associate { it.name to it.type }
        val scope = artifact.scope
        val fieldNames = (listOfNotNull(scope.tenant, scope.owner, scope.space) + artifact.fields.map { it.name })
            .distinct()
        val fields = linkedMapOf<String, PublicationField>()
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
        return Publication(
            name = AnalyticsCatalogContext.datasetIdOf(artifact.context, artifact.name),
            context = artifact.context,
            dataset = artifact.name,
            title = artifact.title,
            description = artifact.description,
            schema = PublicationSchema(fields),
            scope = PublicationScope(scope.tenant, scope.owner, scope.space, scope.tenantless),
            identity = artifact.identity,
            eventTime = artifact.eventTime,
            storage = PublicationStorage(backend = CLICKHOUSE_BACKEND, table = "${artifact.database}.${artifact.view}"),
            accessSources = artifact.accessSources.map(::toPublication),
            metrics = artifact.metrics.map(::toPublication),
            catalogVersion = artifact.version,
            channel = channel,
            status = status.name,
            unavailable = unavailable,
            tags = tags.toSortedSet(),
            updatedAt = updatedAt,
        )
    }

    /** The dataset of [publication], throwing what withheld it. */
    fun toQueryDataset(publication: Publication): QueryDataset =
        when (val decoded = PublicationCodec.decode(publication)) {
            is DecodedPublication.Servable -> decoded.dataset
            is DecodedPublication.Withheld -> throw decoded.cause
        }

    /**
     * Why a query node withholds the publication of [artifact], whose columns are known; empty when it serves it. A KPI
     * the node leaves out does not keep it from serving the rest.
     */
    fun unreadable(artifact: DatasetArtifact): List<String> =
        when (val decoded = PublicationCodec.decode(fromArtifact(artifact))) {
            is DecodedPublication.Servable -> emptyList()
            is DecodedPublication.Withheld -> listOf(decoded.reason)
        }

    /** What [semantic] says of a value, as a publication states it. */
    fun toPublication(semantic: DatasetColumnSemantic): PublicationSemantic = PublicationSemantic(
        type = semantic.type,
        contextName = semantic.contextName,
        aggregateName = semantic.aggregateName,
        tenantField = semantic.tenantField,
        currency = semantic.currency,
        currencyField = semantic.currencyField,
        scale = semantic.scale,
        timeUnit = semantic.timeUnit,
        pattern = semantic.pattern,
    )

    /** A source's access policy, without the attributes it was compiled from: a node applies the policy alone. */
    private fun toPublication(source: PublishedDatasetAccessSource): PublicationAccessSource = PublicationAccessSource(
        alias = source.alias,
        context = source.context,
        aggregate = source.aggregate,
        joinKind = source.joinKind.name,
        role = source.role.name,
        accessMode = source.accessMode.name,
        allowUnmatched = source.allowUnmatched,
        accessColumnPrefix = source.accessColumnPrefix,
        rawAccessColumn = source.rawAccessColumn,
        dependentColumns = source.dependentColumns,
        ownership = source.ownership,
        policyMode = source.policyMode,
        policyDigest = source.policyDigest,
        policyRule = source.policyRule,
        service = source.service,
    )

    private fun toPublication(metric: DatasetMetric): PublicationMetric = PublicationMetric(
        name = metric.name,
        title = metric.title,
        description = metric.description,
        metric = metric.kind.name.lowercase(),
        field = metric.field,
        quantile = metric.quantile,
        filter = metric.filter?.let { PublicationMetricFilter(it.field, it.value, it.values) },
        semantic = metric.semantic?.let(::toPublication),
        group = metric.group,
    )
}
