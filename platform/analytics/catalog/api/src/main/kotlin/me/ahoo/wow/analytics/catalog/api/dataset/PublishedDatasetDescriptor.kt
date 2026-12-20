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

package me.ahoo.wow.analytics.catalog.api.dataset

import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.api.query.QueryValueKind

/**
 * Storage-neutral distribution contract for one active resolved dataset version.
 *
 * Strips ClickHouse physical artifacts (`ddl`, `select`, raw warehouse `SourceColumn` type strings) so host
 * subscribers can consume the wire JSON cleanly without depending on ClickHouse or catalog domain modules.
 */
data class PublishedDatasetDescriptor(
    /** Dataset id `<context>.<dataset>`, the name queries read it by. */
    val name: String,
    /** Bounded context of the dataset. */
    val context: String,
    /** Dataset name within [context]. */
    val dataset: String,
    /** Human-readable title, if configured. */
    val title: String? = null,
    /** Human-readable description, if configured. */
    val description: String? = null,
    /** Storage-neutral query schema declaration of the dataset's fields. */
    val schema: PublishedDatasetSchema,
    /** Row scope columns (`tenant`/`owner`/`space`/`tenantless`). */
    val scope: DatasetScope,
    /** Row identity column name, if declared. */
    val identity: String? = null,
    /** Event time column name, if declared. */
    val eventTime: String? = null,
    /** Backend-neutral physical storage binding (`backend`, `table`, `deduplicate`). */
    val storage: PublishedDatasetStorage,
    /** Governed source access bindings for cross-aggregate policy enforcement. */
    val accessSources: List<PublishedDatasetAccessSource> = emptyList(),
    /** Pre-declared semantic KPI metrics of the dataset. */
    val metrics: List<PublishedDatasetMetric> = emptyList(),
    /** Compiled dataset version number served for this descriptor. */
    val catalogVersion: Int,
    /** Effective distribution channel resolved for this descriptor (e.g. `stable`, `canary`). */
    val channel: String,
    /** Stable content entity tag for this descriptor (`"<catalogVersion>-<digest>"`). */
    val etag: String,
    /** Lifecycle status (`PUBLISHED`, `NEEDS_REVISION`, `RETIRED`). */
    val status: DatasetStatus,
    /** Serving mode (`CATALOG_HOSTED` or `APP_EMBEDDED`). */
    val servingMode: DatasetServingMode = DatasetServingMode.CATALOG_HOSTED,
    /** Non-null reason when the dataset is served unavailable (e.g. `"needs revision"`). */
    val unavailable: String? = null,
    /** Tags attached to this dataset's distribution targets. */
    val tags: Set<String> = emptySet(),
    /** Snapshot commit timestamp (epoch millis) used for incremental cursor tracking. */
    val updatedAt: Long = 0L,
)

/**
 * Storage-neutral schema of a published dataset: maps each field name to its [PublishedDatasetField].
 */
data class PublishedDatasetSchema(
    val fields: Map<String, PublishedDatasetField>,
)

/**
 * Storage-neutral declaration of one field of a published dataset, aligned with Wow's query schema declaration
 * (`kind`, `types`, `nullable`, `semantic`, `items`, `title`, `description`, `sensitive`).
 */
data class PublishedDatasetField(
    val kind: QueryValueKind? = null,
    val types: List<String> = emptyList(),
    val nullable: Boolean? = null,
    val title: String? = null,
    val description: String? = null,
    val group: String? = null,
    val exactNumber: Boolean? = null,
    val semantic: PublishedDatasetSemantic? = null,
    val enumValues: List<DatasetEnumValue> = emptyList(),
    val items: PublishedDatasetField? = null,
    val sensitive: DatasetSensitivity? = null,
)

/**
 * Storage-neutral semantic annotation matching Wow's `QuerySemanticType` wire format:
 * `TEMPORAL_DATE`, `TEMPORAL_EPOCH`, `TEMPORAL_FORMATTED`, `DECIMAL`, `MONEY`, `DURATION`, and `REFERENCE`.
 */
