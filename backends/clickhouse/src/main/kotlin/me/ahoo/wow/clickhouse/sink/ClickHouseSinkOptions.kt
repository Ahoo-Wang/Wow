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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.spi.Ddl
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * How the Sink keeps one aggregate type's commits.
 *
 * - [history]: whether it keeps every commit in `<ctx>__<agg>__state_events` (and every event in `<ctx>__<agg>__events`);
 *   when false only the current state is kept, written to `<ctx>__<agg>__state` directly.
 * - [historyTtl]: how long the history is kept, by commit time; forever when null. Only with [history].
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal to Wow.
 */
@Poko
class AggregateSinkOptions @InternalWowApi constructor(
    val history: Boolean = true,
    val historyTtl: Duration? = null,
) {
    init {
        require(historyTtl == null || history) { "A history TTL needs the history kept." }
        require(historyTtl == null || historyTtl.inWholeSeconds > 0) { "A history TTL is at least a second." }
    }
}

/**
 * The ClickHouse Sink's options.
 *
 * - [database]: where its tables are.
 * - [ddl]: whether it creates, validates or leaves its tables ([Ddl]).
 * - [batchSize]: the most records one `INSERT` carries.
 * - [maxBatchBytes]: the most UTF-8 bytes one `INSERT`'s `JSONEachRow` body carries before splitting; a single record
 *   larger than this still inserts on its own.
 * - [insertInterval]: the least time between the starts of two inserts of one aggregate type's Sink on a node, unless
 *   [batchSize] records are waiting ([me.ahoo.wow.spi.sink.Sink.minWriteInterval]); zero inserts as often as one
 *   returns.
 * - [deduplicationWindow]: the `non_replicated_deduplication_window` of the tables it creates: how many recent insert
 *   blocks each remembers, so that a retried insert (the same `ref@version` token) is dropped.
 * - [aggregates]: per aggregate type, how its commits are kept; [AggregateSinkOptions] defaults else.
 * - [includeClientFacts]: whether the client's address and `User-Agent` (`remote_ip`, `user_agent`) are written into
 *   the history table's `headers`; false by default so personal data stays in the service's own event log.
 * - [recheckInterval]: how long the Sink writes before checking its tables again under `auto` or `validate`.
 * - [asyncInsert]: whether ClickHouse server-side `async_insert` is enabled for the Sink's inserts, always paired with
 *   `wait_for_async_insert=1` so checkpoints never advance before durability; false by default.
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal to Wow.
 */
@Poko
class ClickHouseSinkOptions @InternalWowApi constructor(
    val database: String = DEFAULT_DATABASE,
    val ddl: Ddl = Ddl.AUTO,
    val batchSize: Int = DEFAULT_BATCH_SIZE,
    val deduplicationWindow: Int = DEFAULT_DEDUPLICATION_WINDOW,
    val aggregates: Map<AggregateType, AggregateSinkOptions> = emptyMap(),
    val insertInterval: Duration = DEFAULT_INSERT_INTERVAL,
    val maxBatchBytes: Int = DEFAULT_MAX_BATCH_BYTES,
    val includeClientFacts: Boolean = false,
    val recheckInterval: Duration = DEFAULT_RECHECK_INTERVAL,
    val asyncInsert: Boolean = false,
) {
    init {
        require(database.isNotBlank()) { "The Sink names its database." }
        require(batchSize >= 1) { "A batch holds at least one record." }
        require(maxBatchBytes >= 1) { "A batch allows at least one byte." }
        require(!insertInterval.isNegative()) { "The interval between two inserts is never negative." }
        require(deduplicationWindow >= 1) { "The deduplication window holds at least one block." }
        require(recheckInterval.isPositive()) { "The recheck interval is positive." }
    }

    /** How the commits of [type] are kept. */
    fun aggregate(type: AggregateType): AggregateSinkOptions = aggregates[type] ?: AggregateSinkOptions()

    companion object {
        const val DEFAULT_DATABASE: String = "default"
        const val DEFAULT_BATCH_SIZE: Int = 1000
        const val DEFAULT_MAX_BATCH_BYTES: Int = 16 * 1024 * 1024
        const val DEFAULT_DEDUPLICATION_WINDOW: Int = 1000

        /** Three seconds between inserts under load, balancing part coalescing and warehouse freshness. */
        val DEFAULT_INSERT_INTERVAL: Duration = 3.seconds

        /** One hour between periodic schema rechecks under `ddl=auto` or `validate`. */
        val DEFAULT_RECHECK_INTERVAL: Duration = 1.hours
    }
}
