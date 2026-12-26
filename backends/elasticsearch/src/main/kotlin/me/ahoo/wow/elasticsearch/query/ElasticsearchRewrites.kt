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
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.spi.redacted
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The rewrites of earlier documents the indices owe once a payload field was mapped on them
 * ([ElasticsearchStateMappings.manage]), until one run of each has ended clean (#8953). Every node that loads the
 * schema follows the same run, which the index itself records ([RewriteMeta], #10755): however many nodes start, one
 * task runs, at the rate one task is given.
 *
 * What a node does at a look depends on what the index records then:
 * - **nothing**: the rewrite is done, by whichever node; the debt is dropped.
 * - **a task**: it is followed. Any node that finds it ended clean settles it: the fields it covered are owed no more,
 *   and a field mapped while it ran gets a run of its own. One that failed, was cancelled, timed out or is gone is
 *   taken off the record, and runs again after a back-off. One that stopped at a document that does not fit the
 *   mapping goes on in pages, which skip such documents (#8959).
 * - **a claim of another node**: that node is about to start a task, or rewrites the index in pages and renews its
 *   claim as it goes. A claim that stays the same for `staleClaimTimeout`, on the clock of the node that looks, is one
 *   whose node stopped: it is taken over.
 * - **neither**: the node claims the run, waits `claimWait`, and starts the task only when its claim still stands.
 *
 * Elasticsearch replaces a mapping's `_meta` whole and compares nothing, so the claim narrows the race between nodes
 * and does not close it: a write held up for longer than the wait can still start a second task. That costs time, never
 * a document: each task indexes the documents again as they are.
 *
 * A look runs apart from the schema load or the query that asks for it, and holds up neither. [follow], which each
 * query of the index calls, looks at most once each [RewriteDebt.FOLLOW_INTERVAL]; nothing looks while no query comes:
 * the queries are what need the rewrite.
 */
internal class ElasticsearchRewrites(
    private val client: ElasticsearchAsyncClient,
    /** Starts the rewrite of [index]'s documents for the fields named, in the background: its task's id. */
    private val rewrite: suspend (index: String, fields: List<String>) -> String,
    /** What the indices record of the rewrites they owe, which the nodes share. */
    private val records: RewriteRecords,
    /**
     * Rewrites [index]'s earlier documents in pages, skipping documents refused with HTTP 400 so every other document
     * is indexed (#8959), and stops before a page once [onPage] answers that it is no longer this node's to run.
     */
    private val rewritePaged: suspend (index: String, onPage: suspend () -> Boolean) -> PagedRewriteResult,
    /** Where the looks run. Each launch is one look, bounded by the client's own timeouts; none is a loop. */
    private val scope: CoroutineScope,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /** Waits out a claim; a test passes one that does not wait. */
    private val pause: suspend (Duration) -> Unit = { delay(it) },
    /** How long a claim must stand before its node acts on it: longer than a write of another node is under way. */
    private val claimWait: Duration = DEFAULT_CLAIM_WAIT,
    /** How long another node's claim may stay unchanged before its node is taken for stopped. */
    private val staleClaimTimeout: Duration = DEFAULT_STALE_CLAIM_TIMEOUT,
    /** How often a rewrite in pages renews its claim: several times within [staleClaimTimeout]. */
    private val pagedHeartbeatInterval: Duration = DEFAULT_PAGED_HEARTBEAT,
) {
    private val outcomes = ElasticsearchRewriteOutcomes(client)
    private val owed = ConcurrentHashMap<String, RewriteDebt>()
    private val observed = ConcurrentHashMap<String, ObservedRewrite>()

    /** Whether this node follows a rewrite [index] owes. */
    fun owes(index: String): Boolean = owed.containsKey(index)

    /**
     * Current freshness signal for [index], read from in-memory state only (#10373):
     * - [FreshnessSignal.HELD] (`behind`) after a paged rewrite on this node skipped refused documents;
     * - [FreshnessSignal.REBUILDING] while this node follows or observes an unfinished rewrite;
     * - `null` when no rewrite is owed or observed.
     */
    fun freshness(index: String): FreshnessSignal? {
        val debt = owed[index]
        if (debt != null) return if (debt.held) FreshnessSignal.HELD else FreshnessSignal.REBUILDING
        return if (observed.containsKey(index)) FreshnessSignal.REBUILDING else null
    }

    /**
     * Records what a read-only node (`ddl: validate` or `ddl: none`) saw in [index]'s `_meta.wow_rewrite` without
     * taking the rewrite over (#10373): queries report `rebuilding` while [fields] is non-empty, and [follow]
     * re-reads the mapping apart from queries at most once each [RewriteDebt.FOLLOW_INTERVAL].
     */
    fun observe(index: String, fields: List<String>) {
        if (fields.isEmpty()) {
            observed.remove(index)
            return
        }
        if (owed.containsKey(index)) return
        observed.putIfAbsent(index, ObservedRewrite(timeSource))
    }

    /**
     * [index] owes a rewrite of its earlier documents for [fields], which [map] maps and records as owed in one
     * request; [map] answers whether every node of the cluster acknowledged it. The debt is remembered before the
     * request, so a mapping the cluster applied whose call did not return is looked at too: then [map]'s failure is
     * thrown, and a look after a back-off reads from the index whether it is owed. Once mapped and acknowledged, the
     * look is launched now, and answered; unacknowledged, it waits for a back-off. A debt this node had already is
     * replaced, its fields kept.
     */
    suspend fun owe(index: String, fields: List<String>, map: suspend () -> Boolean): Job? {
        // A debt is made held, by this call until its look ends: no query's look runs beside it.
        observed.remove(index)
        val debt = owed.merge(index, RewriteDebt(fields, timeSource)) { owing, more ->
            RewriteDebt((owing.fields + more.fields).distinct(), timeSource, owing.expected)
        }!!
        var mapped = false
        var refused = false
        try {
            mapped = map()
        } catch (failure: ElasticsearchException) {
            // A 4xx client error (such as a 400 mapper conflict when another node mapped a field otherwise) proves
            // Elasticsearch refused the request and mapped nothing of it.
            if (failure.status() in CLIENT_ERROR_STATUS) refused = true
            throw failure
        } finally {
            // For every normal return (`true` or `false`) and every unknown failure (timeout, I/O, cancellation, 5xx),
            // the cluster may have applied the mapping while another node's concurrent stale `_meta` write dropped its
            // debt (#9416): keep the fields expected so the next look restores any that are actually mapped on the
            // index (`records.owe` filters out fields absent from the index mapping).
            if (!refused) debt.expected = (debt.expected + fields).distinct()
            if (!mapped) {
                debt.backOff()
                debt.release()
            }
        }
        if (mapped) return launchLook(index, debt)
        log.warn {
            "Elasticsearch index [$index] mapped ${debt.fields}, and not every node acknowledged it yet; the " +
                "rewrite of its earlier documents runs in ${debt.wait}, after a refresh, at a query of the index."
        }
        return null
    }

    /**
     * Follows the rewrite of [fields] that [index]'s mapping `_meta` records as owed, as after a restart or on another
     * node (#8958): answers the look it launches, which starts a run only when no other node has one. Null when this
     * node follows a debt of every one of [fields] already.
     */
    fun resume(index: String, fields: List<String>): Job? {
        if (fields.isEmpty()) return null
        observed.remove(index)
        var added: RewriteDebt? = null
        owed.compute(index) { _, existing ->
            if (existing != null && fields.all { it in existing.fields }) {
                existing
            } else {
                RewriteDebt(
                    (existing?.fields.orEmpty() + fields).distinct(),
                    timeSource,
                    existing?.expected.orEmpty(),
                ).also { added = it }
            }
        }
        val debt = added ?: return null
        return launchLook(index, debt)
    }

    /**
     * Has the rewrite [index] owes looked at, if any, when it is due and no other look holds it; returns the look it
     * launched, or null. An index that owes nothing costs one map read. The look runs apart from the caller, a query of
     * the index, and never fails it, delays it or changes its answer. A look that fails is logged, and the rewrite
     * stays owed for a look after a back-off.
     */
    fun follow(index: String): Job? {
        val debt = owed[index]
        if (debt != null) return if (debt.hold()) launchLook(index, debt) else null
        val observer = observed[index] ?: return null
        return if (observer.hold()) launchObserve(index, observer) else null
    }

    /** Launches a read-only mapping check for [observer], which the caller holds, and releases it once it ends. */
    private fun launchObserve(index: String, observer: ObservedRewrite): Job =
        launchHeld(observer::release) { checkObserved(index, observer) }

    /** Launches a look at [debt], which the caller holds, and releases it once the look ends. */
    private fun launchLook(index: String, debt: RewriteDebt): Job =
        launchHeld(debt::release) { look(index, debt) }

    /** Runs [block] on [scope] while releasing the caller's hold once on completion or cancellation. */
    private fun launchHeld(release: () -> Unit, block: suspend () -> Unit): Job {
        // Release inside finally so release happens-before Job.join() resumes; invokeOnCompletion covers
        // an already-cancelled scope that never enters the body, guarded by compareAndSet so it can never
        // release a later hold.
        val released = AtomicBoolean(false)
        val releaseOnce = {
            if (released.compareAndSet(false, true)) release()
        }
        var launched = false
        return try {
            scope.launch {
                try {
                    block()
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

    @Suppress("TooGenericExceptionCaught")
    private suspend fun checkObserved(index: String, observer: ObservedRewrite) {
        try {
            if (records.read(index) == null) {
                observed.remove(index, observer)
            } else {
                observer.standBy()
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val wait = observer.backOff()
            log.warn(failure.redacted()) {
                "Elasticsearch index [$index]: reading the rewrite record of its mapping failed " +
                    "(${failure.javaClass.simpleName}); queries keep reporting rebuilding, and the mapping is " +
                    "read again in $wait."
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever fails a look leaves the rewrite owed, for a later look.
    private suspend fun look(index: String, debt: RewriteDebt) {
        try {
            if (debt.held) {
                val record = records.read(index) ?: return drop(index, debt)
                if (debt.owns(record.claim)) {
                    records.change(index) { if (debt.owns(it.claim)) it.stopped() else it }
                }
                debt.standBy()
                return
            }
            // Only the record is left to change of a run that ended: it is not run, nor read, again.
            debt.settling?.let { return settle(index, debt, it) }
            val record = recorded(index, debt) ?: return drop(index, debt)
            val task = record.task ?: debt.task
            if (task == null) proceed(index, debt, record) else lookAt(task, index, debt, record)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: TaskReadForbiddenException) {
            logLookFailure(index, debt, failure.cause ?: failure, " (check the cluster privilege monitor)")
        } catch (failure: Exception) {
            logLookFailure(index, debt, failure, "")
        }
    }

    private fun logLookFailure(index: String, debt: RewriteDebt, failure: Throwable, hint: String) {
        val wait = debt.backOff()
        log.warn(failure) {
            "Elasticsearch index [$index]: the look at the rewrite of its earlier documents for ${debt.fields} " +
                "failed ($failure)$hint; the rewrite stays owed, and is looked at again in $wait, at a query of " +
                "the index."
        }
    }

    /**
     * What [index] records now. At the first look since this node mapped fields, those the record lacks are put back: a
     * write of another node that read `_meta` before them dropped them (#9416).
     */
    private suspend fun recorded(index: String, debt: RewriteDebt): RewriteMeta? {
        val record = records.read(index)
        val dropped = debt.expected - record?.fields.orEmpty().toSet()
        val whole = if (dropped.isEmpty()) record else records.owe(index, dropped)
        debt.expected = emptyList()
        return whole
    }

    /**
     * Looks at [task]: the one [record] names, or else the one this node followed last, which a write of another node
     * took off the record. While that one runs it is put back, so that no other is started beside it.
     */
    private suspend fun lookAt(task: String, index: String, debt: RewriteDebt, record: RewriteMeta) {
        val named = record.task != null
        if (named) adopt(index, debt, record)
        val outcome = readOutcome(task)
        when {
            outcome is RewriteOutcome.Unclean -> retry(index, debt, task, outcome.why)
            outcome is RewriteOutcome.Running -> if (!named) publish(index, debt, task, debt.covers)
            !named -> {
                // It ended, and another node dealt with it: the record alone says what is next.
                debt.forget()
                proceed(index, debt, record)
            }
            outcome is RewriteOutcome.Refused -> {
                log.warn {
                    "Elasticsearch index [$index]: the rewrite of its earlier documents for ${record.covers} " +
                        "${outcome.why}; continuing with a paged rewrite that skips documents whose values do not " +
                        "fit the mapping."
                }
                debt.refuse()
                page(index, debt, record)
            }
            else -> {
                log.info { "Elasticsearch index [$index] indexed its earlier documents again for ${record.covers}." }
                settle(index, debt, record.covers)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Task-read 403 is distinguished from index-write 403 for operator guidance.
    private suspend fun readOutcome(task: String): RewriteOutcome = try {
        outcomes.of(task)
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        if (ElasticsearchFailures.hasStatus(failure, ElasticsearchFailures.FORBIDDEN)) {
            throw TaskReadForbiddenException(failure)
        }
        throw failure
    }

    /**
     * [task] ended early or is gone: takes it off the record, unless another node recorded the next one already, and
     * leaves the next run to a look after a back-off.
     */
    private suspend fun retry(index: String, debt: RewriteDebt, task: String, why: String) {
        val covers = debt.covers
        records.change(index) { if (it.task == task) it.stopped() else it }
        debt.forget()
        val wait = debt.backOff()
        log.warn {
            "Elasticsearch index [$index]: the rewrite of its earlier documents for $covers $why; it runs again in " +
                "$wait, after a refresh, at a query of the index."
        }
    }

    /**
     * The rewrite of [done] ended: takes those fields off the record, which any node may do, and repeat. Goes on with
     * what is still owed, a field mapped while the run was under way; drops [debt] when nothing is. A newer debt that
     * replaced this one is left to its own look.
     */
    private suspend fun settle(index: String, debt: RewriteDebt, done: List<String>) {
        debt.settling = done
        val left = records.change(index, settled = done) { it.settled(done) }
        debt.settled()
        if (left == null) {
            owed.remove(index, debt)
        } else if (owed[index] === debt) {
            proceed(index, debt, left)
        }
    }

    /** No task is known to run: takes the next run, unless another node has, or claims, it. */
    private suspend fun proceed(index: String, debt: RewriteDebt, record: RewriteMeta) {
        if (record.task != null) return adopt(index, debt, record)
        val claim = record.claim
        // A claim of this node is one it could not act on: no node acts under it, so it is not waited for.
        if (claim != null && !debt.owns(claim)) {
            val unchanged = debt.observe(claim)
            if (unchanged < staleClaimTimeout) return
            log.warn {
                "Elasticsearch index [$index]: the node that claimed the rewrite of its earlier documents for " +
                    "${record.covers} has not renewed its claim for $unchanged, and is taken for stopped; this node " +
                    "takes the rewrite over."
            }
        }
        if (debt.refused) page(index, debt, record) else start(index, debt, record)
    }

    /**
     * Claims the run of every field [index] owes, where the run [judged] names still stands, and waits: answers the
     * record once the claim outlasted the wait. Null when another node has the run: then its move is awaited.
     */
    private suspend fun claim(index: String, debt: RewriteDebt, judged: RewriteMeta): RewriteMeta? {
        val token = debt.nextClaim()
        var standing = records.change(index) {
            // What was owed a moment ago still is: a field missing since was dropped by a write that read before it.
            if (it.task == judged.task && it.claim == judged.claim) it.owing(judged.fields).claimed(token) else it
        }
        if (standing?.claim == token) {
            pause(claimWait)
            standing = records.read(index)
            if (standing?.claim == token) return standing
        }
        val theirs = standing?.claim
        when {
            standing == null -> drop(index, debt)
            standing.task != null -> adopt(index, debt, standing)
            theirs != null -> debt.observe(theirs)
            else -> debt.standBy()
        }
        return null
    }

    /**
     * Claims the run, refreshes [index], so the rewrite sees every document written before its mapping, and starts its
     * task. One that does not start leaves its claim standing: this node starts it at a look after a back-off, or
     * another node takes it over.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever stops the rewrite's start leaves it owed.
    private suspend fun start(index: String, debt: RewriteDebt, judged: RewriteMeta) {
        val covers = (claim(index, debt, judged) ?: return).covers
        val task = try {
            val refresh = client.indices().refresh { it.index(index) }.awaitElasticsearch()
            val failed = refresh.shards()?.failed()?.toInt() ?: 0
            check(failed == 0) { "its refresh failed on $failed shard copies" }
            rewrite(index, covers)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val wait = debt.backOff()
            log.warn(failure) {
                "Elasticsearch index [$index] did not start the rewrite of its earlier documents for $covers " +
                    "($failure); it runs again in $wait, after a refresh, at a query of the index."
            }
            return
        }
        debt.start(task, covers)
        publish(index, debt, task, covers)
    }

    /**
     * Records [task], which runs for [covers], for every node to follow. It replaces a claim, this node's or one written
     * late: a task that runs stands before a node that is about to start one, which then follows it. A task another
     * node recorded meanwhile stands, and is followed.
     */
    private suspend fun publish(index: String, debt: RewriteDebt, task: String, covers: List<String>) {
        repeat(MAX_RECORD_ATTEMPTS) {
            val standing = records.change(index) { if (it.task == null) it.running(task, covers) else it }
                ?: return drop(index, debt)
            if (standing.task != null) return adopt(index, debt, standing)
        }
    }

    /** Follows the task [record] names, in place of any other; it is looked at again after the interval. */
    private suspend fun adopt(index: String, debt: RewriteDebt, record: RewriteMeta) {
        val task = checkNotNull(record.task) { "The rewrite record of [$index] names no task." }
        val before = debt.task
        if (before != task) {
            // Only warn of a duplicate when the task this node started is still running: if another node already
            // settled it and started the follow-up release's task, there is nothing to cancel.
            val duplicate = before != null && debt.started && isRunning(before)
            if (duplicate) {
                log.warn {
                    "Elasticsearch index [$index] records the rewrite task [$task], not [$before], which this node " +
                        "started: another node started one too. This node follows [$task]; both index the same " +
                        "documents again as they are, so [$before] may be cancelled if it still runs."
                }
            } else {
                log.info {
                    "Elasticsearch index [$index]: following the task [$task], which indexes its earlier documents " +
                        "again for ${record.covers}."
                }
            }
        }
        debt.follow(task, record.covers)
    }

    @Suppress("TooGenericExceptionCaught") // Cannot tell whether [task] still runs: err on advising to check it.
    private suspend fun isRunning(task: String): Boolean = try {
        outcomes.of(task) is RewriteOutcome.Running
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: Exception) {
        true
    }

    /**
     * Claims the run and rewrites [index] in pages, renewing the claim between them, so that no other node starts one
     * while this one lives (#8959). When any document was refused, logs the skipped documents and leaves the debt in
     * `_meta` (releasing our claim) while marking this node's debt held so queries report `behind` and this node does
     * not run it again (#10373). Otherwise settles the run. Stops where it is once its claim is gone.
     */
    private suspend fun page(index: String, debt: RewriteDebt, judged: RewriteMeta) {
        val covers = (claim(index, debt, judged) ?: return).covers
        val heartbeat = Heartbeat(index, debt)
        val result = rewritePaged(index) { heartbeat.beat() }
        if (!result.completed) return debt.standBy()
        if (result.refusedCount > 0) {
            log.error {
                "Elasticsearch index [$index]: the paged rewrite of its earlier documents for $covers indexed " +
                    "${result.updated} documents and skipped ${result.refusedCount} refused documents: " +
                    "${result.describeRefused()}. It is not run again on this node, and the rewrite stays owed " +
                    "(queries report behind): documents whose values do not fit the mapping of these fields fail " +
                    "every run. Those refused documents are not found by these fields until each is written again, " +
                    "or the index is rebuilt: a snapshot index by rebuilding its aggregate's snapshots, an events " +
                    "index by raising its store's sink generation (Operate, Elasticsearch, Rebuild)."
            }
            holdRefused(index, debt, covers)
            return
        }
        log.info {
            "Elasticsearch index [$index] indexed its earlier documents again for $covers in pages " +
                "(${result.updated} updated)."
        }
        settle(index, debt, covers)
    }

    /** Keeps refused rewrite debt in `_meta` (without a stale claim) and holds this node at `behind` (#10373). */
    private suspend fun holdRefused(index: String, debt: RewriteDebt, covers: List<String>) {
        debt.markHeld()
        owed[index]?.takeIf { it !== debt && covers.containsAll(it.fields) }?.markHeld()
        records.change(index) { if (debt.owns(it.claim)) it.stopped() else it }
    }

    /** The index records nothing owed: another node finished the rewrite, or the mapping never reached the index. */
    private fun drop(index: String, debt: RewriteDebt) {
        if (!owed.remove(index, debt)) return
        log.info {
            "Elasticsearch index [$index] records no rewrite of its earlier documents for ${debt.fields} as owed: " +
                "another node finished it, or their mapping is not on the index."
        }
    }

    /** The claim of a rewrite in pages, renewed as it goes. */
    private inner class Heartbeat(private val index: String, private val debt: RewriteDebt) {
        private var lastAttemptAt = timeSource.markNow()
        private var lastSucceededAt = lastAttemptAt

        /**
         * Whether the run is still this node's: asked of the index, the claim renewed, once each interval. A transient
         * write failure is tolerated while within [staleClaimTimeout] (so a multi-hour paged rewrite does not restart
         * from document 1 on one glitch), and a concurrent `_meta` write that temporarily restores an earlier token of
         * this same node still counts as owned.
         */
        @Suppress("TooGenericExceptionCaught") // A single renewal glitch is tolerated while the claim is still fresh.
        suspend fun beat(): Boolean {
            if (lastAttemptAt.elapsedNow() < pagedHeartbeatInterval) return true
            val token = debt.nextClaim()
            lastAttemptAt = timeSource.markNow()
            val standing = try {
                records.change(index) { if (debt.owns(it.claim)) it.renewed(token) else it }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (lastSucceededAt.elapsedNow() >= staleClaimTimeout) throw failure
                log.warn {
                    "Elasticsearch index [$index]: renewing the claim of the paged rewrite failed " +
                        "(${failure.javaClass.simpleName}); continuing while the previous renewal is still within " +
                        "$staleClaimTimeout."
                }
                return true
            }
            if (debt.owns(standing?.claim)) {
                lastSucceededAt = timeSource.markNow()
                return true
            }
            return false
        }
    }

    /** Signals a 403 specifically from reading a task via `tasks.get` (missing cluster privilege `monitor`). */
    private class TaskReadForbiddenException(cause: Exception) : RuntimeException(cause)

    internal companion object {
        val DEFAULT_CLAIM_WAIT: Duration = 2.seconds
        val DEFAULT_STALE_CLAIM_TIMEOUT: Duration = 3.minutes
        val DEFAULT_PAGED_HEARTBEAT: Duration = 1.minutes

        private val CLIENT_ERROR_STATUS = 400..499

        /** How often a task is recorded over claims other nodes wrote late, before the next look does it. */
        private const val MAX_RECORD_ATTEMPTS = 3

        private val log = KotlinLogging.logger {}
    }
}
