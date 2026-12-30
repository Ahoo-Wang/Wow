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

import me.ahoo.wow.api.query.annotation.SensitivityLevel

/**
 * What a wide table is made of (-2): catalog [sources], each under an alias, the [joins]
 * that bring every source but the [subject] in, the [columns] it shows, and the [filters] its rows pass.
 *
 * - The [subject] is the principal source, one of [sources] and never a rollup: its tenant, owner and space columns
 *   are the dataset's scope, as `tenant_id`, `owner_id` and `space_id`.
 * - Every join keys on the tenant: one of its keys pairs the tenant columns of the two sides, unless the joined
 *   source is a shared dimension (tenantless), declared and approved as such.
 * - A reference to a source's column is `<alias>.<column>`, or `<alias>.<column>.<path>` for a value inside a JSON
 *   column; a computed column and a filter are expressions over such references and the functions the catalog allows.
 * - [identity] and [eventTime] name columns of the dataset: the one that identifies a row (must be non-null and
 *   non-array), and when it last changed; neither may read, directly or through another join, a `LEFT`
 *   `MASK_COLUMNS` governed source.
 * - Every element of one of [unnests] is a row of its own, so [identity] reads a value of each unnest, or is omitted.
 *   That alone does not make it unique: `cursor` and `stream` queries fail when they meet two rows that still share
 *   one (a value repeated within an array, a plain 1:N join).
 */
data class DatasetDefinition(
    val sources: List<DatasetSource>,
    val subject: String,
    val columns: List<DatasetColumn>,
    val joins: List<DatasetJoin> = emptyList(),
    val filters: List<String> = emptyList(),
    val identity: String? = null,
    val eventTime: String? = null,
    val unnests: List<DatasetUnnest> = emptyList(),
    val rollups: List<DatasetRollup> = emptyList(),
    val metrics: List<DatasetMetric> = emptyList(),
    val description: String? = null,
)

/**
 * Expands a JSON array at [from] (`<parentAlias>.<column>.<path>`) into one row per element under [alias]
 * (`LEFT ARRAY JOIN JSONExtractArrayRaw(...)`), reusing the parent source's declared paths and sensitivity lineage.
 *
 * A [DatasetDefinition.identity] that reads nothing of one of [DatasetDefinition.unnests] is refused: it names every
 * row of the array. An empty array keeps one row whose element is null, so the identity reads it as a value that is
 * never null, such as `ifNull(toString(<alias>.id), '')`. [DatasetRollup.unnests] add no rows and need none.
 */
data class DatasetUnnest(
    val alias: String,
    val from: String,
)

/** Supported aggregation functions for pre-aggregated rollup subqueries. */
enum class DatasetRollupFunction {
    SUM,
    COUNT,
    MIN,
    MAX,
}

/** One grouping key of a [DatasetRollup]: projects [from] (`<rollupAlias>.<column>[.<path>]`) as [name]. */
data class DatasetRollupKey(
    val name: String,
    val from: String,
)

/**
 * One aggregated output column [name] of a [DatasetRollup], computing [function] over optional [from]
 * (`<alias>.<column>[.<path>]`) or scalar [expression]. [DatasetRollupFunction.COUNT] may omit both to count all rows;
 * other functions set exactly one of [from] or [expression].
 */
data class DatasetRollupMetric(
    val name: String,
    val function: DatasetRollupFunction,
    val from: String? = null,
    val expression: String? = null,
)

/**
 * Pre-aggregates a 1:N source [sourceId] under [alias] (`SELECT groupBy..., metrics... FROM source [ARRAY JOIN ...]
 * [WHERE ...] GROUP BY ...`) before joining onto the primary table so 1:N relationships do not fan out primary-table
 * metrics when joined on every [groupBy] key. Leaving out one or more [groupBy] keys in the join repeats subject rows:
 * it is refused unless [DatasetDefinition.identity] is omitted or references every omitted key, and requires
 * publication approval. Optional [unnests] expand JSON arrays inside the rollup with inner `ARRAY JOIN` so empty
 * arrays do not create empty groups.
 */
