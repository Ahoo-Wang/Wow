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
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch.tasks.GetTasksResponse
import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.json.JsonObject
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The rewrites of earlier documents the indices owe once a payload field was mapped on them
 * ([ElasticsearchStateMappings.manage]), until their tasks end clean (#8953). A rewrite reads the index as last
 * refreshed, so each run refreshes it first: a document written just before the mapping is indexed again too. Its
 * task runs in the background ([rewrite] starts it and answers its id); [follow], which each query of the index calls,
 * looks at it at most once each [FOLLOW_INTERVAL] and runs it again, after a back-off, when it did not end clean and
 * a run again may end otherwise. Nothing looks at a debt while no query comes: the queries are what need it. A debt
 * lives as long as this node: one owed when the node stops is lost (#8958).
 */
internal class ElasticsearchRewrites(
    private val client: ElasticsearchAsyncClient,
    /** Starts the rewrite of [index]'s documents for the fields named, in the background: its task's id. */
    private val rewrite: suspend (index: String, fields: List<String>) -> String,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val owed = ConcurrentHashMap<String, Debt>()

    /** Whether [index] owes a rewrite. */
    fun owes(index: String): Boolean = owed.containsKey(index)

    /**
     * [index] owes a rewrite of its earlier documents for [fields], just mapped: started now, after a refresh. One it
     * owed already is replaced, its fields kept: a rewrite indexes every document again.
     */
    suspend fun owe(index: String, fields: List<String>) {
        val debt = owed.merge(index, Debt(fields, timeSource)) { owing, more ->
            Debt((owing.fields + more.fields).distinct(), timeSource)
        }!!
        start(index, debt)
    }

    /**
     * Looks at the rewrite [index] owes, if any, when it is due: done once its task ended clean; run again, after a
     * refresh and a back-off, when its task was cancelled, is gone, or failed in a way a run again may not (a search or
     * a rejected write), and when it did not start; given up, with a warning, when a document does not fit the
     * mapping, which every run would meet again. It never fails: a query of the index calls it, and a read of the task
     * that fails is tried again at the next look.
     */
    @Suppress("TooGenericExceptionCaught") // Any failure to read the task leaves the debt for the next look.
    suspend fun follow(index: String) {
        val debt = owed[index] ?: return
        if (!debt.due()) return
        try {
            val task = debt.task
            if (task == null) {
                start(index, debt)
                return
            }
            val status = try {
                client.tasks().get { it.taskId(task) }.awaitElasticsearch()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (!gone(failure)) {
                    log.debug(failure) { "Reading the rewrite task [$task] of Elasticsearch index [$index] failed." }
                    return
                }
                null
            }
            if (status != null && !status.completed()) return
            val ended = if (status == null) Ended("its task [$task] is gone", again = true) else endOf(status)
            when {
                ended == null -> {
                    owed.remove(index, debt)
                    log.info { "Elasticsearch index [$index] indexed its earlier documents again for ${debt.fields}." }
                }
                !ended.again -> {
                    owed.remove(index, debt)
                    log.warn {
                        "Elasticsearch index [$index]: the rewrite of its earlier documents for ${debt.fields} " +
                            "${ended.why}; it is not run again: a document does not fit the mapping of these fields, " +
                            "and every run would meet it."
                    }
                }
                else -> {
                    val wait = debt.failed()
                    log.warn {
                        "Elasticsearch index [$index]: the rewrite of its earlier documents for ${debt.fields} " +
                            "${ended.why}; it runs again in $wait, at the next query of the index."
                    }
                }
            }
        } finally {
            debt.looked()
        }
    }

    /**
     * Refreshes [index], so the rewrite sees every document written before its mapping, and starts the rewrite [debt]
     * owes. A rewrite that does not start keeps the debt, with no task, for a look after a back-off ([follow]).
     */
    @Suppress("TooGenericExceptionCaught") // Whatever stops the rewrite's start leaves it owed.
    private suspend fun start(index: String, debt: Debt) {
        try {
            client.indices().refresh { it.index(index) }.awaitElasticsearch()
            debt.started(rewrite(index, debt.fields))
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            val wait = debt.failed()
            log.warn(failure) {
                "Elasticsearch index [$index] did not start the rewrite of its earlier documents for ${debt.fields} " +
                    "($failure); it runs again in $wait, at the next query of the index."
            }
        }
    }

    /** How the task [status] reports ended unclean, and whether a run again may end otherwise; null for a clean end. */
    private fun endOf(status: GetTasksResponse): Ended? {
        status.error()?.let { return Ended("failed (${it.type()}: ${it.reason()})", again = true) }
        val response = status.response()?.toJson()?.asJsonObject()
            ?: return Ended("ended with no response", again = true)
        response.getString("canceled", null)?.takeIf { it.isNotEmpty() }?.let {
            return Ended("was cancelled ($it)", again = true)
        }
        val failures = response.getJsonArray("failures")
        if (failures == null || failures.isEmpty()) return null
        // A document refused as it is (a 4xx but a rejection, 429) is refused by every run; a rejection or a search
        // failure may pass the next one.
        val refused = failures.any { failure ->
            val code = (failure as? JsonObject)?.getInt("status", 0) ?: 0
            code in CLIENT_ERRORS && code != TOO_MANY_REQUESTS
        }
        return Ended("failed on ${failures.size} documents (${failures.first()})", again = !refused)
    }

    /** Whether [failure] says the task is not known to the cluster: its result is gone, or it never was. */
    private fun gone(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause?.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSES)
            .any { it is ElasticsearchException && it.status() == ElasticsearchFailures.NOT_FOUND }

    /** How a rewrite's task ended unclean: [why], and whether it runs [again]. */
    private class Ended(val why: String, val again: Boolean)

    /**
     * A rewrite an index owes: of [fields], its task once started. A look is [due] [FOLLOW_INTERVAL] after the last
     * while its task runs, and a back-off after a failed attempt, doubling up to [MAX_RETRY_WAIT].
     */
    private class Debt(val fields: List<String>, private val time: TimeSource) {
        @Volatile
        var task: String? = null
            private set

        private var lookedAt: TimeMark = time.markNow()
        private var wait: Duration = FOLLOW_INTERVAL
        private var failures = 0
        private var looking = false

        /** Whether this caller looks now: none is looking, and the last look is [wait] old. */
        @Synchronized
        fun due(): Boolean {
            if (looking || lookedAt.elapsedNow() < wait) return false
            looking = true
            lookedAt = time.markNow()
            return true
        }

        @Synchronized
        fun looked() {
            looking = false
        }

        /** Its rewrite started as [task]: looked at again [FOLLOW_INTERVAL] from now. */
        @Synchronized
        fun started(task: String) {
            this.task = task
            lookedAt = time.markNow()
            wait = FOLLOW_INTERVAL
        }

        /** An attempt failed: no task, and the next look after the back-off it answers. */
        @Synchronized
        fun failed(): Duration {
            task = null
            failures++
            lookedAt = time.markNow()
            wait = (FOLLOW_INTERVAL * (1 shl (failures - 1).coerceAtMost(MAX_DOUBLINGS))).coerceAtMost(MAX_RETRY_WAIT)
            return wait
        }
    }

    private companion object {
        /** At most one look at a rewrite's task in this long, per index ([follow]). */
        val FOLLOW_INTERVAL: Duration = 10.seconds

        /** The longest back-off before a failed rewrite runs again. */
        val MAX_RETRY_WAIT: Duration = 10.minutes

        const val MAX_DOUBLINGS = 6
        const val MAX_CAUSES = 8
        const val TOO_MANY_REQUESTS = 429
        val CLIENT_ERRORS = 400..499

        val log = KotlinLogging.logger {}
    }
}
