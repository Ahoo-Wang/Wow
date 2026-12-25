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

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch.core.ClosePointInTimeRequest
import co.elastic.clients.elasticsearch.core.OpenPointInTimeRequest
import co.elastic.clients.elasticsearch.core.SearchRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.query.error.checkExecution
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.VirtualThreads
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/**
 * A point in time over one index, which pages of one stream, composite aggregation, or paged rewrite read so the index
 * does not change under them: opened when the session starts, renewed periodically in the background while the session
 * runs so a slow consumer does not outlive the keep-alive (#10758), and closed when it ends, fails, or is cancelled.
 */
internal class ElasticsearchPointInTime(
    private val client: ElasticsearchAsyncClient,
    private val indexName: String,
    keepAlive: Duration,
    /**
     * Where background renewals run, never the collector's dispatcher: a consumer that blocks its thread would hold
     * them up. [VirtualThreads.dispatcher] runs each session's renewals independently so a slow DNS lookup or
     * connection open in one session never stalls renewals or shutdown of another.
     */
    private val renewals: CoroutineDispatcher = VirtualThreads.dispatcher,
) {
    internal val keepAliveValue = keepAlive.toMillis().let {
        if (it % MILLIS_PER_MINUTE == 0L) "${it / MILLIS_PER_MINUTE}m" else "${it}ms"
    }

    private val renewalIntervalMillis: Long = (keepAlive.toMillis() / RENEWALS_PER_KEEP_ALIVE).coerceAtLeast(1L)

    internal class Session(id: String) {
        private val current = AtomicReference(id)

        val id: String
            get() = current.get()

        fun update(next: String?) {
            next?.takeIf(String::isNotBlank)?.let(current::set)
        }

        /** A renewal replaces only the id it was sent with: a page search that answered meanwhile is newer. */
        fun renewed(sent: String, next: String?) {
            next?.takeIf(String::isNotBlank)?.let { current.compareAndSet(sent, it) }
        }
    }

    /** The flow of [block] over a point in time opened for it and closed after it. */
    fun <T> use(timeout: Duration?, block: suspend FlowCollector<T>.(Session) -> Unit): Flow<T> = flow {
        withSession(timeout) { session -> block(session) }
    }

    /**
     * Runs [block] over a point in time opened for it, kept alive while it runs, and closed when it ends, fails, or is
     * cancelled.
     */
    suspend fun <R> withSession(timeout: Duration? = null, block: suspend (Session) -> R): R {
        val session = open(timeout)
        try {
            return coroutineScope {
                val keeper = launch(renewals) { keepOpen(session) }
                try {
                    block(session)
                } finally {
                    keeper.cancel()
                }
            }
        } finally {
            withContext(NonCancellable) {
                // A point in time not closed expires with its keep-alive: closing it is cleanup, not the result.
                runCatching { close(session) }
            }
        }
    }

    /**
     * Renews periodically while the session is open. `withTimeoutOrNull` ends the wait so the next attempt can run; the
     * underlying HTTP request is bounded by the client's response timeout.
     */
    private suspend fun keepOpen(session: Session) {
        while (true) {
            delay(renewalIntervalMillis)
            withTimeoutOrNull(renewalIntervalMillis) { renew(session) }
        }
    }

    /** Never fails the stream: the page on hand may be the last, and the next search reports any real loss. */
    private suspend fun renew(session: Session) {
        val sent = session.id
        try {
            val answer = client.search(renewalOf(sent), Void::class.java).awaitElasticsearch()
            session.renewed(sent, answer.pitId())
            val failed = answer.shards().failed().toInt()
            if (failed > 0) {
                log.debug {
                    "A point in time renewal of [$indexName] had $failed failed shards; it will be tried again."
                }
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Renewal is best-effort; page searches surface real failures.
            failure: Throwable,
        ) {
            if (Fatals.isFatal(failure)) throw failure
            currentCoroutineContext().ensureActive()
            log.debug(failure) { "A point in time of [$indexName] was not renewed; it will be tried again." }
        }
    }

    private fun renewalOf(id: String): SearchRequest = SearchRequest.of {
        // `match_all` reaches every shard (unlike `match_none`, which pre-filtering can skip); size 0 with total hits
        // disabled stops at the start of each segment without reading documents.
        it.query { query -> query.matchAll { all -> all } }
            .size(0)
            .trackTotalHits { hits -> hits.enabled(false) }
            .allowPartialSearchResults(true)
            .pit { pit -> pit.id(id).keepAlive { time -> time.time(keepAliveValue) } }
    }

    private suspend fun open(timeout: Duration?): Session {
        val response = client.openPointInTime(
            OpenPointInTimeRequest.of { request ->
                request.index(indexName).keepAlive { it.time(keepAliveValue) }
            },
        ).awaitElasticsearchQuery(timeout)
        checkExecution(response.id().isNotBlank()) { "Elasticsearch returned an empty PIT ID." }
        return Session(response.id())
    }

    private suspend fun close(session: Session) {
        client.closePointInTime(ClosePointInTimeRequest.of { it.id(session.id) }).awaitElasticsearch()
    }

    private companion object {
        const val MILLIS_PER_MINUTE = 60_000L
        const val RENEWALS_PER_KEEP_ALIVE = 4L
        private val log = KotlinLogging.logger(ElasticsearchPointInTime::class.java.name)
    }
}
