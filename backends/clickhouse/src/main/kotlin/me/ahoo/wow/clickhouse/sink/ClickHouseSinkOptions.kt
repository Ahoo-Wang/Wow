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
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Ddl
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How the Sink keeps one aggregate type's commits.
 *
 * - [history]: whether it keeps every commit in `<ctx>__<agg>__state_events` (and every event in `<ctx>__<agg>__events`);
 *   when false only the current state is kept, written to `<ctx>__<agg>__state` directly.
 * - [historyTtl]: how long the history is kept, by commit time; forever when null. Only with [history].
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow. Incubating, as all of wow-clickhouse: it may change without a deprecation cycle until the dataset and
 * analytics modules are released stable.
 */
@ExperimentalWowApi
class AggregateSinkOptions @InternalWowApi constructor(
    val history: Boolean = true,
    val historyTtl: Duration? = null,
) {
    init {
        require(historyTtl == null || history) { "A history TTL needs the history kept." }
        require(historyTtl == null || historyTtl.inWholeSeconds > 0) { "A history TTL is at least a second." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is AggregateSinkOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "AggregateSinkOptions(history=$history, historyTtl=$historyTtl)"

    private fun valueFields(): List<Any?> = listOf(history, historyTtl)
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
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow. Incubating, as all of wow-clickhouse: it may change without a deprecation cycle until the dataset and
 * analytics modules are released stable.
 */
@ExperimentalWowApi
class ClickHouseSinkOptions @InternalWowApi constructor(
    val database: String = DEFAULT_DATABASE,
    val ddl: Ddl = Ddl.AUTO,
    val batchSize: Int = DEFAULT_BATCH_SIZE,
    val deduplicationWindow: Int = DEFAULT_DEDUPLICATION_WINDOW,
    val aggregates: Map<AggregateType, AggregateSinkOptions> = emptyMap(),
    val insertInterval: Duration = DEFAULT_INSERT_INTERVAL,
    val maxBatchBytes: Int = DEFAULT_MAX_BATCH_BYTES,
    val includeClientFacts: Boolean = false,
) {
    init {
        require(database.isNotBlank()) { "The Sink names its database." }
        require(batchSize >= 1) { "A batch holds at least one record." }
        require(maxBatchBytes >= 1) { "A batch allows at least one byte." }
        require(!insertInterval.isNegative()) { "The interval between two inserts is never negative." }
        require(deduplicationWindow >= 1) { "The deduplication window holds at least one block." }
    }

    /** How the commits of [type] are kept. */
    fun aggregate(type: AggregateType): AggregateSinkOptions = aggregates[type] ?: AggregateSinkOptions()

    override fun equals(other: Any?): Boolean =
        this === other || other is ClickHouseSinkOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "ClickHouseSinkOptions(database=$database, ddl=$ddl, batchSize=$batchSize, " +
            "deduplicationWindow=$deduplicationWindow, aggregates=$aggregates, insertInterval=$insertInterval, " +
            "maxBatchBytes=$maxBatchBytes, includeClientFacts=$includeClientFacts)"

    private fun valueFields(): List<Any?> = listOf(
        database,
        ddl,
        batchSize,
        deduplicationWindow,
        aggregates,
        insertInterval,
        maxBatchBytes,
        includeClientFacts,
    )

    companion object {
        const val DEFAULT_DATABASE: String = "default"
        const val DEFAULT_BATCH_SIZE: Int = 1000
        const val DEFAULT_MAX_BATCH_BYTES: Int = 16 * 1024 * 1024
        const val DEFAULT_DEDUPLICATION_WINDOW: Int = 1000

        /** One insert a second at most under load, as ClickHouse asks of a writer of small batches. */
        val DEFAULT_INSERT_INTERVAL: Duration = 1.seconds
    }
}
