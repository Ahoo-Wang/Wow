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

package me.ahoo.wow.query.error

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.redacted
import java.math.BigDecimal
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * A query the caller got right that the server failed to run: a cursor position that does not encode, a stored record
 * or backend row that breaks integrity (a non-finite number), a storage that failed. [QueryErrors.FAILED] (HTTP 500),
 * never a [me.ahoo.wow.query.schema.QueryViolation]: the caller cannot fix it by changing the request, but where
 * [message] asks for fewer records at a time.
 *
 * [message] is returned to clients, so it names what failed without internal detail; [cause] stays server-side.
 */
@WowSpi
open class QueryExecutionException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause), QueryError {
    override val errorCode: String
        get() = QueryErrors.FAILED

    override val message: String
        get() = checkNotNull(super.message)
}

/** Throws a [QueryExecutionException] with [message] unless [value] holds. */
@InternalWowApi
inline fun checkExecution(value: Boolean, message: () -> String) {
    if (!value) throw QueryExecutionException(message())
}

/**
 * A query that ran out of the execution time its budget gives it: [QueryErrors.TIMEOUT] (HTTP 504).
 * The backend received the same [timeout] to bound the statement natively (`statement_timeout`, `maxTimeMS`); the core
 * enforces it as well, so a backend that ignores it still fails here.
 */
@WowSpi
class QueryTimeoutException(
    val timeout: Duration,
    cause: Throwable? = null,
) : QueryExecutionException("Query exceeded its execution timeout of ${timeout.inMillisText()} ms.", cause) {
    override val errorCode: String
        get() = QueryErrors.TIMEOUT
}

/** This duration in milliseconds, its fraction kept (`0.999` for 999 µs), so a timeout below one never reads `0`. */
private fun Duration.inMillisText(): String =
    BigDecimal.valueOf(seconds).add(BigDecimal.valueOf(nano.toLong(), NANO_SCALE)).movePointRight(MILLI_SHIFT)
        .stripTrailingZeros().toPlainString()

private const val NANO_SCALE = 9
private const val MILLI_SHIFT = 3

/**
 * A query the storage could not run because it was unreachable or did not answer in time, a backend's
 * [me.ahoo.wow.spi.StorageUnavailableException] as [cause]: [QueryErrors.STORAGE_UNAVAILABLE] (HTTP 503). The same
 * query may pass once the storage is back.
 */
@InternalWowApi
class QueryStorageUnavailableException(cause: Throwable? = null) :
    QueryExecutionException("Query storage is unavailable; retry later.", cause) {
    override val errorCode: String
        get() = QueryErrors.STORAGE_UNAVAILABLE
}

/**
 * A query its store's [QueryBulkhead] did not admit: the [store] already runs [maxConcurrent] queries,
 * so this one was not run. [QueryErrors.BUSY] (HTTP 429, with `Retry-After`); the same query may pass later. The
 * message names no store: its name is the server's configuration. Its cause is a [StorageBusyException] naming the
 * store, which a subscription handler that ran the query retries as backpressure.
 */
@InternalWowApi
class QueryBusyException(
    val store: String,
    val maxConcurrent: Int,
) : QueryExecutionException(
    "The query's store already runs as many queries as it allows at once; retry later.",
    StorageBusyException("The query store [$store] runs as many queries as it allows at once ($maxConcurrent)."),
) {
    override val errorCode: String
        get() = QueryErrors.BUSY
}

/**
 * A query whose computed value went beyond a double's range on its backend, an underflow to zero included:
 * [QueryErrors.OUT_OF_RANGE] (HTTP 400). PostgreSQL fails the statement for it, where the other backends answer the
 * value as none (an underflow as 0), as `AggregationExpression`'s finite doubles say; running it again fails the same
 * way. [cause] is the store's own error, kept server-side.
 */
