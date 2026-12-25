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

import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.spi.sink.SinkRefusedException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The metadata `system.tables` and `system.columns` hold for one table or view [name] in a database: its [uuid],
 * [comment], [columns], resolved [engine] (through any `Distributed` front table), and materialized [view] definition.
 */
internal data class TableObjectMetadata(
    val name: String,
    val uuid: String?,
    val comment: String?,
    val columns: List<ClickHouseColumn>,
    val engine: ClickHouseEngine?,
    val view: ClickHouseMaterializedView?,
) {
    /** Whether any server metadata was observed for this object. */
    fun isPresent(): Boolean =
        columns.isNotEmpty() || listOf(uuid, comment, engine, view).any { it != null }
}

/**
 * A point-in-time metadata snapshot for [queried] table/view names in [database], loaded once per `prepare()` phase so
 * creation, validation and catalog description share one batched round-trip instead of issuing per-table queries.
 */
internal class TableMetadataSnapshot(
    val database: String,
    private val objects: Map<String, TableObjectMetadata>,
    val queried: Set<String>,
) {
    fun uuid(name: String): String? = objects[name]?.uuid

    fun comment(name: String): String? = objects[name]?.comment

    fun columns(name: String): List<ClickHouseColumn> = objects[name]?.columns.orEmpty()

    fun engine(name: String): ClickHouseEngine? = objects[name]?.engine

    fun view(name: String): ClickHouseMaterializedView? = objects[name]?.view

    companion object {
        fun empty(database: String, queried: Set<String>): TableMetadataSnapshot =
            TableMetadataSnapshot(database, emptyMap(), queried)

        /**
         * Loads metadata for [names] in [database]: uses [BatchedClickHouseStatements.snapshot] when [statements]
         * supports batched probing, otherwise falls back to per-object calls on [statements] (preserving overrides on
         * delegating test fakes).
         */
        suspend fun load(
            statements: ClickHouseStatements,
            database: String,
            names: Collection<String>,
        ): TableMetadataSnapshot {
            if (statements is BatchedClickHouseStatements) {
                return statements.snapshot(database, names)
            }
            val queried = names.toSet()
            val objects = LinkedHashMap<String, TableObjectMetadata>(queried.size)
            for (name in queried) {
                val comment = statements.comment(database, name)
                val columns = statements.columns(database, name)
                val engine = statements.engine(database, name)
                val view = statements.view(database, name)
                val uuid = statements.uuid(database, name)
                val entry = TableObjectMetadata(
                    name = name,
                    uuid = uuid,
                    comment = comment,
                    columns = columns,
                    engine = engine,
                    view = view,
                )
                if (entry.isPresent()) {
                    objects[name] = entry
                }
            }
            return TableMetadataSnapshot(database, objects, queried)
        }
    }
}

/**
 * Optional batched metadata probing capability for [ClickHouseStatements]: loads `system.tables` (resolving any
 * `Distributed` local tables) and `system.columns` for all requested names in two server round-trips (three when
 * `Distributed` local tables live in another database or were not in the requested set).
 */
internal interface BatchedClickHouseStatements : ClickHouseStatements {
    suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot
}

/**
 * Bounded exponential refusal backoff (`1s -> 2s -> 4s -> 8s -> 16s -> 30s`) shared by every path entering
 * [ClickHouseSink.prepare] (batched writes, lone retries, access stamps, eager preparation), accessed under
 * [ClickHouseSink]'s `preparation` mutex.
 */
internal class RefusalBackoff(
    private val initialMillis: Long = DEFAULT_INITIAL.inWholeMilliseconds,
    private val maxMillis: Long = DEFAULT_MAX.inWholeMilliseconds,
) {
    private var consecutive = 0
    private var untilMillis: Long? = null
    private var last: SinkRefusedException? = null

    fun activeAt(nowMillis: Long): SinkRefusedException? {
        val until = untilMillis ?: return null
        return if (nowMillis < until) last else null
    }

    fun record(nowMillis: Long, refused: SinkRefusedException): SinkRefusedException {
        if (initialMillis > 0L && maxMillis > 0L) {
            consecutive++
            last = refused
            untilMillis = nowMillis + delayMillis(consecutive)
        }
        return refused
    }

    fun clear() {
        consecutive = 0
        untilMillis = null
        last = null
    }

    private fun delayMillis(attempt: Int): Long {
        var delay = initialMillis
        repeat((attempt - 1).coerceAtMost(MAX_SHIFT)) {
            if (delay >= maxMillis) return maxMillis
            delay *= 2
        }
        return minOf(delay, maxMillis)
    }

    companion object {
        private const val MAX_SHIFT = 10
        val DEFAULT_INITIAL: Duration = 1.seconds
        val DEFAULT_MAX: Duration = 30.seconds
    }
}
