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

package me.ahoo.wow.analytics.catalog.client

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import me.ahoo.wow.api.annotation.InternalWowApi

/*
 * The wire contract of the analytics catalog's publication feed (`GET /analytics-catalog/publications`): what the
 * catalog writes and a subscribing node reads. [PublicationCodec] is the one place that makes a dataset of it.
 *
 * A reader refuses an answer that leaves out one of the feed's own members (its channel, its cursor, whether it is
 * incremental, its list of datasets, or its `next` page token) or holds another type there: it is not the catalog's,
 * though its HTTP status is 200, and what the node serves stays as it was ([CatalogFeedReading]). Anywhere below, a
 * reader takes a member that is missing for its default, and passes over one it does not know that is `null`. One it
 * does not know that holds a value withholds the dataset wherever it could protect something or change what a value
 * means (the publication itself, its schema, storage and scope, a field, its semantic and its sensitivity, an access
 * source), leaves the KPI out on a KPI, its semantic or its filter, and is ignored elsewhere: on the feed and on a value
 * of an enumeration ([UnknownAware]). So a member added within a major version is written `null` where it says nothing,
 * and one that holds a value is written only where a node older than the catalog may refuse the dataset for it.
 */

/**
 * One page of the feed: the publications of [channel], the [cursor] to poll from next, whether the answer is
 * [incremental], the page's [datasets], and [next], the opaque cursor token to pass as `after` for the following page
 * (`null` on the final page). An incremental answer withdraws a dataset with a publication whose status is `RETIRED`,
 * which names it and holds nothing else. Every answer states all five, an empty catalog's with an empty list of
 * [datasets] and `next = null`: the defaults here are the catalog's, and a node refuses an answer without one of them.
 */
@InternalWowApi
data class PublicationFeed(
    val channel: String = "stable",
    val cursor: Long = 0L,
    val incremental: Boolean = false,
    val datasets: List<Publication> = emptyList(),
    val next: String? = null,
)

/**
 * The storage-neutral publication of one dataset version: its name `<context>.<dataset>`, what queries see of it, what
 * protects its rows and values, and where a backend reads it. The `etag` and `aggregateType` that a copy saved by an
 * earlier node holds say nothing a node reads, and are passed over.
 */
@InternalWowApi
@JsonIgnoreProperties("etag", "aggregateType")
data class Publication(
    val name: String,
    val context: String,
    val dataset: String,
    val title: String? = null,
    val description: String? = null,
    val schema: PublicationSchema = PublicationSchema(),
    val scope: PublicationScope = PublicationScope(),
    val identity: String? = null,
    val eventTime: String? = null,
    val storage: PublicationStorage = PublicationStorage(),
    /** The governed aggregates whose access policies narrow the dataset's rows. */
    val accessSources: List<PublicationAccessSource> = emptyList(),
    val metrics: List<PublicationMetric> = emptyList(),
    val catalogVersion: Int = 0,
    val channel: String = "stable",
    /**
     * `PUBLISHED`, `NEEDS_REVISION` or `RETIRED`; only `RETIRED` withdraws the dataset, and a node does not read a
     * publication of any other status.
     */
    val status: String = "PUBLISHED",
    /** Why the dataset is served unavailable; null when it serves. */
    val unavailable: String? = null,
    val tags: Set<String> = emptySet(),
    /** The time of the change that made this publication, in epoch milliseconds. */
    val updatedAt: Long = 0L,
) : UnknownAware() {
    private fun state(): List<Any?> = listOf(
        name, context, dataset, title, description, schema, scope, identity, eventTime, storage, accessSources, metrics,
        catalogVersion, channel, status, unavailable, tags, updatedAt, unknownEntries(),
    )

    override fun equals(other: Any?): Boolean = this === other || (other is Publication && state() == other.state())

    override fun hashCode(): Int = state().hashCode()
}

/**
 * The members of a message this node does not know, kept so that what they might protect is refused, not dropped; a
 * `null` one is not kept. `copy` does not carry them: a publication is decoded and saved as it was read.
 */
@InternalWowApi
abstract class UnknownAware internal constructor() {
    private val captured = LinkedHashMap<String, Any?>()

    @JsonAnySetter
    internal fun captureUnknown(name: String, value: Any?) {
        if (value != null) captured[name] = value
    }

    @JsonAnyGetter
    internal fun unknownEntries(): Map<String, Any?> = captured
}

/** The fields of a published dataset, by name. */
@InternalWowApi
data class PublicationSchema(val fields: Map<String, PublicationField> = emptyMap()) : UnknownAware() {
    private fun state(): List<Any?> = listOf(fields, unknownEntries())

    override fun equals(other: Any?): Boolean =
        this === other || (other is PublicationSchema && state() == other.state())

    override fun hashCode(): Int = state().hashCode()
}

/** One field of a published dataset, as a Wow query schema declares a field. */
@InternalWowApi
data class PublicationField(
    val kind: String? = null,
    val types: List<String> = emptyList(),
    val nullable: Boolean? = null,
    val title: String? = null,
    val description: String? = null,
    val group: String? = null,
    val exactNumber: Boolean? = null,
    val semantic: PublicationSemantic? = null,
    val enumValues: List<PublicationEnumValue> = emptyList(),
    val items: PublicationField? = null,
    /** How the field's values are protected; null when they are not. The items of an array declare none of their own. */
    val sensitive: PublicationSensitivity? = null,
) : UnknownAware() {
    private fun state(): List<Any?> = listOf(
        kind, types, nullable, title, description, group, exactNumber, semantic, enumValues, items, sensitive,
        unknownEntries(),
    )

    override fun equals(other: Any?): Boolean = this === other || (other is PublicationField && state() == other.state())

    override fun hashCode(): Int = state().hashCode()
}

