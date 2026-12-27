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

package me.ahoo.wow.clickhouse

/**
 * What a read with `FINAL` answers is never cut or stale by the server's or the user's profile: each read sends these
 * settings. The rows a profile filters out (`additional_table_filters`, `additional_result_filter`) stay out: who may
 * read what is the account's to say.
 *
 * - [MERGE]: the faster forms of `FINAL`, off. They leave out of the merge rows that a condition, or another partition,
 *   rules out, and a row left out may be the one that replaces a row read: the replaced row is then answered as the
 *   current one. (`optimize_move_to_prewhere_if_final` was seen to answer none at the minimum version; it is kept off
 *   with the others.) A later version reads skipping indexes exactly under `FINAL`, by a setting the minimum version
 *   ([ClickHouseServerVersion.MIN_VERSION]) does not know; such a read is answered without them.
 * - [WHOLE]: a read over a limit fails. With another overflow mode it would end early, and `FINAL` merge what was read.
 * - The result's `limit` and `offset`, none but the statement's own: the profile's cut the answer and say nothing.
 * - The query cache, off: it answers the rows of before a change until its time to live ends.
 */
internal object FinalReads {
    internal const val THROW: String = "throw"

    /** The `*_overflow_mode` settings that decide what a query over a limit does, only ever [THROW]. */
    internal val OVERFLOW_MODES: Set<String> = linkedSetOf(
        "read_overflow_mode",
        "read_overflow_mode_leaf",
        "group_by_overflow_mode",
        "sort_overflow_mode",
        "distinct_overflow_mode",
        "set_overflow_mode",
        "join_overflow_mode",
        "transfer_overflow_mode",
        "result_overflow_mode",
    )

    private val MERGE: Map<String, String> = listOf(
        "use_skip_indexes_if_final",
        "do_not_merge_across_partitions_select_final",
        "optimize_move_to_prewhere_if_final",
    ).associateWith { "0" }

    private val WHOLE: Map<String, String> =
        (OVERFLOW_MODES + "timeout_overflow_mode" + "timeout_overflow_mode_leaf")
            .associateWith { THROW }

    /**
     * Profile-hardening base shared by [SETTINGS] and `system.*` metadata reads ([ClickHouseMetadata.READ_SETTINGS]):
     * every overflow mode fails closed, and profile `limit`, `offset`, and `use_query_cache` are disabled.
     */
    val BASE: Map<String, String> = WHOLE + mapOf("limit" to "0", "offset" to "0", "use_query_cache" to "0")

    val SETTINGS: Map<String, String> = MERGE + BASE

    /**
     * What a read the sink decides by adds: through a `Distributed` table it takes no replica more than a second behind,
     * and fails as unavailable (`ALL_REPLICAS_ARE_STALE`) when there is no other, since a lagging replica answers what
     * was there before as if it were current. No part of [SETTINGS]: a query may be answered by a replica that lags.
     */
    val FRESH_REPLICA_SETTINGS: Map<String, String> = mapOf(
        "max_replica_delay_for_distributed_queries" to "1",
        "fallback_to_stale_replicas_for_distributed_queries" to "0",
    )
}
