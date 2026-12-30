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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.query.QuerySettings
import com.clickhouse.data.ClickHouseFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetWarehouse
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetWarehouseException
import me.ahoo.wow.analytics.catalog.domain.dataset.Described
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseJsonRows
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.VirtualThreads
import tools.jackson.databind.node.ObjectNode
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The datasets' views on a ClickHouse server, over the host's client-v2 [client]: a publication
 * creates its database if it is not there, runs its DDL, queries the view for no row and reads its columns back (a new
 * view the server refuses to query, or whose column a dataset cannot serve, such as a map, is dropped again and
 * refused, while a view that already existed is left in place); the end of a retirement drops the views. The account
 * needs `CREATE DATABASE`, `CREATE VIEW`, `DROP VIEW` and `SELECT` on the datasets' database, and `SELECT` on the
 * sources the views read.
 *
 * Only what the server itself said of a statement is a refusal, a [DatasetWarehouseException] ([describe] gives
 * [Described.Refused] for one). An outage, or an answer cut short, is a [StorageUnavailableException], and any other failure goes on as it
 * came: neither says anything of the view.
 */
@OptIn(InternalWowApi::class)
class ClickHouseDatasetWarehouse(
    private val client: Client,
    private val callTimeout: Duration = DEFAULT_CALL_TIMEOUT,
) : DatasetWarehouse {
    init {
        require(callTimeout.isPositive()) { "callTimeout must be positive." }
    }

    override suspend fun create(artifact: DatasetArtifact): List<SourceColumn> = warehouseOperation {
        execute("CREATE DATABASE IF NOT EXISTS ${ClickHouseSql.identifier(artifact.database)}")
        val existed = viewExists(artifact.database, artifact.view)
        execute(artifact.ddl)
        probe(artifact, dropOnRefusal = !existed)
        val columns = columns(artifact.database, artifact.view)
        val unserved = columns.filterNot {
            DatasetCompiler.isHiddenAccess(it.name) || ClickHouseDatasetColumns.servable(it.type)
        }
        if (unserved.isNotEmpty()) {
            if (!existed) dropViews(artifact.database, listOf(artifact.view))
            throw DatasetWarehouseException(
                "a dataset serves no column of the types of ${unserved.map { "${it.name} ${it.type}" }}.",
            )
        }
        columns
    }

    /**
     * Runs [select] for no row, so the server plans it against its tables as they are now: a `DESCRIBE` of a view may
     * answer from the view's own metadata.
     */
    override suspend fun describe(select: String): Described = try {
        Described.Columns(warehouseOperation { plannedColumns("($select)") })
    } catch (refused: DatasetWarehouseException) {
        Described.Refused(refused.message ?: "Warehouse rejected dataset query")
    }

    /** Reads the publication of [artifact] back as every query node does ([PublishedDatasetDescriptors.unreadable]). */
    override fun unreadable(artifact: DatasetArtifact): List<String> = PublishedDatasetDescriptors.unreadable(artifact)

    /**
     * Queries [artifact]'s view for no row, as a query node will query it: the server stores a view without planning
     * every query of it. When [dropOnRefusal] is true (this call created the view), a view it refuses is dropped, as
     * far as it can be, before the refusal is thrown; an already-existing view is left in place so a refused command
     * never takes down a served version.
     */
    private suspend fun probe(artifact: DatasetArtifact, dropOnRefusal: Boolean) {
        try {
            plannedColumns(ClickHouseSql.qualified(artifact.database, artifact.view))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // The client raises a failure of any type, told apart below.
            failed: Exception,
        ) {
            val verdict = translateFailure(failed)
            if (dropOnRefusal && verdict is DatasetWarehouseException) dropRefused(artifact, verdict)
            throw verdict
        }
    }

    /**
     * Whether [database].[view] already exists before this call runs DDL: returns true when present or hidden
     * (`ACCESS_DENIED`), failing safe so a refused probe never drops a view this call did not create.
     */
    private suspend fun viewExists(database: String, view: String): Boolean {
        val settings = ClickHouseMetadata.querySettings(
            ClickHouseFormat.JSONEachRow,
            ClickHouseCatalogProtocol.READ_SETTINGS + ClickHouseJsonRows.SETTINGS,
        )
        val lookup = ClickHouseMetadata.existence {
            queryRows(ClickHouseMetadata.existsTableSql(database, view), emptyMap(), settings) { body ->
                ClickHouseMetadata.decodeExists(ClickHouseJsonRows.objects(body).toList())
            }
        }
        return lookup != ObjectLookup.Absent
    }

    private suspend fun dropRefused(artifact: DatasetArtifact, refused: DatasetWarehouseException) {
        try {
            dropViews(artifact.database, listOf(artifact.view))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever kept the view there, the refusal is what is told.
            failed: Exception,
        ) {
            refused.addSuppressed(failed)
        }
    }

    /**
     * The columns of [from], a table or a query in parentheses, as the result of a query of it for no row is headed. The
     * server writes both lines, names and types, even for no row: an answer without them was cut short, and refuses
     * nothing.
     */
    private suspend fun plannedColumns(from: String): List<SourceColumn> {
        val header = header("SELECT * FROM $from LIMIT 0")
        if (header.size != 2 || header[0].size() != header[1].size()) {
            throw StorageUnavailableException("ClickHouse answered without the query's columns; retry later.")
        }
        val names = header[0].values().map { it.asString() }
        val types = header[1].values().map { it.asString() }
        return names.zip(types) { name, type -> SourceColumn(name, type) }
    }

    override suspend fun drop(database: String, views: List<String>) {
        warehouseOperation { dropViews(database, views) }
    }

    private suspend fun dropViews(database: String, views: List<String>) {
        views.forEach { execute("DROP VIEW IF EXISTS ${ClickHouseSql.qualified(database, it)}") }
    }

    private suspend fun columns(database: String, view: String): List<SourceColumn> {
        val settings = ClickHouseMetadata.querySettings(
            ClickHouseFormat.JSONEachRow,
            ClickHouseCatalogProtocol.READ_SETTINGS + ClickHouseJsonRows.SETTINGS,
        )
        return queryRows(ClickHouseMetadata.COLUMNS_SQL, ClickHouseMetadata.tableParams(database, view), settings) {
            ClickHouseJsonRows.objects(it).map { row ->
                SourceColumn(row["name"].asString(), row["type"].asString())
            }.toList()
        }
    }

    private suspend fun header(sql: String) = queryRows(
        sql,
        emptyMap(),
        ClickHouseMetadata.querySettings(
            ClickHouseFormat.JSONCompactEachRowWithNamesAndTypes,
            ClickHouseCatalogProtocol.READ_SETTINGS + ClickHouseJsonRows.SETTINGS,
        ),
    ) { ClickHouseJsonRows.arrays(it).toList() }

    private suspend fun <T> queryRows(
        sql: String,
        parameters: Map<String, Any>,
        settings: QuerySettings,
        parse: (InputStream) -> T,
    ): T = runInterruptible(VirtualThreads.dispatcher) {
        val future = client.query(sql, parameters, settings)
        awaitFuture(future).use { response -> parse(response.inputStream) }
    }

    private suspend fun execute(sql: String) {
        runInterruptible(VirtualThreads.dispatcher) {
            awaitFuture(client.execute(sql)).close()
        }
    }

    private suspend fun <T> warehouseOperation(block: suspend () -> T): T {
        val outerContext = currentCoroutineContext()
        val timedOut = AtomicBoolean(false)
        return try {
            withTimeout(callTimeout) {
                try {
                    block()
                } finally {
                    if (!currentCoroutineContext().isActive && outerContext.isActive) {
                        timedOut.set(true)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            outerContext.ensureActive()
            throw classifyCancellation(cancelled, timedOut.get())
        } catch (
            @Suppress("TooGenericExceptionCaught") // The client raises a failure of any type, told apart below.
            failed: Exception,
        ) {
            outerContext.ensureActive()
            throw classifyOperationFailure(failed, timedOut.get())
        }
    }

    private fun classifyCancellation(cancelled: CancellationException, timedOut: Boolean): Exception =
        if (timedOut || cancelled is TimeoutCancellationException) timeoutException(cancelled) else cancelled

    private fun classifyOperationFailure(failed: Exception, timedOut: Boolean): Exception = when {
        failed is DatasetWarehouseException -> failed
        failed is StorageUnavailableException -> failed
        timedOut || hasInterruptedCause(failed) -> timeoutException(failed)
        else -> translateFailure(failed)
    }

    private fun timeoutException(cause: Throwable? = null): StorageUnavailableException =
        StorageUnavailableException("ClickHouse dataset warehouse timed out after $callTimeout; retry later.", cause)

    private fun hasInterruptedCause(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSES)
            .any { it is InterruptedException || it is InterruptedIOException }

    /**
     * [failed] as the refusal it is when the server gave it a code, else as it came: the client's own failure, or an
     * HTTP error without ClickHouse's code ([ServerException.CODE_UNKNOWN]), such as a proxy's, refuses no statement.
     */
    private fun translateFailure(failed: Exception): Exception {
        val translated = ClickHouseFailures.translate(failed)
        if (translated is StorageUnavailableException) return translated
        return when (val code = ClickHouseFailures.codeOf(failed)) {
            null, ServerException.CODE_UNKNOWN -> failed
            in NO_VERDICT_CODES -> StorageUnavailableException(
                "ClickHouse gave no verdict for the dataset view (code $code); retry later.",
                failed,
            )
            else -> DatasetWarehouseException(failed.message ?: failed.javaClass.name, failed)
        }
    }

    internal companion object {
        /** Upper bound per warehouse operation, keeping multi-step decisions below the 2-minute decision bound. */
        val DEFAULT_CALL_TIMEOUT: Duration = 30.seconds

        private const val MAX_CAUSES = 8

        /**
         * Reads bounded `JSONEachRow` rows from [client] on a virtual thread that interrupts blocking calls (such as
         * `client-v2`'s synchronous `client.query`) on coroutine cancellation and closes any late response so pooled
         * connections never leak.
         */
        internal suspend fun readJsonRows(
            client: Client,
            sql: String,
            parameters: Map<String, Any>,
        ): List<ObjectNode> = try {
            runInterruptible(VirtualThreads.dispatcher) {
                val settings = ClickHouseMetadata.querySettings(
                    ClickHouseFormat.JSONEachRow,
                    ClickHouseCatalogProtocol.READ_SETTINGS + ClickHouseJsonRows.SETTINGS,
                )
                awaitFuture(client.query(sql, parameters, settings)).use { response ->
                    collectJsonRows(response.inputStream)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Any client failure is translated, matching ClickHouseJsonRows.
            failure: Exception,
        ) {
            throw ClickHouseFailures.translate(failure)
        }

        private fun collectJsonRows(body: InputStream): List<ObjectNode> {
            val rows = ArrayList<ObjectNode>()
            ClickHouseJsonRows.objects(body).forEach { row ->
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("ClickHouse row read cancelled")
                }
                rows.add(row)
            }
            return rows
        }

        private fun <R : AutoCloseable> awaitFuture(future: CompletableFuture<R>): R = try {
            future.get()
        } catch (interrupted: InterruptedException) {
            // Close any late response that arrives after interruption so its pooled connection is released.
            future.whenComplete { late, failure ->
                if (failure == null) runCatching { late?.close() }
            }
            throw interrupted
        } catch (execution: ExecutionException) {
            val cause = execution.cause ?: execution
            throw (cause as? CompletionException)?.cause ?: cause
        }

        /**
         * Server error codes for which ClickHouse did not decide whether a view or query is valid: treated as
         * [StorageUnavailableException] here rather than a verdict, besides those that are one for every statement
         * ([ClickHouseFailures.UNAVAILABLE_CODES]), while codes such as `60` and `497` remain verdicts.
         */
        val NO_VERDICT_CODES: Set<Int> = setOf(
            159, // TIMEOUT_EXCEEDED
            160, // TOO_SLOW
            164, // READONLY
            201, // QUOTA_EXCEEDED
            236, // ABORTED
            241, // MEMORY_LIMIT_EXCEEDED
            394, // QUERY_WAS_CANCELLED
            425, // SYSTEM_ERROR
            439, // CANNOT_SCHEDULE_TASK
            452, // SETTING_CONSTRAINT_VIOLATION
            473, // DEADLOCK_AVOIDED
            516, // AUTHENTICATION_FAILED
            745, // SERVER_OVERLOADED
        )
    }
}
