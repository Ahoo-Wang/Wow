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

package me.ahoo.wow.clickhouse.query

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.QueryDataset
import java.time.Duration

/**
 * Where a dataset's records live, read from its [storage][QueryDataset.storage] binding:
 *
 * ```json
 * "storage": { "table": "db.shop__order__state_flat", "deduplicate": "FINAL" }
 * ```
 *
 * `table` is `database.table`, or a table of the default database ([ClickHouseDatasetOptions.database]);
 * `deduplicate` is `NONE` (the default) or `FINAL`, which merges a replacing or collapsing engine's rows at read time.
 * The Sink's `_state_flat` view already reads `_state FINAL`, so a dataset over it needs no `deduplicate`.
 */
internal data class ClickHouseDatasetStorage(
    val database: String,
    val table: String,
    val deduplicate: Deduplicate = Deduplicate.NONE,
) {
    enum class Deduplicate { NONE, FINAL }

    companion object {
        const val TABLE: String = "table"
        const val DEDUPLICATE: String = "deduplicate"
        private val KNOWN = setOf(TABLE, DEDUPLICATE)

        /**
         * The binding of [dataset], a table of [defaultDatabase] when it names no database; a binding this backend
         * cannot serve fails with an [IllegalArgumentException].
         */
        @JvmStatic
        @Suppress("ThrowsCount") // Each check states one way the binding can be malformed.
        fun of(dataset: QueryDataset, defaultDatabase: String): ClickHouseDatasetStorage {
            fun fail(message: String) = IllegalArgumentException("Dataset [${dataset.name}] $message.")
            val binding = dataset.storage
            val unknown = binding.propertyNames().filterNot(KNOWN::contains)
            if (unknown.isNotEmpty()) throw fail("has unknown ClickHouse storage properties $unknown")
            val table = binding.get(TABLE)?.takeIf { it.isString }?.stringValue()?.takeIf(String::isNotBlank)
                ?: throw fail("must name its ClickHouse [$TABLE]")
            val parts = table.split('.')
            if (parts.size > 2 || parts.any(String::isBlank)) throw fail("names an invalid table [$table]")
            val deduplicate = binding.get(DEDUPLICATE)?.let { node ->
                Deduplicate.entries.firstOrNull { node.isString && it.name == node.stringValue() }
                    ?: throw fail("must set [$DEDUPLICATE] to one of ${Deduplicate.entries}")
            } ?: Deduplicate.NONE
            return ClickHouseDatasetStorage(
                database = if (parts.size == 2) parts[0] else defaultDatabase,
                table = parts.last(),
                deduplicate = deduplicate,
            )
        }
    }
}

/** How a [ClickHouseDatasetBindings] reaches and runs its datasets.  *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
class ClickHouseDatasetOptions @InternalWowApi constructor(
    /** The database of a dataset whose `table` names none: `wow.clickhouse.database`, as the Sink writes there. */
    val database: String = "default",
    /** How long a table's columns and engine are reused before `system.columns` is read again. */
    val metadataTtl: Duration = Duration.ofMinutes(1),
    /**
     * Server settings every statement runs under, such as `max_memory_usage` or `max_rows_to_read`: ClickHouse fails
     * a query over such a limit rather than truncating it. Refused: the execution time, which comes from each query's
     * budget (`AdmittedQuery.timeout`); a setting that decides how rows are written (`output_format_*` and those Wow
     * sets itself), which Wow's reading relies on; an overflow mode other than `throw` (`result_overflow_mode`,
     * `read_overflow_mode`, ...), which answers part of a result as if it were all of it; and, set to other than its
     * default, a setting that changes what a statement answers: `limit` and `offset` cap or shift its rows,
     * `skip_unavailable_shards` drops a dead shard's, `additional_table_filters` and `additional_result_filter` filter
     * them, `distributed_group_by_no_merge` leaves each shard's groups unmerged, and `transform_null_in` changes what
     * the compiled `IN` and `NOT IN` mean for NULL.
     */
    val settings: Map<String, String> = emptyMap(),
    /**
     * The furthest record an offset page may reach (`offset + limit`): [DEFAULT_MAX_OFFSET_WINDOW] by default, matching
     * the default query budget and Elasticsearch's `index.max_result_window`; `null` removes the storage bound so only
     * the query budget applies. Deep pages should use cursor pagination instead, as ClickHouse must sort and discard
     * every skipped row.
     */
    val maxOffsetWindow: Int? = DEFAULT_MAX_OFFSET_WINDOW,
) {
    init {
        require(database.isNotBlank()) { "database must not be blank." }
        require(!metadataTtl.isNegative) { "metadataTtl must not be negative." }
        require(maxOffsetWindow == null || maxOffsetWindow >= 1) { "maxOffsetWindow must be greater than 0." }
        require(settings.keys.none { it in ClickHouseExecutor.timeoutSettings(Duration.ofSeconds(1)).keys }) {
            "The execution time comes from each query's budget, not from settings."
        }
        settings.forEach { (name, value) ->
            require(name !in ClickHouseExecutor.OWN_SETTINGS && !name.startsWith(OUTPUT_FORMAT)) {
                "ClickHouse setting [$name] decides how a dataset's rows are written, which Wow reads: " +
                    "Wow sets it itself; leave it out of the dataset settings."
            }
            require(OVERFLOW_MODE !in name || value.equals(THROW, ignoreCase = true)) {
                // Its value is not shown: a dataset setting is free text, which the start's log never prints (#7640).
                "ClickHouse setting [$name], set to other than [$THROW], answers a query over its limit with part of " +
                    "the result as if it were all of it: set it to [$THROW] or leave it out, so the query fails " +
                    "instead."
            }
            require(ANSWER_SETTINGS[name]?.invoke(value.trim().lowercase()) ?: true) {
                // Its value is not shown, as above (#7640).
                "ClickHouse setting [$name] changes what a dataset query answers, which would then be answered as " +
                    "if it were the whole of it: leave it out or at its default."
            }
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is ClickHouseDatasetOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "ClickHouseDatasetOptions(database=$database, metadataTtl=$metadataTtl, settings=$settings, " +
            "maxOffsetWindow=$maxOffsetWindow)"

    private fun valueFields(): List<Any?> = listOf(database, metadataTtl, settings, maxOffsetWindow)

    companion object {
        /** The default maximum offset page window (`offset + limit`). */
        const val DEFAULT_MAX_OFFSET_WINDOW: Int = 10_000

        private const val OUTPUT_FORMAT = "output_format_"
        private const val OVERFLOW_MODE = "_overflow_mode"
        private const val THROW = "throw"

        private val ZERO: (String) -> Boolean = { it.toLongOrNull() == 0L }
        private val OFF: (String) -> Boolean = { ZERO(it) || it == "false" || it == "off" }

        /**
         * The settings that change what a statement answers, each with what tells a value (trimmed, lower-cased) that
         * leaves its answer alone: its default, however it is written.
         */
        private val ANSWER_SETTINGS: Map<String, (String) -> Boolean> = mapOf(
            "limit" to ZERO,
            "offset" to ZERO,
            "skip_unavailable_shards" to OFF,
            "additional_table_filters" to { it.filterNot(Char::isWhitespace).let { map -> map.isEmpty() || map == "{}" } },
            "additional_result_filter" to { it.isEmpty() },
            "distributed_group_by_no_merge" to ZERO,
            "transform_null_in" to OFF,
        )
    }
}
