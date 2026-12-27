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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasetScope
import me.ahoo.wow.query.dataset.withRunnableMetrics
import me.ahoo.wow.query.policy.AccessRuleJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode

/**
 * What [PublicationCodec.decode] makes of a publication: a dataset to serve, or one to withhold.
 *
 * No case is added within 10.x, so a `when` over it may name every case.
 */
@InternalWowApi
sealed interface DecodedPublication {
    /** The [dataset] to serve, and the names of the publication's KPIs this node could not read. */
    @InternalWowApi
    class Servable(
        val dataset: QueryDataset,
        val skippedMetrics: List<String>,
    ) : DecodedPublication

    /**
     * A publication this node cannot decode, for [reason]: a version served before it is withheld too. [protection] is
     * true when what failed protects the rows or the values, false for anything else of the publication.
     */
    @InternalWowApi
    class Withheld(
        val reason: String,
        val cause: Throwable,
        val protection: Boolean,
    ) : DecodedPublication
}

/**
 * The one conversion of a [Publication] into a dataset, for the catalog and for every node that subscribes, so both read
 * a publication alike. A node serves the newest publication or withholds the dataset: a publication whose protection,
 * time units, percentile quantiles or declaration it cannot read, or whose declared schema does not compile, is
 * [DecodedPublication.Withheld]. A KPI it cannot read or run is left out.
 */
@InternalWowApi
object PublicationCodec {
    private const val DECLARATIVE = "declarative"

    /** The access policy modes a governed aggregate exports: none, `declarative` with its rule, `delegated`. */
    private val POLICY_MODES = setOf("", DECLARATIVE, "delegated")
    private val logger = KotlinLogging.logger {}

    /** The dataset of [publication], or why it is withheld. */
    @Suppress("TooGenericExceptionCaught") // Any failure withholds the dataset: one publication never ends a sync.
    fun decode(publication: Publication): DecodedPublication {
        try {
            requireProtectionRead(publication)
        } catch (unreadable: RuntimeException) {
            val cause = unreadable as? IllegalArgumentException
                ?: IllegalArgumentException(unreadable.message, unreadable)
            val reason = cause.message ?: "Unreadable publication protection."
            return DecodedPublication.Withheld(reason, cause, protection = true)
        }
        return try {
            datasetOf(publication)
        } catch (failure: RuntimeException) {
            DecodedPublication.Withheld(failure.message ?: "Unreadable publication.", failure, protection = false)
        }
    }

    /**
     * A dataset of [name] that answers every query with [reason], holding [storage] and nothing else. It declares a
     * tenant, an owner and a space, so whoever could see the dataset is told it is unavailable, not that there is none.
     */
    fun unavailable(name: DatasetName, storage: PublicationStorage, reason: String): QueryDataset =
        QueryDataset.of(name) {
            storage(storageNodeOf(storage))
            lineage(QueryDatasetLineage.DECLARED)
            listOf("tenant_id" to ::tenant, "owner_id" to ::owner, "space_id" to ::space).forEach { (column, declare) ->
                field(column) {}
                declare(column)
            }
        }.withUnavailable(reason)

    private fun datasetOf(publication: Publication): DecodedPublication.Servable {
        // Why each KPI left out was, by its place in the publication.
        val skipped = sortedMapOf<Int, String>()
        val candidate = QueryDataset.of(publication.datasetName) {
            declareScope(publication.scope)
            publication.identity?.takeIf(String::isNotBlank)?.let(::identity)
            publication.eventTime?.takeIf(String::isNotBlank)?.let(::eventTime)
            publication.title?.let(::title)
            publication.description?.takeIf(String::isNotBlank)?.let(::description)
            if (publication.tags.isNotEmpty()) tags(publication.tags.toSortedSet())
            storage(storageNodeOf(publication.storage))
            // The catalog compiled the protection from its own lineage: a node trusts the endpoint it names for it.
            lineage(QueryDatasetLineage.DECLARED)
            publication.accessSources.forEach { accessSource(accessSourceOf(it)) }
            declareFields(publication.schema.fields)
            skipped.putAll(declareMetrics(publication.metrics))
        }
        val unavailable = publication.unavailable?.takeIf(String::isNotBlank)
        val dataset = when {
            unavailable != null -> candidate.withUnavailable(unavailable)
            // One that states no field's shape leaves them to the storage: there is nothing to compile it against.
            publication.schema.fields.values.none(::statesShape) -> candidate
            else -> candidate.withRunnableMetrics { metric, why ->
                val index = publication.metrics.indices.first {
                    it !in skipped && publication.metrics[it].name == metric.name
                }
                skipped[index] = "KPI [${metric.name}] that does not resolve: $why"
            }
        }
        skipped.values.forEach { logger.warn { "Dataset [${publication.name}] skipped $it" } }
        return DecodedPublication.Servable(dataset, skipped.keys.map { publication.metrics[it].name })
    }

