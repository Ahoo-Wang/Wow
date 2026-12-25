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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ShardStatistics
import co.elastic.clients.elasticsearch.core.CountResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.search.ResponseBody
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import kotlinx.coroutines.future.await
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException

private const val MAX_TIMEOUT_CAUSE_DEPTH = 8
private val QUERY_TIMEOUT_STATUSES = setOf(408, 504)

/** [timeout] in whole milliseconds, rounded up and at least 1ms, formatted for Elasticsearch's `timeout` parameter. */
internal fun timeoutValue(timeout: Duration): String {
    val millis = timeout.toMillis()
    val rounded = if (timeout > Duration.ofMillis(millis)) millis + 1 else millis
    return "${rounded.coerceAtLeast(1)}ms"
}

/** Applies [timeout] to this search request when present. */
internal fun SearchRequest.Builder.withTimeout(timeout: Duration?): SearchRequest.Builder =
    timeout?.let { timeout(timeoutValue(it)) } ?: this

/** Whether [failure] represents a timeout from the transport or Elasticsearch. */
internal fun isQueryTimeout(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }
        .take(MAX_TIMEOUT_CAUSE_DEPTH)
        .any { cause ->
            cause is SocketTimeoutException ||
                cause is TimeoutException ||
                (cause is ElasticsearchException && cause.status() in QUERY_TIMEOUT_STATUSES)
        }

/**
 * Awaits a query request to Elasticsearch: maps transport-level timeouts and timeout HTTP statuses under [timeout] to
 * [StorageTimeoutException], an answer longer than the client holds to a failure that names the limit, since no retry
 * gets past it, and all other transient/store failures through [ElasticsearchFailures.translate].
 */
internal suspend fun <T> CompletableFuture<T>.awaitElasticsearchQuery(timeout: Duration?): T = try {
    await()
} catch (failure: ElasticsearchException) {
    throw queryTimeoutOf(timeout, failure) ?: ElasticsearchFailures.translate(failure)
} catch (failure: IOException) {
    ElasticsearchFailures.tooLarge(failure)?.let {
        throw QueryExecutionException(
            "Elasticsearch's answer to the query is too large to read, so ask for fewer records at a time, or read with " +
                "a cursor: ${it.message}.",
            it,
        )
    }
    throw queryTimeoutOf(timeout, failure) ?: ElasticsearchFailures.translate(failure)
} catch (failure: TimeoutException) {
    throw StorageTimeoutException(timeout ?: Duration.ZERO, failure)
}

private fun queryTimeoutOf(timeout: Duration?, failure: Throwable): StorageTimeoutException? =
    if (timeout != null && isQueryTimeout(failure)) StorageTimeoutException(timeout, failure) else null

internal fun <T> ResponseBody<T>.requireComplete(timeout: Duration?): ResponseBody<T> = apply {
    if (timedOut()) {
        throw StorageTimeoutException(timeout ?: Duration.ZERO)
    }
    shards().requireNoFailures("search", timeout)
}

internal fun CountResponse.requireComplete(): CountResponse = apply {
    shards().requireNoFailures("count", null)
}

/** Requires that no shard copy of [index] failed the refresh: a search would miss the writes of one that failed. */
internal fun RefreshResponse.requireComplete(index: String) {
    val failed = shards()?.failed()?.toInt() ?: 0
    if (failed > 0) {
        throw StorageUnavailableException("Elasticsearch's refresh of [$index] failed on $failed shard copies.")
    }
}

private fun ShardStatistics.requireNoFailures(operation: String, timeout: Duration?) {
    if (failed().toLong() > 0L) {
        throw ElasticsearchFailures.shardFailure(operation, this, timeout)
    }
}