@WowSpi
class QueryOutOfRangeException(cause: Throwable? = null) : QueryExecutionException(
    "A computed value went beyond a double's range on this backend; narrow the operands, or compute from stored fields.",
    cause,
) {
    override val errorCode: String
        get() = QueryErrors.OUT_OF_RANGE
}

/**
 * A query of a dataset that is served but cannot be queried now ([me.ahoo.wow.query.dataset.QueryDataset.unavailable],
 * 7.2b-2): [QueryErrors.DATASET_UNAVAILABLE] (HTTP 409). The message names the dataset and the
 * [reason], fixed words such as `needs revision`; what made it so stays with whoever marked it. A type's snapshots or
 * events, or a dataset fed by a sink, are refused so too while their table, view or index is removed under its record
 * or sink checkpoint ([snapshotsRemoved], [eventsRemoved], [sinkTableRemoved]), unreadable by the account
 * ([sinkTableUnreadable]), or backed by a missing source table ([sourceTableMissing]); the store or database is logged,
 * not told. So is a type's snapshot or `events` query whose table the store holds and its `query-data-source` does not
 * see.
 */
@InternalWowApi
class QueryDatasetUnavailableException(
    val ref: QueryModelRef,
    val reason: String,
) : QueryExecutionException("Dataset [$ref] cannot be queried now: $reason.") {
    constructor(dataset: DatasetName, reason: String) : this(QueryModelRef.Dataset(dataset), reason)

    override val errorCode: String
        get() = QueryErrors.DATASET_UNAVAILABLE

    @InternalWowApi
    companion object {
        /**
         * The refusal of a query of [type]'s snapshots while their table in the store named [store] is removed under
         * its record: it holds nothing the log committed before, so nothing is answered from it. The message names no
         * store, as [QueryBusyException]'s does not: the store and what restores it are logged, once per type and
         * store, at WARN. [unmade] names the table where the store creates none (`ddl: none`): a raised generation
         * alone leaves it missing there, and one put back before the raise is not told from one that stands.
         */
        fun snapshotsRemoved(
            type: AggregateType,
            store: String,
            unmade: String? = null,
        ): QueryDatasetUnavailableException {
            val ref = QueryModelRef.Snapshot(type)
            if (removedLogged.add(ref to "snapshots:$store")) {
                log.warn {
                    "Snapshots of [$type] were removed from the store [$store] and are not served until they are " +
                        "filled again from the log: ${refill(unmade)}"
                }
            }
            return QueryDatasetUnavailableException(
                ref,
                "its snapshots were removed from their store, and are not served until they are filled again from " +
                    "the log",
            )
        }

        /** What fills a removed table again, with [unmade] made first where the store creates none. */
        private fun refill(unmade: String?): String = if (unmade == null) {
            "raise $GENERATION and restart the nodes."
        } else {
            "its ddl is none, so it creates nothing, and raising the generation alone does not bring them back. Stop " +
                "every node that serves its queries, create $unmade, raise $GENERATION, then start the nodes: " +
                "created while they serve, it would be answered from as it is, empty."
        }

        /** What an operator raises to have a removed table filled again. */
        private const val GENERATION = "the generation of its snapshot table there (snapshot.generation, or " +
            "query.snapshot.generation for a query copy)"

        /**
         * The refusal of an `events` query of [type] while its events index in the store named [store] is missing under
         * an advanced sink checkpoint (or on a node that runs no sink): nothing is answered from it until a raised sink
         * generation fills it again from the log. The store and remedy are logged once per type and store at WARN.
         */
        fun eventsRemoved(type: AggregateType, store: String): QueryDatasetUnavailableException {
            val ref = QueryModelRef.Events(type)
            if (removedLogged.add(ref to "events:$store")) {
                log.warn {
                    "Events index of [$type] is missing from the store [$store] and is not served until it is filled " +
                        "again from the log: raise the store's sink generation (wow.stores.$store.sink.generation) " +
                        "and restart the nodes."
                }
            }
            return QueryDatasetUnavailableException(
                ref,
                "its events index was removed from its store, and is not served until it is filled again from the log",
            )
        }

        /**
         * The refusal of a query of [dataset] while a sink table or materialized view it reads or depends on ([tables]
         * in [database]) is missing under an advanced sink checkpoint (or on a node that runs no sink): nothing is
         * answered from it until a raised sink generation fills it again from the log. Internal database and table
         * names are logged once at WARN and omitted from the public message.
         */
        fun sinkTableRemoved(
            dataset: DatasetName,
            database: String,
            tables: Collection<String>,
        ): QueryDatasetUnavailableException {
            val ref = QueryModelRef.Dataset(dataset)
            val missing = tables.distinct().sorted().joinToString(", ")
            if (removedLogged.add(ref to "sink:$database:$missing")) {
                log.warn {
                    "Dataset [$dataset] cannot be queried because ClickHouse sink table(s) [$missing] in database " +
                        "[$database] are missing: raise the sink generation (wow.clickhouse.sink.generation) and " +
                        "restart the nodes so the warehouse is filled again from the log."
                }
            }
            return QueryDatasetUnavailableException(
                ref,
                "its warehouse tables or views were removed, and are not served until they are filled again from the " +
                    "log",
            )
        }

        /**
         * The refusal of a query of [dataset] while a sink table it reads or depends on ([table] in [database]) is
         * hidden from `system.tables` because this service's ClickHouse account lacks grants on it (`EXISTS TABLE`
         * returned `ACCESS_DENIED`): never treated as cold-start empty and never misreported as removed. Internal
         * database and table names are logged once at WARN (with any [cause] redacted via [Throwable.redacted] and any
         * parsed [requiredGrant]) and omitted from the public message.
         */
        fun sinkTableUnreadable(
            dataset: DatasetName,
            database: String,
            table: String,
            cause: Throwable? = null,
            requiredGrant: String? = null,
        ): QueryDatasetUnavailableException {
            val ref = QueryModelRef.Dataset(dataset)
            val key = if (requiredGrant != null) {
                "sink-grant:$database:$table:$requiredGrant"
            } else {
                "sink-grant:$database:$table"
            }
            if (removedLogged.add(ref to key)) {
                val hint = requiredGrant?.let { "missing grant: $it" }
                    ?: "grant SELECT on the table or view to the query account"
                val message = "Dataset [$dataset] cannot be queried because this service's ClickHouse account lacks " +
                    "grants to inspect [$database.$table] ($hint)."
                if (cause == null) log.warn { message } else log.warn(cause.redacted()) { message }
            }
            return QueryDatasetUnavailableException(
                ref,
                "its warehouse table is not readable by this service's account",
            )
        }

        /**
         * The refusal of a query of [dataset] while its warehouse view or distributed table ([table] in [database]) is
         * intact, but an underlying source table or database it reads from (named in [missingSource] when known) does
         * not exist. Internal database and table names are logged once at WARN and omitted from the public message.
         */
        fun sourceTableMissing(
            dataset: DatasetName,
            database: String,
            table: String,
            missingSource: String? = null,
        ): QueryDatasetUnavailableException {
            val ref = QueryModelRef.Dataset(dataset)
            val key = if (missingSource != null) {
                "source-missing:$database:$table:$missingSource"
            } else {
                "source-missing:$database:$table"
            }
            if (removedLogged.add(ref to key)) {
                val detail = if (missingSource != null) {
                    "source table [$missingSource] read by [$database.$table]"
                } else {
                    "an underlying source table or database of [$database.$table]"
                }
                log.warn {
                    "Dataset [$dataset] cannot be queried because $detail does not exist: " +
                        "restore the missing source table or republish the dataset."
                }
            }
            return QueryDatasetUnavailableException(
                ref,
                "a source table or database it reads from does not exist",
            )
        }

        private val log = KotlinLogging.logger { }

        private val removedLogged: MutableSet<Pair<QueryModelRef, String>> = ConcurrentHashMap.newKeySet()
    }
}
