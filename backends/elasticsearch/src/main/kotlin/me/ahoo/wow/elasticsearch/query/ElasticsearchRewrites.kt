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
import jakarta.json.JsonArray
import jakarta.json.JsonNumber
import jakarta.json.JsonObject
import jakarta.json.JsonString
import jakarta.json.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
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
 * looks at it at most once each [FOLLOW_INTERVAL], apart from the query, and runs it again, after a back-off, when it
 * did not end clean and a run again may end otherwise. Nothing looks at a debt while no query comes: the queries are
 * what need it. A debt persisted in the index mapping's `_meta` is resumed by another node or after a restart
 * ([resume]) and cleared once its task ends ([clear], #8958).
 */
internal class ElasticsearchRewrites(
    private val client: ElasticsearchAsyncClient,
    /** Starts the rewrite of [index]'s documents for the fields named, in the background: its task's id. */
    private val rewrite: suspend (index: String, fields: List<String>) -> String,
    /** Whether [index] maps any of the fields named now, read from the cluster. */
    private val mapped: suspend (index: String, fields: List<String>) -> Boolean,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /**
     * Where the looks run, apart from the queries that ask for them, so that none holds a query. Each launch is one
     * look, bounded by the client's own timeouts; none is a loop.
     */
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("wow-elasticsearch-rewrites")),
    /** Clears the persisted rewrite debt for [fields] on [index] once the rewrite has ended (#8958). */
    private val clear: suspend (index: String, fields: List<String>) -> Unit = { _, _ -> },
    /**
     * Rewrites [index]'s earlier documents in pages, skipping documents refused with HTTP 400 so every other document
     * is indexed (#8959). Runs when `_update_by_query` aborts on its first malformed document.
     */
    private val rewritePaged: suspend (
        index: String,
        fields: List<String>,
        active: () -> Boolean,
    ) -> PagedRewriteResult,
) {
    private val owed = ConcurrentHashMap<String, Debt>()

    /** Whether [index] owes a rewrite. */
    fun owes(index: String): Boolean = owed.containsKey(index)

    /**
     * [index] owes a rewrite of its earlier documents for [fields], which [map] maps; [map] answers whether every node
     * acknowledged the mapping. The debt is recorded before the mapping is put, so a mapping the cluster applied whose
     * call did not return still owes it: then the debt stays, unconfirmed, and [map]'s failure is thrown. Once mapped
     * and acknowledged, the rewrite starts now, after a refresh; unacknowledged, at a look after a back-off. One it
     * owed already is replaced, its fields kept: a rewrite indexes every document again. A rewrite that does not start
     * stays owed, for a look after a back-off.
     */
    suspend fun owe(index: String, fields: List<String>, map: suspend () -> Boolean) {
        val debt = owed.merge(index, Debt(fields, timeSource)) { owing, more ->
            Debt((owing.fields + more.fields).distinct(), timeSource)
        }!!
        // A debt is made claimed, by this call until it returns: no look starts it beside this one.
        try {
            var acknowledged: Boolean? = null
            try {
                acknowledged = map()
            } finally {
                if (acknowledged == null) debt.mapFailed()
            }
            if (acknowledged == true) {
                start(index, debt)
            } else {
                val wait = debt.backOff(clear = true)
                log.warn {
                    "Elasticsearch index [$index] mapped ${debt.fields}, and not every node acknowledged it yet; the " +
                        "rewrite of its earlier documents runs in $wait, after a refresh, at a query of the index."
                }
            }
        } finally {
            debt.release()
        }
    }

    /**
     * Resumes a rewrite debt persisted in [index]'s mapping `_meta` for [fields] (for example after a restart or on
     * another node, #8958): if this node already tracks a debt covering every field in [fields], does nothing;
     * otherwise records the merged debt, refreshes the index and starts the rewrite.
     */
    suspend fun resume(index: String, fields: List<String>) {
        if (fields.isEmpty()) return
        var added: Debt? = null
        owed.compute(index) { _, existing ->
            if (existing != null && fields.all { it in existing.fields }) {
                existing
            } else {
                val merged = if (existing == null) fields.distinct() else (existing.fields + fields).distinct()
                Debt(merged, timeSource).also { added = it }
            }
        }
        val debt = added ?: return
        try {
            start(index, debt)
        } finally {
            debt.release()
        }
    }

    /**
     * Has the rewrite [index] owes looked at, if any, when it is due and no other look holds it; returns the look it
     * launched, or null. An index that owes nothing costs one map read. The look runs apart from the caller, a query of
     * the index, and never fails it, delays it or changes its answer: the rewrite is done once its task ended clean;
     * run again, after a refresh and a back-off, when its task was cancelled, is gone, or failed in a way a run again
     * may not (a search or a rejected write), and when it did not start; given up, logged as an error, when a document
     * does not fit the mapping, which every run would meet again. A look that fails is logged, and the rewrite stays
     * owed for a look after a back-off.
     */
    fun follow(index: String): Job? {
        val debt = owed[index] ?: return null
        if (!debt.claim()) return null
        // Release inside finally so release happens-before Job.join() resumes; invokeOnCompletion covers
        // an already-cancelled scope that never enters the body, guarded by compareAndSet so it can never
        // release a later claim.
        val released = AtomicBoolean(false)
        val releaseOnce = {
            if (released.compareAndSet(false, true)) debt.release()
        }
        var launched = false
        return try {
            scope.launch {
                try {
                    look(index, debt)
                } finally {
                    releaseOnce()
                }
            }.apply {
                launched = true
                invokeOnCompletion { releaseOnce() }
            }
        } finally {
            if (!launched) releaseOnce()
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever fails a look leaves the rewrite owed, for a later look.
    private suspend fun look(index: String, debt: Debt) {
        try {
            if (debt.done) return finish(index, debt)
            if (debt.paged) return runPaged(index, debt)
            val task = debt.task ?: return start(index, debt)
            val status = read(task)
            if (status != null && !status.completed()) return
            val ended = if (status == null) Ended("its task [$task] is gone", again = true) else endOf(status)
            ended(index, debt, ended)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val wait = debt.backOff(clear = false)
            log.warn(failure) {
                "Elasticsearch index [$index]: the look at the rewrite of its earlier documents for ${debt.fields} " +
                    "failed ($failure); the rewrite stays owed, and is looked at again in $wait, at a query of the " +
                    "index."
            }
        }
    }

    /** The task [task] as the cluster reports it; null when the cluster does not know it: its result is gone. */
    @Suppress("TooGenericExceptionCaught") // A task the cluster does not know is answered; the look takes the rest.
    private suspend fun read(task: String): GetTasksResponse? = try {
        client.tasks().get { it.taskId(task) }.awaitElasticsearch()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        if (!gone(failure)) throw failure
        null
    }

    private suspend fun ended(index: String, debt: Debt, ended: Ended?) {
        when {
            ended == null -> {
                debt.markDone()
                log.info { "Elasticsearch index [$index] indexed its earlier documents again for ${debt.fields}." }
                finish(index, debt)
            }
            !ended.again -> {
                debt.usePaged()
                log.warn {
                    "Elasticsearch index [$index]: the rewrite of its earlier documents for ${debt.fields} " +
                        "${ended.why}; continuing with a paged rewrite that skips documents whose values do not fit " +
                        "the mapping."
                }
                runPaged(index, debt)
            }
            else -> {
                val wait = debt.backOff(clear = true)
                log.warn {
                    "Elasticsearch index [$index]: the rewrite of its earlier documents for ${debt.fields} " +
                        "${ended.why}; it runs again in $wait, after a refresh, at a query of the index."
                }
            }
        }
    }

    /**
     * Runs the paged skip-on-400 rewrite for [debt] on [index], then logs the refused documents (if any), marks the
     * debt done and clears `_meta.wow_rewrite` (#8959). If the debt was superseded while paging, returns without
     * modifying the newer debt.
     */
    private suspend fun runPaged(index: String, debt: Debt) {
        val result = rewritePaged(index, debt.fields) { owed[index] === debt }
        if (!result.completed || owed[index] !== debt) return
        debt.markDone()
        if (result.refusedCount > 0) {
            log.error {
                "Elasticsearch index [$index]: the paged rewrite of its earlier documents for ${debt.fields} " +
                    "indexed ${result.updated} documents and skipped ${result.refusedCount} refused documents: " +
                    "${result.describeRefused()}. It is not run again: documents whose values do not fit the " +
                    "mapping of these fields fail every run. Those refused documents are not found by these fields " +
                    "until each is written again, or the index is rebuilt: a snapshot index by rebuilding its " +
                    "aggregate's snapshots, an events index by raising its store's sink generation (Operate, " +
                    "Elasticsearch, Rebuild)."
            }
        } else {
            log.info {
                "Elasticsearch index [$index] indexed its earlier documents again for ${debt.fields} in pages " +
                    "(${result.updated} updated)."
            }
        }
        finish(index, debt)
    }

    /** Clears the persisted debt for [debt] on [index] and drops it from [owed], unless a newer debt replaced it. */
    private suspend fun finish(index: String, debt: Debt) {
        if (owed[index] !== debt) return
        clear(index, debt.fields)
        owed.remove(index, debt)
    }

    /**
     * Refreshes [index], so the rewrite sees every document written before its mapping, and starts the rewrite [debt]
     * owes. A rewrite that does not start keeps the debt, with no task, for a look after a back-off ([follow]).
     */
    @Suppress("TooGenericExceptionCaught") // Whatever stops the rewrite's start leaves it owed.
    private suspend fun start(index: String, debt: Debt) {
        try {
            if (debt.unconfirmed && !confirm(index, debt)) return
            val refresh = client.indices().refresh { it.index(index) }.awaitElasticsearch()
            val failed = refresh.shards()?.failed()?.toInt() ?: 0
            check(failed == 0) { "its refresh failed on $failed shard copies" }
            debt.started(rewrite(index, debt.fields))
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val wait = debt.backOff(clear = true)
            log.warn(failure) {
                "Elasticsearch index [$index] did not start the rewrite of its earlier documents for ${debt.fields} " +
                    "($failure); it runs again in $wait, after a refresh, at a query of the index."
            }
        }
    }

    /**
     * Whether the mapping of [debt]'s fields, whose call failed, is on [index]: then the rewrite is owed. When none is,
     * nothing is: the debt is dropped, and the load that maps them again owes the rewrite again.
     */
    private suspend fun confirm(index: String, debt: Debt): Boolean {
        if (mapped(index, debt.fields)) return true
        owed.remove(index, debt)
        log.info {
            "Elasticsearch index [$index] does not map ${debt.fields}: their mapping failed, and no rewrite of its " +
                "earlier documents is owed until a schema load maps them."
        }
        return false
    }

    /** How the task [status] reports ended unclean, and whether a run again may end otherwise; null for a clean end. */
    private fun endOf(status: GetTasksResponse): Ended? {
        status.error()?.let { return Ended("failed (${it.type()})", again = true) }
        val response = status.response()?.toJson()?.asJsonObject()
            ?: return Ended("ended with no response", again = true)
        // A sliced task reports each slice's cancellation in the slice: one cancelled alone leaves the top unmarked.
        val slices = (response["slices"] as? JsonArray).orEmpty().map { it as? JsonObject }
        (listOf(response) + slices).firstNotNullOfOrNull { it?.getString("canceled", null)?.takeIf(String::isNotEmpty) }
            ?.let { return Ended("was cancelled ($it)", again = true) }
        // A search timeout ends the task early, with no failure: the documents after it were not reached.
        if (response.getBoolean("timed_out", false)) return Ended("timed out", again = true)
        val failures = response.getJsonArray("failures")
        if (failures == null || failures.isEmpty()) return null
        // A document refused as it is, a bulk failure (one naming its document) with a 400, is refused by every run;
        // anything else may pass the next one: a rejection, a block, a search failure (a scroll lost with its node).
        val refused = failures.firstOrNull { failure ->
            (failure as? JsonObject)?.get("id") is JsonString && statusOf(failure) == BAD_REQUEST
        } ?: return Ended("failed on ${failures.size} documents (${describe(failures.first())})", again = true)
        return Ended("failed on ${failures.size} documents, the first refused ${describe(refused)}", again = false)
    }

    /**
     * One failure of a rewrite's response: a bulk failure's document id, or a search failure's index and shard, its
     * status and its cause's type, never Elasticsearch's free-form reason, which quotes a preview of the value
     * ([me.ahoo.wow.elasticsearch.ElasticsearchFailures]).
     */
    private fun describe(failure: JsonValue): String {
        val fields = failure as? JsonObject ?: return "an unreadable failure"
        val id = (fields["id"] as? JsonString)?.string
        val where = if (id != null) {
            "document [$id]"
        } else {
            "shard [${fields["shard"]}] of [${(fields["index"] as? JsonString)?.string}]"
        }
        val cause = (fields["cause"] ?: fields["reason"]) as? JsonObject
        val type = (cause?.get("type") as? JsonString)?.string
        return "$where (status ${statusOf(failure)}, $type)"
    }

    private fun statusOf(failure: JsonValue): Int =
        ((failure as? JsonObject)?.get("status") as? JsonNumber)?.intValue() ?: 0

    /** Whether [failure] says the task is not known to the cluster: its result is gone, or it never was. */
    private fun gone(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause?.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSES)
            .any { it is ElasticsearchException && it.status() == ElasticsearchFailures.NOT_FOUND }

    /** How a rewrite's task ended unclean: [why], and whether it runs [again]. */
    private class Ended(val why: String, val again: Boolean)

    /**
     * A rewrite an index owes: of [fields], its task once started. A look is [claim]ed by one caller at a time, with a
     * compare-and-set, and is due [FOLLOW_INTERVAL] after the last while its task runs, and a back-off after a failed
     * attempt, doubling up to [MAX_RETRY_WAIT]. Only the holder of the claim changes it.
     */
    private class Debt(val fields: List<String>, private val time: TimeSource) {
        /** Held by the one caller looking at it: its [owe] until its start returns, then a [follow]'s look. */
        private val looking = AtomicBoolean(true)

        @Volatile
        var task: String? = null
            private set

        @Volatile
        private var lookedAt: TimeMark = time.markNow()

        @Volatile
        private var wait: Duration = FOLLOW_INTERVAL

        /** The attempts that failed; the claim orders its holders. */
        private var failures = 0

        /**
         * Whether this caller looks now: the last look is [wait] old and no other caller holds the claim. It never
         * waits: a caller that loses the claim goes on.
         */
        fun claim(): Boolean {
            if (lookedAt.elapsedNow() < wait || !looking.compareAndSet(false, true)) return false
            // A look that ended between the two reads marked its own time: this one is not due after all.
            if (lookedAt.elapsedNow() < wait) {
                looking.set(false)
                return false
            }
            lookedAt = time.markNow()
            return true
        }

        fun release() = looking.set(false)

        /** Whether its mapping's call failed: the mapping may not be on the index, and is read before a rewrite. */
        @Volatile
        var unconfirmed: Boolean = false
            private set

        /** Whether `_update_by_query` met a refused document and the rewrite now runs in pages (#8959). */
        @Volatile
        var paged: Boolean = false
            private set

        fun usePaged() {
            paged = true
            task = null
        }

        /** Whether the rewrite itself ended (clean or given up), leaving only clearing the persisted `_meta` debt. */
        @Volatile
        var done: Boolean = false
            private set

        fun markDone() {
            done = true
        }

        /** Its mapping's call failed: no task, and the mapping is read before a rewrite, after a back-off. */
        fun mapFailed() {
            unconfirmed = true
            backOff(clear = true)
        }

        /** Its rewrite started as [task]: looked at again [FOLLOW_INTERVAL] from now. */
        fun started(task: String) {
            unconfirmed = false
            this.task = task
            lookedAt = time.markNow()
            wait = FOLLOW_INTERVAL
        }

        /** An attempt failed: no task when [clear], and the next look after the back-off it answers. */
        fun backOff(clear: Boolean): Duration {
            if (clear) task = null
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
        const val BAD_REQUEST = 400

        val log = KotlinLogging.logger {}
    }
}