data class DatasetRollup(
    val alias: String,
    val sourceId: String,
    val groupBy: List<DatasetRollupKey>,
    val metrics: List<DatasetRollupMetric>,
    val filters: List<String> = emptyList(),
    val unnests: List<DatasetUnnest> = emptyList(),
)

/** One declared enumeration value on a dataset column, with an optional human-readable [description]. */
data class DatasetEnumValue(
    val value: String,
    val description: String? = null,
)

/**
 * Explicit semantic type declared on a [DatasetColumn] or [DatasetMetric], propagated to the dataset's publication
 * and `QueryDataset` instead of inferring only from warehouse physical column types.
 */
data class DatasetColumnSemantic(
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
        const val TEMPORAL_DATE: String = "TEMPORAL_DATE"
        const val TEMPORAL_EPOCH: String = "TEMPORAL_EPOCH"
        const val TEMPORAL_FORMATTED: String = "TEMPORAL_FORMATTED"
        const val DECIMAL: String = "DECIMAL"
        const val MONEY: String = "MONEY"
        const val DURATION: String = "DURATION"
        const val REFERENCE: String = "REFERENCE"

        fun temporalDate(): DatasetColumnSemantic = DatasetColumnSemantic(type = TEMPORAL_DATE)

        fun temporalEpoch(timeUnit: String = "milliseconds"): DatasetColumnSemantic =
            DatasetColumnSemantic(type = TEMPORAL_EPOCH, timeUnit = timeUnit)

        fun temporalFormatted(pattern: String): DatasetColumnSemantic =
            DatasetColumnSemantic(type = TEMPORAL_FORMATTED, pattern = pattern)

        fun decimal(scale: Int): DatasetColumnSemantic = DatasetColumnSemantic(type = DECIMAL, scale = scale)

        fun money(currency: String? = null, currencyField: String? = null, scale: Int? = null): DatasetColumnSemantic =
            DatasetColumnSemantic(type = MONEY, currency = currency, currencyField = currencyField, scale = scale)

        fun duration(timeUnit: String): DatasetColumnSemantic =
            DatasetColumnSemantic(type = DURATION, timeUnit = timeUnit)

        fun reference(
            contextName: String,
            aggregateName: String,
            tenantField: String? = null,
        ): DatasetColumnSemantic = DatasetColumnSemantic(
            type = REFERENCE,
            contextName = contextName,
            aggregateName = aggregateName,
            tenantField = tenantField,
        )
    }
}

/** Aggregation metric kinds supported for predefined KPI metrics on a [DatasetDefinition]. */
enum class DatasetMetricKind {
    COUNT,
    SUM,
    AVG,
    MIN,
    MAX,
    DISTINCT_COUNT,
    STDDEV,
    VARIANCE,
    PERCENTILE,
}

/** Equality or membership filter condition on a dataset column for a filtered KPI [DatasetMetric]. */
data class DatasetMetricFilter(
    val field: String,
    val value: String? = null,
    val values: List<String> = emptyList(),
)

/**
 * A predefined business KPI metric declared on a [DatasetDefinition] (for example `gmv`, `aov`, `paid_orders`),
 * carried through the dataset's publication to `QueryDataset.metrics`.
 */
data class DatasetMetric(
    val name: String,
    val kind: DatasetMetricKind,
    val field: String? = null,
    val quantile: Double? = null,
    val filter: DatasetMetricFilter? = null,
    val title: String? = null,
    val description: String? = null,
    val semantic: DatasetColumnSemantic? = null,
    val group: String? = null,
)

/** The catalog source [sourceId] (`<connection>:<database>:<table>`), referred to as [alias] in the definition. */
data class DatasetSource(val alias: String, val sourceId: String)

/** How a join keeps the rows of the left side that have no match on the right. */
enum class DatasetJoinKind {
    /** Only the rows that have a match on both sides. */
    INNER,

