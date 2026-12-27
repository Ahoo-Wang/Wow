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

import com.clickhouse.client.api.ConnectionInitiationException
import com.clickhouse.client.api.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import kotlin.coroutines.resumeWithException

/**
 * Tells ClickHouse being unreachable or overloaded from a defect: the first is a [StorageUnavailableException], so a
 * query answers 503 instead of a broken schema and a subscription pauses its partition, the second stays the client's
 * exception.
 *
 * Unavailable are a connection the client could not open, which it reports as a [ConnectionInitiationException]
 * (refused, timed out, no answer, an unknown host), any [IOException] in the cause chain (socket timeouts, HTTP
 * 502/503 connect failures, connection resets, and premature stream ends), the server's codes for overload, lost
 * Keeper, full disk, unreachable shards, lost or stale replicas ([UNAVAILABLE_CODES]), and
 * [MEMORY_LIMIT_EXCEEDED_CODE] (241) when the server hit its total memory limit (`(total)`); of those, a server at its
 * capacity ([BUSY_CODES]) is a [StorageBusyException]. A statement that ran past its own `max_execution_time` is that
 * statement's timeout, and a statement past a query's or user's memory limit stays that statement's failure, not the
 * store's.
 */
@InternalWowApi
object ClickHouseFailures {
    /** The server codes of a ClickHouse that cannot take the statement now, whatever the statement. */
    val UNAVAILABLE_CODES: Set<Int> = setOf(
        202, // TOO_MANY_SIMULTANEOUS_QUERIES
        203, // NO_FREE_CONNECTION
        209, // SOCKET_TIMEOUT
        210, // NETWORK_ERROR
        225, // NO_ZOOKEEPER
        242, // TABLE_IS_READ_ONLY
        243, // NOT_ENOUGH_SPACE
        252, // TOO_MANY_PARTS
        279, // ALL_CONNECTION_TRIES_FAILED
        285, // TOO_FEW_LIVE_REPLICAS
        ALL_REPLICAS_ARE_STALE_CODE, // ALL_REPLICAS_ARE_STALE
        999, // KEEPER_EXCEPTION
    )

    /** The server codes of a ClickHouse at its capacity: too many queries at once, no connection free. */
    val BUSY_CODES: Set<Int> = setOf(202, 203)

    /** The server code for a table that does not exist (`UNKNOWN_TABLE`). */
    const val UNKNOWN_TABLE_CODE: Int = 60

    /** The server code for a database that does not exist (`UNKNOWN_DATABASE`). */
    const val UNKNOWN_DATABASE_CODE: Int = 81

    /** The server code for an exceeded memory limit (`MEMORY_LIMIT_EXCEEDED`). */
    const val MEMORY_LIMIT_EXCEEDED_CODE: Int = 241

    /** The server code for no replica within `max_replica_delay_for_distributed_queries` (`ALL_REPLICAS_ARE_STALE`). */
    internal const val ALL_REPLICAS_ARE_STALE_CODE: Int = 369

    /** The server code for a missing privilege (`ACCESS_DENIED`). */
    const val ACCESS_DENIED_CODE: Int = 497

    private val TOTAL_MEMORY_LIMIT = Regex("""Memory limit \(total\)|\(total\) memory limit""", RegexOption.IGNORE_CASE)
    private const val MAX_CAUSES = 8

    /** The server's error code of [failure] or the first of its causes that carries one; null when none does. */
    fun codeOf(failure: Throwable): Int? = serverFailureOf(failure)?.first

    /** Whether [failure] reports a missing ClickHouse table (`60`) or database (`81`). */
    fun isMissingObject(failure: Throwable): Boolean =
        codeOf(failure).let { it == UNKNOWN_TABLE_CODE || it == UNKNOWN_DATABASE_CODE }

    /** The server's error message of [failure] or the first of its causes that carries one; null when none does. */
    internal fun messageOf(failure: Throwable): String? = serverFailureOf(failure)?.second

    /** Whether [failure], or one of its causes, says ClickHouse cannot be reached or cannot take a statement now. */
    fun isUnavailable(failure: Throwable): Boolean = causes(failure).any {
        it is ConnectionInitiationException || it is IOException
    } || isUnavailableServerFailure(failure)

    private fun isUnavailableServerFailure(failure: Throwable): Boolean {
        val (code, message) = serverFailureOf(failure) ?: return false
        return code in UNAVAILABLE_CODES ||
            (code == MEMORY_LIMIT_EXCEEDED_CODE && message != null && TOTAL_MEMORY_LIMIT.containsMatchIn(message))
    }

    private fun serverFailureOf(failure: Throwable): Pair<Int, String?>? = causes(failure).firstNotNullOfOrNull {
        when (it) {
            is ServerException -> it.code to it.message
            is ClickHouseStreamException -> it.code?.let { code -> code to it.message }
            else -> null
        }
    }

    /**
     * [failure] as a [StorageBusyException] when ClickHouse is at its capacity ([BUSY_CODES]), a
     * [StorageUnavailableException] when it [isUnavailable], else as it is.
     */
    fun translate(failure: Exception): Exception = when {
        failure is StorageUnavailableException -> failure
        codeOf(failure) in BUSY_CODES -> StorageBusyException("ClickHouse is at its capacity; retry later.", failure)
        isUnavailable(failure) -> StorageUnavailableException("ClickHouse is unavailable; retry later.", failure)
        else -> failure
    }

    private fun causes(failure: Throwable): Sequence<Throwable> =
        generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_CAUSES)
}

/**
 * Waits for the client's response, which the caller closes; one that arrives after the wait was cancelled is closed
 * here, since nothing else holds it, which releases its HTTP connection to the client's pool (#5796).
 *
 * The client's future is not cancelled: cancelled, it would drop the response its request still returns. A client
 * with synchronous operations (client-v2's default) answers with a future already completed, so the response is the
 * caller's at once.
 */
@InternalWowApi
suspend fun <R : AutoCloseable> CompletableFuture<R>.awaitResponse(): R =
    suspendCancellableCoroutine { continuation ->
        whenComplete { response, failure ->
            if (failure == null) {
                // Nobody waits for a late response: closing it is cleanup, never a failure of its own.
                continuation.resume(response) { _, late, _ -> runCatching { late.close() } }
            } else {
                continuation.resumeWithException((failure as? CompletionException)?.cause ?: failure)
            }
        }
    }

/** Runs [block] on this dispatcher, ClickHouse being unavailable thrown as a [StorageUnavailableException]. */
@Suppress("TooGenericExceptionCaught") // Any failure of the client is translated, then rethrown.
internal suspend fun <T> CoroutineDispatcher.clickhouse(block: suspend CoroutineScope.() -> T): T = withContext(this) {
    try {
        block()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        throw ClickHouseFailures.translate(failure)
    }
}
