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
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The rewrites of earlier documents the indices owe once a payload field was mapped on them
 * ([ElasticsearchStateMappings.manage]), until one run of each has ended clean (#8953). Every node that loads the
 * schema follows the same run, which the index itself records ([RewriteMeta], #10755): however many nodes start, one
 * of them rewrites the index, in pages ([ElasticsearchPagedRewrite]), at the rate one rewrite is given.
 *
 * What a node does at a look depends on what the index records then:
 * - **nothing**: the rewrite is done, by whichever node, or the index is gone; the debt is dropped.
 * - **the run of another node**: a claim, which that node renews as it goes, or the task a 10.0 release candidate
 *   started. One that stays the same for `staleClaimTimeout`, on the clock of the node that looks, is taken over: its
 *   node stopped, and the run starts again from the first page.
 * - **no run, where the last look saw another node's claim on the same fields**: that node finished and skipped
 *   documents that do not fit the mapping (#8959). No run changes that, so this node reports `behind` and runs none.
 * - **no run**: the node claims it, waits `claimWait`, and rewrites the index only when its claim still stands. It
 *   settles the fields the run covered; a field mapped meanwhile gets a run of its own.
 *
 * Elasticsearch replaces a mapping's `_meta` whole and compares nothing, so the claim narrows the race between nodes
 * and does not close it: a write held up for longer than the wait can still let a second node start, until the renewal
 * of one of them finds the other's claim. That costs time, never a document: each run indexes the documents again as
 * they are.
 *
 * A look runs apart from the schema load or the query that asks for it, and holds up neither. [follow], which each
 * query of the index calls, looks at most once each [RewriteDebt.FOLLOW_INTERVAL]; nothing looks while no query comes:
 * the queries are what need the rewrite.
 */
internal class ElasticsearchRewrites(
    /**
     * Rewrites the earlier documents of the index in pages, skipping documents refused with HTTP 400 so every other
     * document is indexed (#8959), and stops before a page or a retry once `onPage` answers that it is no longer this
     * node's to run ([ElasticsearchPagedRewrite.rewrite]).
     */
    private val rewrite: suspend (index: String, onPage: suspend () -> Boolean) -> PagedRewriteResult,
    /** What the indices record of the rewrites they owe, which the nodes share. */
    private val records: RewriteRecords,
    /** Where the looks run. Each launch is one look, which ends with the rewrite it runs, if any; none is a loop. */
    private val scope: CoroutineScope,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /** Waits out a claim; a test passes one that does not wait. */
    private val pause: suspend (Duration) -> Unit = { delay(it) },
    /** How long a claim must stand before its node acts on it: longer than a write of another node is under way. */
    private val claimWait: Duration = DEFAULT_CLAIM_WAIT,
    /** How long the run of another node may stay unchanged before that node is taken for stopped. */
    private val staleClaimTimeout: Duration = DEFAULT_STALE_CLAIM_TIMEOUT,
    /** How often a rewrite renews its claim: several times within [staleClaimTimeout]. */
    private val heartbeatInterval: Duration = DEFAULT_HEARTBEAT,
) {
    private val owed = ConcurrentHashMap<String, RewriteDebt>()
    private val observed = ObservedRewrites(records, scope, timeSource)

    /** Whether this node follows a rewrite [index] owes. */
    fun owes(index: String): Boolean = owed.containsKey(index)

    /**
     * Current freshness signal for [index], read from in-memory state only (#10373):
     * - [FreshnessSignal.HELD] (`behind`) after a rewrite skipped refused documents;
     * - [FreshnessSignal.REBUILDING] while this node follows or observes an unfinished rewrite;
     * - `null` when no rewrite is owed or observed.
     */
    fun freshness(index: String): FreshnessSignal? {
        val debt = owed[index]
        if (debt != null) return if (debt.held) FreshnessSignal.HELD else FreshnessSignal.REBUILDING
        return if (observed.contains(index)) FreshnessSignal.REBUILDING else null
    }

    /**
     * Records what a read-only node (`ddl: validate` or `ddl: none`) saw in [index]'s `_meta.wow_rewrite` without
     * taking the rewrite over (#10373): queries report `rebuilding` while [fields] is non-empty, and [follow]
     * re-reads the mapping apart from queries at most once each [RewriteDebt.FOLLOW_INTERVAL].
     */
    fun observe(index: String, fields: List<String>) {
        if (fields.isEmpty() || !owed.containsKey(index)) observed.observe(index, fields)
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
        return observed.follow(index)
    }

    /** Launches a look at [debt], which the caller holds, and releases it once the look ends. */
    private fun launchLook(index: String, debt: RewriteDebt): Job =
        launchHeld(scope, debt::release) { look(index, debt) }

    @Suppress("TooGenericExceptionCaught") // Whatever fails a look leaves the rewrite owed, for a later look.
    private suspend fun look(index: String, debt: RewriteDebt) {
        try {
            advance(index, debt)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val wait = debt.backOff()
            log.warn(failure) {
                "Elasticsearch index [$index]: the rewrite of its earlier documents for ${debt.fields} failed " +
                    "($failure); it stays owed, and is looked at again in $wait, at a query of the index."
            }
        }
    }

    /** Takes the rewrite [index] owes as far as it goes now; an index deleted under it owes nothing any more. */
    private suspend fun advance(index: String, debt: RewriteDebt) {
        try {
            if (debt.held) return standHeld(index, debt)
            // Only the record is left to change of a run that ended: it is not run again.
            debt.settling?.let { return settle(index, debt, it) }
            val record = recorded(index, debt) ?: return drop(index, debt)
            proceed(index, debt, record)
        } catch (failure: ElasticsearchException) {
            // Deleted, or its alias removed, while a run was under way (#11672): nothing is left to index again. A page
            // read then fails with a type of its own, its point in time gone with the index, so the index is asked.
            val missing = ElasticsearchFailures.hasStatus(failure, ElasticsearchFailures.NOT_FOUND)
            if (!missing || records.read(index) != null) throw failure
            drop(index, debt)
        }
    }

    /** A rewrite held behind refused documents runs no more here: only whether [index] still owes it is read. */
    private suspend fun standHeld(index: String, debt: RewriteDebt) {
        val record = records.read(index) ?: return drop(index, debt)
        if (debt.owns(record.claim)) records.change(index) { if (debt.owns(it.claim)) it.stopped() else it }
        debt.standBy()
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

    /** Takes the next run of what [record] owes, unless another node has it, or held it behind refusals. */
    private suspend fun proceed(index: String, debt: RewriteDebt, record: RewriteMeta) {
        val run = record.run
        if (run == null && debt.peerRefusedCovers.containsAll(record.fields)) return debt.markHeld()
        // A claim of this node is one it could not act on: no node acts under it, so it is not waited for.
        if (run != null && !debt.owns(run)) {
            val unchanged = debt.observe(record)
            if (unchanged < staleClaimTimeout) return
            log.warn {
                "Elasticsearch index [$index]: the run [$run] of the rewrite of its earlier documents for " +
                    "${record.covers} has not renewed its claim for $unchanged, and is taken for stopped; this node " +
                    "takes the rewrite over."
            }
            debt.takeOver()
        }
        page(index, debt, record)
    }

    /**
     * Claims the run of every field [index] owes, where the run [judged] names still stands, and waits: answers the
     * record once the claim outlasted the wait. Null when another node has the run: then its move is awaited. A claim
     * that went and left no other says nothing of why, so this node claims again at a later look: a second pass costs
     * time, where holding would leave the index behind.
     */
    private suspend fun claim(index: String, debt: RewriteDebt, judged: RewriteMeta): RewriteMeta? {
        val token = debt.nextClaim()
        var standing = records.change(index) {
            // What was owed a moment ago still is: a field missing since was dropped by a write that read before it.
            if (it.run == judged.run) it.owing(judged.fields).claimed(token) else it
        }
        if (standing?.claim == token) {
            pause(claimWait)
            standing = records.read(index)
            if (standing?.claim == token) return standing
        }
        when {
            standing == null -> drop(index, debt)
            standing.run == null || debt.owns(standing.claim) -> debt.standBy()
            else -> debt.observe(standing)
        }
        return null
    }

    /**
     * Claims the run and rewrites [index] in pages, renewing the claim between them, so that no other node starts one
     * while this one lives (#8959). When any document was refused, logs the skipped documents and leaves the debt in
     * `_meta` (releasing our claim) while marking this node's debt held so queries report `behind` and this node does
     * not run it again (#10373). Otherwise settles the run. Stops where it is once its claim is gone. A run that fails
     * leaves its claim standing: this node runs it again at a look after a back-off, or another node takes it over.
     */
    private suspend fun page(index: String, debt: RewriteDebt, judged: RewriteMeta) {
        val covers = (claim(index, debt, judged) ?: return).covers
        log.info {
            "Elasticsearch index [$index] indexes its earlier documents again for $covers, in pages; a search of " +
                "these fields misses them until that ends."
        }
        val heartbeat = Heartbeat(index, debt)
        val result = rewrite(index) { heartbeat.beat() }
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

    /** The index records nothing owed: another node finished the rewrite, or the mapping or the index is not there. */
    private fun drop(index: String, debt: RewriteDebt) {
        if (!owed.remove(index, debt)) return
        log.info {
            "Elasticsearch index [$index] records no rewrite of its earlier documents for ${debt.fields} as owed: " +
                "another node finished it, or their mapping is not on the index, or the index was deleted."
        }
    }

    /** The claim of a rewrite, renewed as it goes. */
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
            if (lastAttemptAt.elapsedNow() < heartbeatInterval) return true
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

    internal companion object {
        val DEFAULT_CLAIM_WAIT: Duration = 2.seconds
        val DEFAULT_STALE_CLAIM_TIMEOUT: Duration = 3.minutes
        private val DEFAULT_HEARTBEAT: Duration = 1.minutes

        private val CLIENT_ERROR_STATUS = 400..499

        private val log = KotlinLogging.logger {}
    }
}
