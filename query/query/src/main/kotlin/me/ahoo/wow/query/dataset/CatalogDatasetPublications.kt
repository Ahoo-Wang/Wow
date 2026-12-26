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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.query.schema.QuerySemanticType

/**
 * Storage-neutral wire DTOs for the analytics catalog's publication feed (`GET /analytics-catalog/publications`) and
 * its on-disk Last-Known-Good (LKG) snapshot. Decoding is owned by [DatasetPublicationCodec].
 */
@InternalWowApi
@OptIn(WowSpi::class)
object CatalogDatasetPublications {
    const val DEFAULT_CHANNEL: String = "stable"
    const val STATUS_PUBLISHED: String = "PUBLISHED"
    const val STATUS_NEEDS_REVISION: String = "NEEDS_REVISION"
    const val STATUS_RETIRED: String = "RETIRED"
    const val DEDUPLICATE_NONE: String = "NONE"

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

    /**
     * Captures unrecognized non-null JSON members on wire DTOs without exposing a constructor parameter or bean
     * property that payload keys could collide with; `null` members are ignored so newer catalogs can add optional
     * fields (serializing as `null` when absent, not `false`/`0`/`[]`) without breaking older nodes. Kotlin data-class
     * `copy()` does not preserve captured entries, so wire instances parsed from JSON should not be copied before
     * decoding or LKG persistence.
     */
    @InternalWowApi
    abstract class UnknownAware internal constructor() {
        private val captured = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun captureUnknown(name: String, value: Any?) {
            if (value != null) captured[name] = value
        }

        @JsonAnyGetter
        fun unknownEntries(): Map<String, Any?> = captured
    }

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
    ) : UnknownAware() {
        private fun state(): List<Any?> = listOf(
            kind, types, nullable, title, description, group, exactNumber, semantic, enumValues, items, sensitive,
            unknownEntries(),
        )

        override fun equals(other: Any?): Boolean = this === other || (other is Field && state() == other.state())

        override fun hashCode(): Int = state().hashCode()
    }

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
        val redact: Boolean = false,
    ) : UnknownAware() {
        private fun state(): List<Any?> = listOf(level, keepPrefix, keepSuffix, redact, unknownEntries())

        override fun equals(other: Any?): Boolean = this === other || (other is Sensitivity && state() == other.state())

        override fun hashCode(): Int = state().hashCode()
    }

    @InternalWowApi
    data class Scope(
        val tenant: String? = null,
        val owner: String? = null,
        val space: String? = null,
        val tenantless: Boolean = false,
    ) : UnknownAware() {
        private fun state(): List<Any?> = listOf(tenant, owner, space, tenantless, unknownEntries())

        override fun equals(other: Any?): Boolean = this === other || (other is Scope && state() == other.state())

        override fun hashCode(): Int = state().hashCode()
    }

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
        val attributes: List<Any?> = emptyList(),
    ) : UnknownAware() {
        private fun state(): List<Any?> = listOf(
            alias, context, aggregate, joinKind, role, accessMode, allowUnmatched, accessColumnPrefix,
            rawAccessColumn, dependentColumns, ownership, policyMode, policyDigest, policyRule, service, attributes,
            unknownEntries(),
        )

        override fun equals(other: Any?): Boolean =
            this === other || (other is AccessSource && state() == other.state())

        override fun hashCode(): Int = state().hashCode()
    }

    @InternalWowApi
    data class MetricFilter(
        val field: String = "",
        val value: Any? = null,
        val values: List<Any> = emptyList(),
    ) : UnknownAware() {
        init {
            value?.let { requireScalar(it, "value") }
            values.forEach { requireScalar(it, "values") }
        }

        private fun state(): List<Any?> = listOf(field, value, values, unknownEntries())

        override fun equals(other: Any?): Boolean =
            this === other || (other is MetricFilter && state() == other.state())

        override fun hashCode(): Int = state().hashCode()

        private companion object {
            private fun requireScalar(operand: Any, slot: String) {
                require(operand is String || operand is Number || operand is Boolean) {
                    "MetricFilter [$slot] operand must be a string, number, or boolean, got [${operand.javaClass.simpleName}]."
                }
            }
        }
    }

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
    ) : UnknownAware() {
        /** Compiles this publication KPI into a `wow-query-api` [AggregationMetric], or `null` if invalid/unsupported. */
        fun toAggregationMetric(): AggregationMetric? = DatasetPublicationCodec.toAggregationMetric(this)

        private fun state(): List<Any?> = listOf(
            name, title, description, metric, field, quantile, filter, semantic, group, unknownEntries(),
        )

        override fun equals(other: Any?): Boolean = this === other || (other is Metric && state() == other.state())

        override fun hashCode(): Int = state().hashCode()
    }

    /** On-disk Last-Known-Good (LKG) publication snapshot for cold-start resilience when the catalog is unreachable. */
    @InternalWowApi
    data class LkgSnapshot(
        val channel: String = DEFAULT_CHANNEL,
        val cursor: Long = 0L,
        val savedAt: Long = 0L,
        val datasets: List<Descriptor> = emptyList(),
    )

    /** A publication this node refuses because it cannot read what protects the rows or the values. */
    @InternalWowApi
    class UnreadableProtectionException(cause: IllegalArgumentException) :
        IllegalArgumentException(cause.message, cause)

    /**
     * Decodes [descriptor] through [DatasetPublicationCodec.decode], invoking [onServable] with the resulting
     * [QueryDataset] or [onWithheld] when the publication cannot be decoded cleanly.
     */
    fun <T> decode(
        descriptor: Descriptor,
        onServable: (QueryDataset) -> T,
        onWithheld: (reason: String, cause: Throwable?, protection: Boolean) -> T,
    ): T = when (val decoded = DatasetPublicationCodec.decode(descriptor)) {
        is DatasetPublicationCodec.Decoded.Servable -> onServable(decoded.dataset)
        is DatasetPublicationCodec.Decoded.Withheld -> onWithheld(decoded.reason, decoded.cause, decoded.protection)
    }

    /**
     * Converts a storage-neutral catalog publication [descriptor] into a runtime [QueryDataset] via
     * [DatasetPublicationCodec.decode], throwing on a [DatasetPublicationCodec.Decoded.Withheld] result.
     */
    fun toQueryDataset(descriptor: Descriptor): QueryDataset =
        decode(
            descriptor,
            onServable = { it },
            onWithheld = { reason, cause, _ ->
                throw (cause as? RuntimeException ?: IllegalArgumentException(reason, cause))
            },
        )

    /** Builds a dataset of [descriptor]'s name that answers every query with [reason]. */
    fun toUnavailableDataset(descriptor: Descriptor, reason: String): QueryDataset =
        DatasetPublicationCodec.unavailableOf(descriptor, reason)

    /** Translates a wire [Semantic] into its runtime [QuerySemanticType], refusing unrecognized time units. */
    fun toQuerySemanticType(semantic: Semantic?): QuerySemanticType? =
        DatasetPublicationCodec.toQuerySemanticType(semantic)

    /** Value-free parse failure diagnostic: exception class and optional token stream location only. */
    fun parseFailureReason(failure: Throwable): String =
        DatasetPublicationCodec.parseFailureReason(failure)
}
