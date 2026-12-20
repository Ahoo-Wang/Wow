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
     * Resource limits every statement runs under, such as `max_memory_usage` or `max_rows_to_read`: ClickHouse fails
     * a query over such a limit rather than truncating it. Only the listed settings are accepted: the
     * memory, rows, bytes, threads, network and concurrent queries one may use (ClickHouse's operations page names
     * each, and so does a refusal), none of which changes what a query answers; an `..._overflow_mode` among them
     * only as `throw`, since any other answers part of a result as if it were all of it; every statement sends each
     * as `throw`, so that a limit fails its query whatever the ClickHouse user's profile says. Any other setting is refused
     * whatever its value, the execution time included, which comes from each query's budget
     * (`AdmittedQuery.timeout`).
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
        settings.forEach { (name, value) ->
            // No refusal shows the value: a dataset setting is free text, which the start's log never prints (#7640).
            require(name !in ClickHouseExecutor.timeoutSettings(Duration.ofSeconds(1)).keys) {
                "ClickHouse setting [$name] is left out of the dataset settings: the execution time comes from each " +
                    "query's budget."
            }
            require(name in RESOURCE_SETTINGS) {
                "ClickHouse setting [$name] is not a resource limit a dataset query may run under, and another setting " +
                    "can change what the query answers: leave it out, or, when it changes no answer, set it in the " +
                    "settings profile of the ClickHouse user. The settings accepted are $RESOURCE_SETTINGS."
            }
            require(name !in OVERFLOW_MODES || value.equals(THROW, ignoreCase = true)) {
                "ClickHouse setting [$name], set to other than [$THROW], answers a query over its limit with part of " +
                    "the result as if it were all of it: set it to [$THROW] or leave it out, so the query fails " +
                    "instead."
            }
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is ClickHouseDatasetOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "ClickHouseDatasetOptions(database=$database, metadataTtl=$metadataTtl, settings=${settings.keys}, " +
            "maxOffsetWindow=$maxOffsetWindow)"

    private fun valueFields(): List<Any?> = listOf(database, metadataTtl, settings, maxOffsetWindow)

    companion object {
        /** The default maximum offset page window (`offset + limit`). */
        const val DEFAULT_MAX_OFFSET_WINDOW: Int = 10_000

        internal const val THROW: String = "throw"

        /**
         * The server settings a dataset's statements may run under: what a query may use of the server, whose excess
         * fails it, makes it wait or spills it to disk. A setting joins them only when no value of it can change which
         * rows a statement reads or what it answers.
         */
        internal val RESOURCE_SETTINGS: Set<String> = linkedSetOf(
            // Memory, and what spills to disk before it runs out.
            "max_memory_usage",
            "max_memory_usage_for_user",
            "memory_overcommit_ratio_denominator",
            "memory_overcommit_ratio_denominator_for_user",
            "memory_usage_overcommit_max_wait_microseconds",
            "max_bytes_before_external_group_by",
            "max_bytes_ratio_before_external_group_by",
            "max_bytes_before_external_sort",
            "max_bytes_ratio_before_external_sort",
            "max_temporary_data_on_disk_size_for_query",
            "max_temporary_data_on_disk_size_for_user",
            // Rows and bytes of one query, each with the mode that fails a query over it.
            "max_rows_to_read",
            "max_bytes_to_read",
            "read_overflow_mode",
            "max_rows_to_read_leaf",
            "max_bytes_to_read_leaf",
            "read_overflow_mode_leaf",
            "max_rows_to_group_by",
            "group_by_overflow_mode",
            "max_rows_to_sort",
            "max_bytes_to_sort",
            "sort_overflow_mode",
            "max_rows_in_distinct",
            "max_bytes_in_distinct",
            "distinct_overflow_mode",
            "max_rows_in_set",
            "max_bytes_in_set",
            "set_overflow_mode",
            "max_rows_in_join",
            "max_bytes_in_join",
            "join_overflow_mode",
            "max_rows_to_transfer",
            "max_bytes_to_transfer",
            "transfer_overflow_mode",
            "max_result_rows",
            "max_result_bytes",
            "result_overflow_mode",
            "max_partitions_to_read",
            "max_columns_to_read",
            "max_temporary_columns",
            "max_temporary_non_const_columns",
            // Threads, the speed of reads and of the network, and the queries that run at once.
            "max_threads",
            "max_final_threads",
            "max_execution_speed",
            "max_execution_speed_bytes",
            "max_local_read_bandwidth",
            "max_local_write_bandwidth",
            "max_remote_read_network_bandwidth",
            "max_remote_write_network_bandwidth",
            "max_network_bandwidth",
            "max_network_bandwidth_for_user",
            "max_network_bandwidth_for_all_users",
            "max_network_bytes",
            "max_concurrent_queries_for_user",
            "max_concurrent_queries_for_all_users",
            "priority",
            "workload",
        )

        /** The settings of [RESOURCE_SETTINGS] that say what a query over a limit does, only ever [THROW]. */
        internal val OVERFLOW_MODES: Set<String> = RESOURCE_SETTINGS.filterTo(linkedSetOf()) { "_overflow_mode" in it }
    }
}