/**
 * What a value means: `TEMPORAL_DATE`, `TEMPORAL_EPOCH`, `TEMPORAL_FORMATTED`, `DECIMAL`, `MONEY`, `DURATION` or
 * `REFERENCE`, with the members that type takes.
 */
@InternalWowApi
data class PublicationSemantic(
    val type: String = "",
    val contextName: String? = null,
    val aggregateName: String? = null,
    val tenantField: String? = null,
    val currency: String? = null,
    val currencyField: String? = null,
    val scale: Int? = null,
    val timeUnit: String? = null,
    val pattern: String? = null,
) : UnknownAware() {
    private fun state(): List<Any?> = listOf(
        type, contextName, aggregateName, tenantField, currency, currencyField, scale, timeUnit, pattern,
        unknownEntries(),
    )

    override fun equals(other: Any?): Boolean =
        this === other || (other is PublicationSemantic && state() == other.state())

    override fun hashCode(): Int = state().hashCode()
}

/** One value of an enumeration field. */
@InternalWowApi
data class PublicationEnumValue(
    val value: String = "",
    val description: String? = null,
)

/**
 * The protection of a field's values, at [level] (one this node does not know is read as the strongest it enforces; a
 * block with none is refused). Its mask keeps [keepPrefix] and [keepSuffix] characters, or with [redact] keeps nothing
 * of a value of any type, and then takes neither.
 */
@InternalWowApi
data class PublicationSensitivity(
    val level: String? = null,
    val keepPrefix: Int = 0,
    val keepSuffix: Int = 0,
    val redact: Boolean = false,
) : UnknownAware() {
    private fun state(): List<Any?> = listOf(level, keepPrefix, keepSuffix, redact, unknownEntries())

    override fun equals(other: Any?): Boolean =
        this === other || (other is PublicationSensitivity && state() == other.state())

    override fun hashCode(): Int = state().hashCode()
}

/** The columns that hold a row's tenant, owner and space; a [tenantless] dataset has no tenant column. */
@InternalWowApi
data class PublicationScope(
    val tenant: String? = null,
    val owner: String? = null,
    val space: String? = null,
    val tenantless: Boolean = false,
) : UnknownAware() {
    private fun state(): List<Any?> = listOf(tenant, owner, space, tenantless, unknownEntries())

    override fun equals(other: Any?): Boolean = this === other || (other is PublicationScope && state() == other.state())

    override fun hashCode(): Int = state().hashCode()
}

/** Where a dataset backend reads the dataset. */
@InternalWowApi
data class PublicationStorage(
    val backend: String = "",
    val table: String = "",
    val deduplicate: String = "NONE",
) : UnknownAware() {
    private fun state(): List<Any?> = listOf(backend, table, deduplicate, unknownEntries())

    override fun equals(other: Any?): Boolean =
        this === other || (other is PublicationStorage && state() == other.state())

    override fun hashCode(): Int = state().hashCode()
}

/**
 * One governed aggregate of a dataset: how it joins, which of the dataset's columns hold what its access policy reads,
 * and the policy. [policyMode] is empty (none), `declarative` (with its [policyRule]) or `delegated`; a node refuses a
 * publication with any other. The `attributes` a catalog compiled the policy from are passed over: a node applies the
 * policy alone.
 */
@InternalWowApi
@JsonIgnoreProperties("attributes")
data class PublicationAccessSource(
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
) : UnknownAware() {
    private fun state(): List<Any?> = listOf(
        alias, context, aggregate, joinKind, role, accessMode, allowUnmatched, accessColumnPrefix, rawAccessColumn,
        dependentColumns, ownership, policyMode, policyDigest, policyRule, service, unknownEntries(),
    )

    override fun equals(other: Any?): Boolean =
        this === other || (other is PublicationAccessSource && state() == other.state())

    override fun hashCode(): Int = state().hashCode()
}

/**
 * The filter of a KPI: [field] equals [value], or is one of [values], each a string, a number or a boolean. A node
 * leaves out a KPI whose filter has both.
 */
@InternalWowApi
data class PublicationMetricFilter(
    val field: String = "",
    val value: Any? = null,
    val values: List<Any> = emptyList(),
) : UnknownAware() {
    init {
        value?.let { requireOperand(it, "value") }
        values.forEach { requireOperand(it, "values") }
    }

    private fun requireOperand(operand: Any, member: String) {
        require(operand is String || operand is Number || operand is Boolean) {
            "A KPI filter's [$member] operand must be a string, number or boolean, got [${operand.javaClass.simpleName}]."
        }
    }

    private fun state(): List<Any?> = listOf(field, value, values, unknownEntries())

    override fun equals(other: Any?): Boolean =
        this === other || (other is PublicationMetricFilter && state() == other.state())

    override fun hashCode(): Int = state().hashCode()
}

/**
 * A KPI declared on a dataset; [metric] is `count`, `distinct_count`, `percentile` (with its [quantile] in `(0, 1)`),
 * `sum`, `avg`, `min`, `max`, `stddev` or `variance`. A node leaves out one it cannot read, one whose name another has
 * taken, and one that does not run against the schema.
 */
@InternalWowApi
data class PublicationMetric(
    val name: String = "",
    val title: String? = null,
    val description: String? = null,
    val metric: String = "",
    val field: String? = null,
    val quantile: Double? = null,
    val filter: PublicationMetricFilter? = null,
    val semantic: PublicationSemantic? = null,
    val group: String? = null,
) : UnknownAware() {
    private fun state(): List<Any?> =
        listOf(name, title, description, metric, field, quantile, filter, semantic, group, unknownEntries())

    override fun equals(other: Any?): Boolean =
        this === other || (other is PublicationMetric && state() == other.state())

    override fun hashCode(): Int = state().hashCode()
}