    /** Every row of the left side, with the right side's columns empty where it has no match. */
    LEFT,
}

/** How a governed joined source's access policy composes with a wide-table dataset's rows. */
enum class JoinAccessMode {
    /**
     * Default for `LEFT JOIN`: outer `WHERE` retains the left/subject policy so main-table metrics stay intact,
     * while columns sourced from or computed from this joined alias — or any later `LEFT`-joined source or rollup
     * keyed on it — are masked for unauthorized rows: to `NULL`, an array column to an empty array. Definition
     * filters, `INNER` joins, governed `LEFT` joins with `RESTRICT`, [DatasetDefinition.identity], and
     * [DatasetDefinition.eventTime] may not read a masked relation.
     */
    MASK_COLUMNS,

    /**
     * Filters rows by the joined source's policy (`allowUnmatched = true` preserves unmatched left rows while dropping
     * matched unauthorized rows; `allowUnmatched = false` drops unmatched rows too).
     */
    RESTRICT,

    /**
     * Exempts row-level access policy on an approved reference dimension; requires publication approval and
     * hard-locks the dataset to project only non-sensitive columns from this source.
     */
    REFERENCE_ONLY,
}

/**
 * Brings the source [alias] in, matched by [on]: each key pairs a value of the sources before it ([DatasetJoinKey.left])
 * with one of [alias] ([DatasetJoinKey.right]).
 */
data class DatasetJoin(
    val alias: String,
    val on: List<DatasetJoinKey>,
    val kind: DatasetJoinKind = DatasetJoinKind.INNER,
    val accessMode: JoinAccessMode? = null,
    val allowUnmatched: Boolean = true,
)

/**
 * One key of a join: the [left] value (`<alias>.<column>[.<path>]` of a source joined before) equals the [right] one
 * (`<alias>.<column>[.<path>]` of the joined source).
 */
data class DatasetJoinKey(val left: String, val right: String)

/**
 * A column of the dataset, [name]d as queries read it: the value [from] a source (`<alias>.<column>[.<path>]`), or
 * the [expression] computed from such values. Its protection follows its lineage: the highest of
 * the values it reads, with their mask when it reads one; [sensitivity], when given, decides it instead, and only an
 * approver lets it be lower than the lineage says.
 */
data class DatasetColumn(
    val name: String,
    val from: String? = null,
    val expression: String? = null,
    val title: String? = null,
    val sensitivity: DatasetSensitivity? = null,
    val description: String? = null,
    val group: String? = null,
    val semantic: DatasetColumnSemantic? = null,
    val enumValues: List<DatasetEnumValue> = emptyList(),
    val exactNumber: Boolean? = null,
)

/**
 * The protection a column is given: at [level], or none when [level] is null, its mask keeping [keepPrefix] and
 * [keepSuffix] characters, or with [redact] showing nothing of the value, not even its length: a query returns null for
 * it. A redacted column keeps no character.
 */
data class DatasetSensitivity(
    val level: SensitivityLevel? = null,
    val keepPrefix: Int = 0,
    val keepSuffix: Int = 0,
    val redact: Boolean = false,
)

/** Where a dataset is in its life. */
enum class DatasetStatus {
    /** Drafted or revised, never published. */
    DRAFT,

    /** A version is published: queries read it. */
    PUBLISHED,

    /** Retired: queries stop; its views stay for the retention. */
    RETIRED,

    /**
     * A source changed, and its published version is not followed by another one by itself: it goes on serving or is
     * answered `wow.query.dataset-unavailable`, as [DatasetNeedsRevision] says, until the dataset is published again,
     * as it is or revised, or the sources come back (-2).
     */
    NEEDS_REVISION,
}

/** A published version of a dataset: its compiled [artifact] and the [definition] it was compiled from. */
data class DatasetVersion(val artifact: DatasetArtifact, val definition: DatasetDefinition)
