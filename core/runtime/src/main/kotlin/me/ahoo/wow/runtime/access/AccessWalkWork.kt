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

package me.ahoo.wow.runtime.access

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer

/** Outcome of pacing and stamping one aggregate during an access walk page. */
internal sealed interface WalkStampOutcome {
    data object STAMPED : WalkStampOutcome

    /** Parked for an operator, or the lease was lost meanwhile: the walk goes past it. */
    data object SKIPPED : WalkStampOutcome

    /**
     * Not stamped, this node computing its state without the fields [leftOut] of its events: the walk goes on over the
     * rest, without completing.
     */
    class Partial(val leftOut: Set<String>) : WalkStampOutcome
    data object ABORTED : WalkStampOutcome
}

/**
 * Page-by-page [ClaimedRun.Work] for one [AccessWalking] run of [type]: reads each page under [AccessWalks.afterClaim],
 * stamps each aggregate and flushes target stores, re-stamps any aggregate that committed while its page was in flight,
 * and advances or completes the walk record via CAS.
 *
 * When this node computes only a part of an aggregate's state, the page that holds it is the last one the walk's record
 * could go past: this node starts a [PartialScan] there ([partials]), stamps the other aggregates of the page and
 * records nothing more. The run ends with that page, the walk [left] to a node that computes whole states; later runs
 * read on from [PartialScan.after], until no page is left.
 */
@Suppress("LongParameterList")
internal class AccessWalkWork(
    private val type: AggregateType,
    private val walks: AccessWalks,
    private val options: AccessStampOptions,
    private val claims: AccessWalkClaims,
    private val targets: AccessWalkTargets,
    private val membership: ModelMembership,
    private val observer: Observer,
    private val pace: WalkPace,
    private val held: WalkLease,
    private val paced: PacedWalk,
    private val partials: PartialScans,
    private val currentWalk: suspend () -> AccessWalk?,
    /** Stamps an aggregate at a claim epoch, adding what the targets are to be stamped with to the list. */
    private val stampOne: suspend (ClaimedLog, AggregateRef, Int, MutableList<AccessStamp>) -> WalkStampOutcome,
) : ClaimedRun.Work<AccessWalk, AggregateRef> {
    private var pageNext: String? = null
    private var claimMoved = false
    private var claimed: ClaimedLog? = null
    private val pageStamps = ArrayList<AccessStamp>()
    private var pageStamped = 0

    /**
     * The scan this run ended with, the walk left to a node that computes whole states: offered to one now, or done.
     * Null when the run ended otherwise.
     */
    var left: PartialScan? = null
        private set

    /** Whether this run recorded a page, so the walk got further than before it. */
    var advanced: Boolean = false
        private set

    override suspend fun claim(): AccessWalk? = currentWalk()

    override suspend fun <T> reading(claim: AccessWalk, block: suspend () -> T): T =
        walks.afterClaim(type) { current ->
            current.walk?.let { claims.recorded(type, it) }
            claimMoved = current.walk == null || current.walk?.epoch != claim.epoch
            claimed = current
            try {
                block()
            } finally {
                claimed = null
            }
        }

    override suspend fun page(claim: AccessWalk): List<AggregateRef> {
        if (claimMoved) return emptyList()
        pageStamps.clear()
        pageStamped = 0
        val cursor = partials.of(type, claim)?.after ?: claim.cursor
        val page = checkNotNull(claimed).aggregates(cursor, pace.pageOf(options.walkBatch, options.interval))
        pageNext = page.next
        return page.refs
    }

    override suspend fun visit(claim: AccessWalk, row: AggregateRef): Boolean {
        when (val outcome = stampOne(checkNotNull(claimed), row, claim.epoch, pageStamps)) {
            WalkStampOutcome.STAMPED -> pageStamped++
            WalkStampOutcome.SKIPPED -> Unit
            is WalkStampOutcome.Partial -> partials.start(type, claim, row, outcome.leftOut)
            WalkStampOutcome.ABORTED -> {
                claimMoved = true
                return false
            }
        }
        return true
    }

    override suspend fun turned(claim: AccessWalk, page: List<AggregateRef>): AccessWalk? {
        if (targets.flush(type, pageStamps) && !held.keep()) return null
        if (!restampMoved(claim)) return null
        val scan = partials.of(type, claim)
            ?: return advance(claim, pageNext, pageStamped, completed = pageNext == null)
        return scanned(claim, scan)
    }

    /** Moves [scan] past the page, stamped whole but for its partial aggregates; the claim to read the next one under. */
    private suspend fun scanned(claim: AccessWalk, scan: PartialScan): AccessWalk? {
        val next = pageNext
        if (next == null) {
            scan.done = true
            left = scan
            return null
        }
        scan.after = next
        if (!scan.offered) {
            scan.offered = true
            left = scan
            return null
        }
        return if (held.renew()) claim else null
    }

    override suspend fun ended(claim: AccessWalk): AccessWalk? {
        if (claimMoved) return null
        val scan = partials.of(type, claim)
        if (scan == null) {
            advance(claim, cursor = null, stamped = 0, completed = true)
        } else {
            scan.done = true
            left = scan
        }
        return null
    }

    private suspend fun restampMoved(claim: AccessWalk): Boolean {
        val current = checkNotNull(claimed)
        val moved = ArrayList<AggregateRef>()
        for (stamp in pageStamps) {
            if (paced.other { current.positionOf(stamp.ref, stamp.asOf + 1) != null }) {
                moved += stamp.ref
            }
            if (!held.keep()) return false
        }
        if (moved.isEmpty()) return true
        val restamps = ArrayList<AccessStamp>(moved.size)
        for (ref in moved) {
            when (val outcome = stampOne(current, ref, claim.epoch, restamps)) {
                WalkStampOutcome.STAMPED, WalkStampOutcome.SKIPPED -> Unit
                // What it committed meanwhile holds a field of a later release.
                is WalkStampOutcome.Partial -> partials.start(type, claim, ref, outcome.leftOut)
                WalkStampOutcome.ABORTED -> {
                    claimMoved = true
                    return false
                }
            }
            if (!held.keep()) return false
        }
        if (targets.flush(type, restamps) && !held.keep()) return false
        return true
    }

    private suspend fun advance(
        claim: AccessWalk,
        cursor: String?,
        stamped: Int,
        completed: Boolean,
    ): AccessWalk? {
        if (completed && claim.crossings == 0 && membership.foreignAccess(type)) {
            val crossed = claim.joined()
            if (walks.replace(type, claim, crossed)) {
                claims.recorded(type, crossed)
            } else {
                walks.walk(type)?.let { claims.recorded(type, it) }
            }
            return null
        }
        val next = claim.copy(
            cursor = cursor ?: claim.cursor,
            walked = claim.walked + stamped,
            completed = completed,
        )
        if (!walks.replace(type, claim, next)) {
            walks.walk(type)?.let { claims.recorded(type, it) }
            return null
        }
        claims.recorded(type, next)
        advanced = true
        observer.observed(ObservedEvent.AccessWalked(type, stamped, next.completed))
        if (next.completed) {
            logger.info { "The access walk of $type is completed: ${next.walked} aggregates stamped." }
            return null
        }
        if (!held.renew()) {
            return null
        }
        return next
    }

    private companion object {
        val logger = KotlinLogging.logger(AccessWalking::class.java.name)
    }
}