    private fun statesShape(field: PublicationField): Boolean =
        field.kind != null || field.types.isNotEmpty() || field.items != null

    /** Reads all that protects the rows and the values, before the rest: what fails here is the protection. */
    private fun requireProtectionRead(publication: Publication) {
        val fields = publication.schema.fields
        val scope = publication.scope
        requireKnown(publication, "The publication")
        requireKnown(publication.schema, "The publication's schema")
        requireKnown(publication.storage, "The publication's storage")
        requireKnown(scope, "The publication's scope")
        val tenant = scope.tenant?.takeIf(String::isNotBlank)
        require((tenant == null) == scope.tenantless) {
            "The publication's scope names a tenant column only when it is not tenantless: " +
                "this one names ${if (tenant == null) "none and is not" else "one and is"} tenantless."
        }
        listOfNotNull(scope.tenant, scope.owner, scope.space)
            .firstOrNull { it.isNotBlank() && it !in fields }
            ?.let { throw IllegalArgumentException("The publication's scope names the undeclared field [$it].") }
        QueryDatasetScope.of(tenantless = true, accessSources = publication.accessSources.map(::accessSourceOf))
        val sensitive = protectedFields(fields)
        listOfNotNull(publication.identity, publication.eventTime).forEach { key ->
            require(sensitive.none { it == key || key.startsWith("$it.") || it.startsWith("$key.") }) {
                "The publication's identity or event time [$key] is sensitive, and is compared raw."
            }
        }
    }

    private fun QueryDatasetBuilder.declareScope(scope: PublicationScope) {
        scope.tenant?.takeIf(String::isNotBlank)?.let(::tenant) ?: tenantless()
        scope.owner?.takeIf(String::isNotBlank)?.let(::owner)
        scope.space?.takeIf(String::isNotBlank)?.let(::space)
    }

    private fun storageNodeOf(storage: PublicationStorage): ObjectNode = WowJson.mapper.createObjectNode().apply {
        storage.backend.takeIf(String::isNotBlank)?.let { put(QueryDataset.STORAGE_BACKEND, it) }
        storage.table.takeIf(String::isNotBlank)?.let { put("table", it) }
        if (storage.deduplicate.isNotBlank() && storage.deduplicate != PublicationStorage().deduplicate) {
            put("deduplicate", storage.deduplicate)
        }
    }

    private fun accessSourceOf(source: PublicationAccessSource): QueryDatasetAccessSource {
        requireKnown(source, "Access source [${source.alias}]")
        require(source.alias.isNotBlank() && source.context.isNotBlank() && source.aggregate.isNotBlank()) {
            "An access source of the publication has no alias, context or aggregate."
        }
        val declarative = source.policyMode == DECLARATIVE
        require(source.policyMode in POLICY_MODES && declarative == source.policyRule.isNotBlank()) {
            "Access source [${source.alias}] has a policy this node cannot apply: a declarative policy carries its " +
                "rule, and no other does."
        }
        return QueryDatasetAccessSource.of(
            alias = source.alias,
            aggregate = AggregateType(source.context, source.aggregate),
            role = roleOf(source.role, source.joinKind),
            mode = modeOf(source.accessMode),
            allowUnmatched = source.allowUnmatched,
            accessColumnPrefix = source.accessColumnPrefix,
            rawAccessColumn = source.rawAccessColumn,
            dependentColumns = source.dependentColumns.toSet(),
            accessRule = source.policyRule.takeIf { declarative }?.let(AccessRuleJson::fromJson),
            ownership = WireNames.entryOf<Ownership>(source.ownership) ?: Ownership.OWNER,
            service = source.service.takeIf(String::isNotBlank),
        )
    }

    private fun roleOf(role: String, joinKind: String): DatasetAccessSourceRole =
        WireNames.entryOf<DatasetAccessSourceRole>(role.lowercase())
            ?: DatasetAccessSourceRole.entries.firstOrNull { it.name.equals(role, ignoreCase = true) }
            ?: if (joinKind.equals("LEFT", ignoreCase = true)) {
                DatasetAccessSourceRole.LEFT
            } else {
                DatasetAccessSourceRole.INNER
            }

    private fun modeOf(mode: String): DatasetJoinAccessMode =
        WireNames.entryOf<DatasetJoinAccessMode>(mode.lowercase())
            ?: DatasetJoinAccessMode.entries.firstOrNull { it.name.equals(mode, ignoreCase = true) }
            ?: DatasetJoinAccessMode.RESTRICT
}

/** Parses [context] and [dataset] into a [DatasetName], or `null` when either is not a valid dataset name segment. */
internal fun datasetNameOrNull(context: String, dataset: String): DatasetName? = try {
    DatasetName.of(context, dataset)
} catch (_: IllegalArgumentException) {
    null
}

/** The name queries read [this] publication's dataset by. Not a member, so it is no part of the wire. */
internal val Publication.datasetName: DatasetName get() = DatasetName.of(context, dataset)
