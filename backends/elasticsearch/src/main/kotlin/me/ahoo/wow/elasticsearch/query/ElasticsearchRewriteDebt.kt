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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.ahoo.wow.spi.redacted
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * What one node remembers of a rewrite an index owes ([ElasticsearchRewrites]); what the nodes share is the index's
 * [RewriteMeta]. It is looked at by one caller at a time, which holds it ([hold]) with a compare-and-set, and is due
 * [FOLLOW_INTERVAL] after the last look, and a back-off after a failed attempt, doubling up to [MAX_RETRY_WAIT]. It is
 * made held, by the schema load that makes it. Only its holder changes it.
 */
internal class RewriteDebt(
    /** The fields that owed a rewrite when this node learned of it. */
    val fields: List<String>,
    private val time: TimeSource,
    /** The fields this node mapped and recorded as owed, until its first look finds them on the record (#9416). */
    @Volatile
    var expected: List<String> = emptyList(),
) {
    private val looking = AtomicBoolean(true)

    @Volatile
    private var lookedAt: TimeMark = time.markNow()

    /** How long after the last look the next one is due. */
    @Volatile
    var wait: Duration = FOLLOW_INTERVAL
        private set

    /** The attempts that failed; the hold orders its holders. */
    private var failures = 0

    /**
     * The fields another node's claim, the last this node [observe]d, covers (#10373): a claim that clears and leaves
     * the same fields owed, with no run, is of a node that finished with refused documents, so this node holds at
     * `behind` instead of running another pass.
     */
    var peerRefusedCovers: List<String> = emptyList()
        private set

    /**
     * Whether a rewrite, this node's or a peer's, ended while skipping refused documents (#10373): the debt stays in
     * `_meta` and queries report `behind` ([me.ahoo.wow.api.read.FreshnessSignal.HELD]), while this node runs no
     * further rewrite and only re-reads `_meta` at most once each [FOLLOW_INTERVAL] to clear if another node did.
     */
    @Volatile
    var held: Boolean = false
        private set

    /** The fields whose rewrite ended and that the index still records as owed: only the record is left to change. */
    var settling: List<String>? = null

    private val owner = UUID.randomUUID().toString()
    private var claims = 0

    private var observed: String? = null
    private var observedAt: TimeMark = lookedAt

    /**
     * Whether this caller looks now: the last look is [wait] old and no other caller holds the debt. It never waits: a
     * caller that finds it held goes on.
     */
    fun hold(): Boolean {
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

    /** Another node has the next move: looked at again [FOLLOW_INTERVAL] from now. */
    fun standBy() {
        lookedAt = time.markNow()
        wait = FOLLOW_INTERVAL
    }

    /** The node whose run this one observed stopped, and this one takes it over: that run ended on no refusal. */
    fun takeOver() {
        peerRefusedCovers = emptyList()
    }

    /** A rewrite skipped refused documents: keep the debt owed and report `behind` (#10373). */
    fun markHeld() {
        peerRefusedCovers = emptyList()
        settling = null
        held = true
        standBy()
    }

    /** The index records what it still owes without the fields whose rewrite ended: a new rewrite, not failed yet. */
    fun settled() {
        settling = null
        peerRefusedCovers = emptyList()
        failures = 0
    }

    /** An attempt failed: the next look is due after the back-off it answers. */
    fun backOff(): Duration {
        failures++
        lookedAt = time.markNow()
        wait = (FOLLOW_INTERVAL * (1 shl (failures - 1).coerceAtMost(MAX_DOUBLINGS))).coerceAtMost(MAX_RETRY_WAIT)
        return wait
    }

    /** A token for a claim of this node that no claim carried before: opaque to every other node. */
    fun nextClaim(): String = "$owner:${++claims}"

    /** Whether this node wrote [claim], for this debt: no other node acts under it. */
    fun owns(claim: String?): Boolean = claim != null && claim.startsWith(owner)

    /**
     * How long, on this node's own clock, the index has recorded the run [record] names, another node's, unchanged.
     * Only a claim is remembered in [peerRefusedCovers]: a task an earlier version recorded is taken off the record
     * however it ended, so that its going says nothing of refused documents.
     */
    fun observe(record: RewriteMeta): Duration {
        standBy()
        peerRefusedCovers = if (record.claim == null) emptyList() else record.covers
        if (observed != record.run) {
            observed = record.run
            observedAt = time.markNow()
        }
        return observedAt.elapsedNow()
    }

    companion object {
        /** At most one look at a rewrite in this long, per index and node ([ElasticsearchRewrites.follow]). */
        val FOLLOW_INTERVAL: Duration = 10.seconds

        /** The longest back-off before a failed rewrite runs again. */
        val MAX_RETRY_WAIT: Duration = 10.minutes

        private const val MAX_DOUBLINGS = 6
    }
}

/**
 * What a read-only node (`ddl: validate` or `ddl: none`) remembers of an owed rewrite named in an index mapping's
 * `_meta.wow_rewrite` (#10373): it never takes the rewrite over, reports `rebuilding`, and re-reads the mapping apart
 * from queries at most once each [RewriteDebt.FOLLOW_INTERVAL].
 */
internal class ObservedRewrite(private val time: TimeSource) {
    private val looking = AtomicBoolean(false)

    @Volatile
    private var lookedAt: TimeMark = time.markNow()

    @Volatile
    private var wait: Duration = RewriteDebt.FOLLOW_INTERVAL

    private var failures = 0

    fun hold(): Boolean {
        if (lookedAt.elapsedNow() < wait || !looking.compareAndSet(false, true)) return false
        if (lookedAt.elapsedNow() < wait) {
            looking.set(false)
            return false
        }
        lookedAt = time.markNow()
        return true
    }

    fun release() = looking.set(false)

    fun standBy() {
        failures = 0
        lookedAt = time.markNow()
        wait = RewriteDebt.FOLLOW_INTERVAL
    }

    fun backOff(): Duration {
        failures++
        lookedAt = time.markNow()
        wait = (RewriteDebt.FOLLOW_INTERVAL * (1 shl (failures - 1).coerceAtMost(MAX_DOUBLINGS)))
            .coerceAtMost(RewriteDebt.MAX_RETRY_WAIT)
        return wait
    }

    private companion object {
        const val MAX_DOUBLINGS = 6
    }
}

/**
 * Tracks indices whose `_meta.wow_rewrite` a read-only node (`ddl: validate` or `ddl: none`) observed (#10373):
 * reports `rebuilding` without taking the rewrite over, and re-reads `_meta` off the query path at most once each
 * [RewriteDebt.FOLLOW_INTERVAL] until cleared.
 */
internal class ObservedRewrites(
    private val records: RewriteRecords,
    private val scope: CoroutineScope,
    private val timeSource: TimeSource,
) {
    private val observed = ConcurrentHashMap<String, ObservedRewrite>()

    fun contains(index: String): Boolean = observed.containsKey(index)

    fun remove(index: String) {
        observed.remove(index)
    }

    fun observe(index: String, fields: List<String>) {
        if (fields.isEmpty()) {
            observed.remove(index)
            return
        }
        observed.putIfAbsent(index, ObservedRewrite(timeSource))
    }

    fun follow(index: String): Job? {
        val observer = observed[index] ?: return null
        return if (observer.hold()) launchHeld(scope, observer::release) { check(index, observer) } else null
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun check(index: String, observer: ObservedRewrite) {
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

    private companion object {
        val log = KotlinLogging.logger {}
    }
}

/** Launches [block] on [scope] while releasing the caller's hold exactly once on completion or cancellation. */
internal fun launchHeld(scope: CoroutineScope, release: () -> Unit, block: suspend () -> Unit): Job {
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