data class PublishedDatasetSemantic(
    val type: String,
    val contextName: String? = null,
    val aggregateName: String? = null,
    val tenantField: String? = null,
    val currency: String? = null,
    val currencyField: String? = null,
    val scale: Int? = null,
    val timeUnit: String? = null,
    val pattern: String? = null,
) {
    companion object {
        const val TEMPORAL_DATE: String = DatasetColumnSemantic.TEMPORAL_DATE
        const val TEMPORAL_EPOCH: String = DatasetColumnSemantic.TEMPORAL_EPOCH
        const val TEMPORAL_FORMATTED: String = DatasetColumnSemantic.TEMPORAL_FORMATTED
        const val DECIMAL: String = DatasetColumnSemantic.DECIMAL
        const val MONEY: String = DatasetColumnSemantic.MONEY
        const val DURATION: String = DatasetColumnSemantic.DURATION
        const val REFERENCE: String = DatasetColumnSemantic.REFERENCE

        @JvmField
        val DATE: PublishedDatasetSemantic = PublishedDatasetSemantic(type = TEMPORAL_DATE)

        fun reference(
            contextName: String,
            aggregateName: String,
            tenantField: String? = null,
        ): PublishedDatasetSemantic = PublishedDatasetSemantic(
            type = REFERENCE,
            contextName = contextName,
            aggregateName = aggregateName,
            tenantField = tenantField,
        )

        fun from(semantic: DatasetColumnSemantic): PublishedDatasetSemantic = PublishedDatasetSemantic(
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
    }
}

/** Backend-neutral physical storage reference for a published dataset. */
data class PublishedDatasetStorage(
    val backend: String,
    val table: String,
    val deduplicate: String = DEDUPLICATE_NONE,
) {
    companion object {
        const val CLICKHOUSE_BACKEND: String = "clickhouse"
        const val DEDUPLICATE_NONE: String = "NONE"
        const val DEDUPLICATE_FINAL: String = "FINAL"
    }
}

/** Role a governed aggregate source plays in a compiled wide-table dataset. */
enum class DatasetAccessRole {
    /** Principal subject table of the dataset. */
    PRIMARY,

    /** Joined via `INNER JOIN`. */
    INNER,

    /** Joined via `LEFT JOIN`. */
    LEFT,
}

/**
 * Governed aggregate source participating in a dataset, carrying its join semantics, hidden access column prefix,
 * dependent exposed columns, and optional Layer 1 declarative policy metadata for query-node access enforcement.
 */
data class PublishedDatasetAccessSource(
    val alias: String,
    val context: String,
    val aggregate: String,
    val joinKind: DatasetJoinKind = DatasetJoinKind.INNER,
    val role: DatasetAccessRole = DatasetAccessRole.INNER,
    val accessMode: JoinAccessMode = JoinAccessMode.RESTRICT,
    val allowUnmatched: Boolean = true,
    val accessColumnPrefix: String? = null,
    val rawAccessColumn: String? = null,
    val attributes: List<SourceAccessAttribute> = emptyList(),
    val dependentColumns: List<String> = emptyList(),
    val ownership: String = "",
    val policyMode: String = "",
    val policyDigest: String = "",
    val policyRule: String = "",
    val service: String = "",
)

/** Pre-declared semantic KPI metric attached to a dataset. */
data class PublishedDatasetMetric(
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val metric: String,
    val field: String? = null,
    val quantile: Double? = null,
    val filter: DatasetMetricFilter? = null,
    val semantic: PublishedDatasetSemantic? = null,
    val group: String? = null,
)

/**
 * Minimal publication change notification emitted over `GET /analytics-catalog/publications/events` (SSE) to wake
 * host subscribers for an immediate incremental pull.
 */
data class DatasetPublicationNotification(
    val name: String,
    val channel: String,
    val catalogVersion: Int,
    val status: DatasetStatus,
)

/**
 * Incremental publication feed returned by `GET /analytics-catalog/publications`.
 *
 * Carries only the active resolved [PublishedDatasetDescriptor] per matching dataset (never `DatasetState.versions`
 * full history), the effective [channel], the monotonic [cursor] for subsequent `since` polling, and whether this
 * response is [incremental]: the changes since the cursor given and those shortly before it, so a subscriber meets a
 * change again and applies it as none.
 */
data class PublishedDatasetFeed(
    val channel: String,
    val cursor: Long,
    val incremental: Boolean,
    val datasets: List<PublishedDatasetDescriptor>,
)
