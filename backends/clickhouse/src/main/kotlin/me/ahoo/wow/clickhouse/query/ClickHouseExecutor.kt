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

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.QuerySettings
import com.clickhouse.data.ClickHouseFormat
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import me.ahoo.wow.clickhouse.ClickHouseClients
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseJsonRows
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.ClickHouseServerVersion
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.FinalReads
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.awaitResponse
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.VirtualThreads
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Thrown when `system.tables` has no entry for [database].[table], distinguishing a missing table from a store failure. */
internal class ClickHouseTableMissingException(val database: String, val table: String) :
    RuntimeException("ClickHouse table [$database.$table] does not exist.") {
    fun matches(database: String, table: String): Boolean = this.database == database && this.table == table

    fun unavailable(): QuerySchemaUnavailableException = QuerySchemaUnavailableException(checkNotNull(message))
}

/**
 * Runs statements over the client-v2 HTTP [client] and decodes `JSONEachRow`, one record per line, with the Wow
 * mapper, so a `Decimal` is read as its exact [java.math.BigDecimal].
 *
 * The response body is read on [dispatcher], since reading it blocks. Each statement carries its own query id: when
 * its collector is cancelled (the core's timeout, a client that went away), `KILL QUERY` stops the statement on the
 * server, since an abandoned HTTP read does not always reach it. The kill is sent from threads of its own, never
 * [dispatcher]'s: while every one of those blocks in a statement's call or read, the kill that ends them still runs.
 * The first kill refused with `ACCESS_DENIED` (497) is warned of once, and this executor sends no further one.
 *
 * A statement with a [timeout] runs under `max_execution_time`, in whole seconds rounded up, and a client-side network
 * timeout one second past it so a server that stops answering fails near the budget while a live server hits
 * `max_execution_time` (`TIMEOUT_EXCEEDED` -> [StorageTimeoutException]) first.
 */
internal class ClickHouseExecutor(
    private val client: Client,
    private val settings: Map<String, String> = emptyMap(),
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** Where a cancelled statement's watcher sends its kill: never [dispatcher], whose threads the reads may hold. */
    private val kills: CoroutineDispatcher = KILLS,
    /** Client-side network timeout for `KILL QUERY` so a silent server does not pin [kills]. */
    private val killTimeoutMillis: Long = KILL_TIMEOUT_MILLIS,
) {
    /** Whether ClickHouse refused a `KILL QUERY` for want of a privilege: every later one would be refused too. */
    private val killDenied = AtomicBoolean(false)

    @Suppress("TooGenericExceptionCaught") // Any failure of the statement is translated, then rethrown.
    fun rows(
        statement: ClickHouseStatement,
        timeout: Duration? = null,
        extraSettings: Map<String, String> = emptyMap(),
    ): Flow<ObjectNode> = flow {
        val queryId = UUID.randomUUID().toString()
        coroutineScope {
            val finished = AtomicBoolean(false)
            // Stops the statement on the server as soon as this flow is cancelled, even while a read blocks. Started
            // undispatched, it is waiting before the statement is sent: a cancellation that came before its first
            // dispatch would cancel it unstarted, and its finally, the kill, would never run.
            val watcher = launch(kills, CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.get()) kill(queryId)
                }
            }
            try {
                val response = client.query(
                    statement.sql,
                    statement.parameters,
                    querySettings(queryId, timeout, statement.settings + extraSettings)
                ).awaitResponse()
                response.use { open ->
                    ClickHouseJsonRows.objects(open.inputStream).forEach { row ->
                        emit(row.withFloats(statement.floats))
                    }
                }
                finished.set(true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // A statement killed because this flow was cancelled fails on the server too: that is the cancellation.
                ensureActive()
                finished.set(true)
                throw translate(error, timeout)
            } finally {
                watcher.cancel()
            }
        }
    }.flowOn(dispatcher)

    /**
     * This row with each `NaN` and infinity of [floats], which the server writes as text, as a double that is not
     * finite, so that the core refuses the row. Any text is one, however spelled: a float is never written as text else.
     */
    private fun ObjectNode.withFloats(floats: Set<String>): ObjectNode = apply {
        floats.forEach { if (path(it).isString) put(it, Double.NaN) }
    }

    suspend fun all(statement: ClickHouseStatement, timeout: Duration? = null): List<ObjectNode> =
        rows(statement, timeout).toList()

    /** Reads ClickHouse's server version string via `SELECT version() AS version`. */
    suspend fun serverVersion(): String? =
        metadataAll(ClickHouseServerVersion.VERSION_QUERY, emptyMap()).firstOrNull()?.get("version")?.stringValue()

    /**
     * Probes `EXISTS TABLE` on [database].[name] through [ClickHouseMetadata.existence], distinguishing
     * [ObjectLookup.Present], [ObjectLookup.Absent] (`result = 0` or `UNKNOWN_DATABASE` 81), and [ObjectLookup.Hidden]
     * (`ACCESS_DENIED` 497).
     */
    internal suspend fun existsLookup(database: String, name: String): ObjectLookup<Unit> =
        ClickHouseMetadata.existence { existsTable(database, name) }

    /**
     * Whether [database].[name] exists according to `EXISTS TABLE`. Unlike `system.tables` (which silently omits
     * objects the account lacks grants on), ClickHouse refuses `EXISTS TABLE` with `ACCESS_DENIED` (497) when the
     * account has no privilege on that object; such an account treats the object as present so restricted readers (for
     * example, granted only `_state_flat`) still receive answers.
     */
    suspend fun tableExists(database: String, name: String): Boolean =
        existsLookup(database, name) != ObjectLookup.Absent

    /**
     * Looks up [database].[name] with three-valued visibility ([ObjectLookup.Present], [ObjectLookup.Absent],
     * [ObjectLookup.Hidden]) via [ClickHouseMetadata.lookup].
     */
    suspend fun lookupTable(database: String, name: String): ObjectLookup<ClickHouseTable> =
        ClickHouseMetadata.lookup(
            read = { readTableOrNull(database, name) },
            exists = { existsTable(database, name) },
        )

    private suspend fun existsTable(database: String, name: String): Boolean =
        ClickHouseMetadata.decodeExists(
            all(ClickHouseStatement(ClickHouseMetadata.existsTableSql(database, name))),
        )

    private suspend fun readTableOrNull(database: String, name: String): ClickHouseTable? {
        val parameters = ClickHouseMetadata.tableParams(database, name)
        val tableRow = metadataAll(ClickHouseMetadata.TABLE_ENGINE_SQL, parameters).firstOrNull()
            ?: return null
        val engine = tableRow.get("engine").stringValue()
        val engineFull = tableRow.get("engine_full")?.stringValue().orEmpty()
        val localLookup = ClickHouseMetadata.resolveLocalLookup(database, engine, engineFull) { localDb, localTable ->
            ClickHouseMetadata.lookup(
                read = {
                    val localParams = ClickHouseMetadata.tableParams(localDb, localTable)
                    metadataAll(ClickHouseMetadata.LOCAL_ENGINE_SQL, localParams)
                        .firstOrNull()?.let(ClickHouseMetadata::decodeLocalMeta)
                },
                exists = { existsTable(localDb, localTable) },
            )
        }
        val local = (localLookup?.lookup as? ObjectLookup.Present)?.value
        val absentLocalTarget = localLookup?.takeIf { it.lookup == ObjectLookup.Absent }
            ?.let { it.database to it.table }
        val columns = metadataAll(ClickHouseMetadata.COLUMNS_SQL, parameters).map(ClickHouseMetadata::decodeColumn)
        return ClickHouseTable(
            database,
            name,
            engine,
            columns,
            engineFull,
            local?.engine,
            local?.sortingKey,
            absentLocalTarget,
        )
    }

    private suspend fun metadataAll(sql: String, parameters: Map<String, Any>): List<ObjectNode> =
        rows(ClickHouseStatement(sql, parameters), extraSettings = ClickHouseMetadata.READ_SETTINGS).toList()

    @Suppress("TooGenericExceptionCaught") // Best-effort server kill: never mask cancellation or leak out of watcher.
    private fun kill(queryId: String) {
        if (killDenied.get()) return
        val killSettings = QuerySettings().apply { setNetworkTimeout(killTimeoutMillis, ChronoUnit.MILLIS) }
        try {
            client.query(
                "KILL QUERY WHERE query_id = {id:String} ASYNC",
                mapOf<String, Any>("id" to queryId),
                killSettings,
            ).whenComplete { response, error ->
                runCatching { response?.close() }
                error?.let { handleKillFailure(queryId, it) }
            }
        } catch (error: Exception) {
            handleKillFailure(queryId, error)
        }
    }

    /** Warns of the first `ACCESS_DENIED` (497) and ends this executor's kills; any other failure is a debug line. */
    private fun handleKillFailure(queryId: String, error: Throwable) {
        val denied = ClickHouseFailures.codeOf(error) == ClickHouseFailures.ACCESS_DENIED_CODE
        if (denied && killDenied.compareAndSet(false, true)) {
            log.warn(error) {
                "ClickHouse rejected KILL QUERY with 497 (ACCESS_DENIED): further KILL QUERY attempts are skipped " +
                    "for this executor, so that system.query_log is not flooded. Server-side cancellation " +
                    "continues to rely on cancel_http_readonly_queries_on_client_close and max_execution_time. " +
                    "To enable explicit server-side kills, grant the account SELECT ON system.processes (and " +
                    "KILL QUERY where required), then restart the node."
            }
        } else {
            log.debug(error) { "Unable to kill ClickHouse query [$queryId]." }
        }
    }

    private fun querySettings(
        queryId: String,
        timeout: Duration?,
        extraSettings: Map<String, String> = emptyMap(),
    ): QuerySettings = QuerySettings()
        .setFormat(ClickHouseFormat.JSONEachRow)
        .setQueryId(queryId)
        .apply {
            val all = OUTPUT_SETTINGS + settings + FinalReads.SETTINGS + DATE_SETTINGS +
                timeoutSettings(timeout) + extraSettings
            all.forEach { (name, value) -> serverSetting(name, value) }
            networkTimeoutMillis(timeout)?.let { setNetworkTimeout(it, ChronoUnit.MILLIS) }
        }

    companion object {
        private val log = KotlinLogging.logger { }

        /** At most this many kills are sent at once; each is one short call, `ASYNC` on the server. */
        private const val KILL_PARALLELISM = 4

        /** Default client-side network timeout for `KILL QUERY` (5 seconds). */
        const val KILL_TIMEOUT_MILLIS: Long = 5_000L

        /** Client-side network timeout for `KILL QUERY` on [client]: its `socket_timeout` when shorter than 5 s. */
        fun killTimeoutMillis(client: Client): Long =
            ClickHouseClients.socketTimeoutMillis(client)?.let { minOf(it, KILL_TIMEOUT_MILLIS) } ?: KILL_TIMEOUT_MILLIS

        /** Extra margin above `max_execution_time` so a live server answers `TIMEOUT_EXCEEDED` before the socket times out. */
        private const val NETWORK_TIMEOUT_MARGIN_SECONDS: Long = 1L

        /**
         * Where a cancelled statement's watcher runs and sends its `KILL QUERY`: a bounded view of
         * [VirtualThreads.dispatcher], isolated from [dispatcher], so neither the watcher's start nor its kill waits
         * for a slot that a blocked read holds.
         */
        private val KILLS: CoroutineDispatcher = VirtualThreads.dispatcher.limitedParallelism(KILL_PARALLELISM)

        /** ClickHouse's error code of a query that ran past `max_execution_time`. */
        const val TIMEOUT_EXCEEDED: Int = 159

        /** ClickHouse's error code of a query stopped by `max_estimated_execution_time` or `min_execution_speed` (`TOO_SLOW`). */
        const val TOO_SLOW: Int = 160

        private val TIMEOUT_CODES: Set<Int> = setOf(TIMEOUT_EXCEEDED, TOO_SLOW)

        /** ClickHouse's error code of `throwIf` when its condition holds (`FUNCTION_THROW_IF_VALUE_IS_NON_ZERO`). */
        const val THROW_IF_TRIGGERED: Int = 395

        private const val NON_FINITE_PREFIX = "<<WOW_NON_FINITE:"
        private const val NON_FINITE_SUFFIX = ":WOW_NON_FINITE>>"
        private const val GUARD_PREFIX = "<<WOW_GUARD:"
        private const val GUARD_SUFFIX = ":WOW_GUARD>>"
        private const val MAX_CAUSE_DEPTH = 8
        private val NON_FINITE_MESSAGE = Regex(
            "${Regex.escape(NON_FINITE_PREFIX)}(.+?)${Regex.escape(NON_FINITE_SUFFIX)}",
        )
        private val GUARD_MESSAGE = Regex(
            "${Regex.escape(GUARD_PREFIX)}(.+?)${Regex.escape(GUARD_SUFFIX)}",
        )

        /** Whether the float expression [expression] holds `NaN`, `+inf`, or `-inf` (`NULL` reads as finite `0`). */
        fun nonFiniteCheck(expression: String): String = "NOT isFinite(ifNull($expression, toFloat64(0)))"

        /** A ClickHouse `throwIf` expression that raises [message] when [condition] holds and answers `0` otherwise. */
        fun nonFiniteThrowIf(condition: String, message: String): String =
            "throwIf($condition, ${ClickHouseSql.literal("$NON_FINITE_PREFIX$message$NON_FINITE_SUFFIX")})"

        /** A ClickHouse `throwIf` expression for a guarded runtime refusal translated to [QueryExecutionException]. */
        fun guardedThrowIf(condition: String, message: String): String =
            "throwIf($condition, ${ClickHouseSql.literal("$GUARD_PREFIX$message$GUARD_SUFFIX")})"

        /** Extracts a guarded `throwIf` refusal message, or null when [error] is another failure. */
        fun nonFiniteMessageOf(error: Throwable): String? {
            if (ClickHouseFailures.codeOf(error) != THROW_IF_TRIGGERED) return null
            return generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }
                .take(MAX_CAUSE_DEPTH)
                .firstNotNullOfOrNull { cause ->
                    cause.message?.let { text ->
                        NON_FINITE_MESSAGE.find(text)?.groupValues?.get(1)
                            ?: GUARD_MESSAGE.find(text)?.groupValues?.get(1)
                    }
                }
        }

        /**
         * How every statement computes dates, whatever the configured settings: a `toStartOf…` of a `DateTime64` or a
         * `Date32` keeps its type and range (1900 to 2299), instead of a `DateTime` or a `Date` that wraps an instant
         * before 1970.
         */
        private val DATE_SETTINGS: Map<String, String> = mapOf("enable_extended_results_for_datetime_functions" to "1")

        /** How every statement writes its rows: plain JSON numbers, ISO-8601 instants, no number as `null`. */
        private val OUTPUT_SETTINGS: Map<String, String> = ClickHouseJsonRows.SETTINGS + mapOf(
            "output_format_json_quote_64bit_integers" to "0",
            "output_format_json_quote_decimals" to "0",
            // A NaN or an infinity comes as text ([ClickHouseStatement.floats]); unquoted it would be a null.
            "output_format_json_quote_denormals" to "1",
            "date_time_output_format" to "iso",
            // A Decimal is its value, 2.5, without the zeros that fill its column's scale: an exact one's has 38.
            "output_format_decimal_trailing_zeros" to "0",
            "cancel_http_readonly_queries_on_client_close" to "1",
        )

        /** `max_execution_time` of [timeout] in whole seconds, rounded up and at least 1, since `0` means unlimited. */
        fun timeoutSettings(timeout: Duration?): Map<String, String> {
            val seconds = timeoutSeconds(timeout) ?: return emptyMap()
            return mapOf(
                "max_execution_time" to seconds.toString(),
                "timeout_overflow_mode" to "throw",
            )
        }

        /** Whole seconds that fit inside `client-v2`'s `Int` millisecond `socket_timeout`. */
        private const val MAX_NETWORK_SECONDS: Long = Int.MAX_VALUE.toLong() / 1_000L

        /**
         * Per-query client network timeout in milliseconds for [timeout]: one second past `max_execution_time` (capped
         * at [Int.MAX_VALUE] ms), so a live server returns `TIMEOUT_EXCEEDED` first while a silent server fails near
         * the query's budget instead of waiting for the client's default operation timeout.
         */
        fun networkTimeoutMillis(timeout: Duration?): Long? {
            val seconds = timeoutSeconds(timeout) ?: return null
            val bounded = seconds.coerceAtMost(MAX_NETWORK_SECONDS - NETWORK_TIMEOUT_MARGIN_SECONDS)
            return (bounded + NETWORK_TIMEOUT_MARGIN_SECONDS) * 1_000L
        }

        private fun timeoutSeconds(timeout: Duration?): Long? {
            if (timeout == null) return null
            val seconds = timeout.toSeconds() + if (timeout.toNanosPart() > 0) 1 else 0
            return seconds.coerceAtLeast(1)
        }

        /**
         * A server's `TIMEOUT_EXCEEDED` (159) or `TOO_SLOW` (160) under [timeout] as the statement's timeout
         * ([StorageTimeoutException]), a guarded non-finite refusal as its named [QueryExecutionException], ClickHouse
         * being unavailable as such ([ClickHouseFailures]), anything else as it is.
         */
        fun translate(error: Exception, timeout: Duration?): Exception = when {
            timeout != null && ClickHouseFailures.codeOf(error) in TIMEOUT_CODES ->
                StorageTimeoutException(timeout, error)
            else -> nonFiniteMessageOf(error)?.let { QueryExecutionException(it, error) }
                ?: ClickHouseFailures.translate(error)
        }
    }
}
