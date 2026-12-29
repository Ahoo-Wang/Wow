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
import me.ahoo.wow.runtime.snapshot.LeftOutFieldCollector
import me.ahoo.wow.runtime.snapshot.RebuildWaits
import me.ahoo.wow.spi.access.AccessWalk
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

/**
 * This node's way over the pages from the stored cursor of a walk on, once a page held [first], an aggregate whose
 * state it computes only a part of: it stamps the rest, one run after another, and records nothing, so a node that
 * computes the whole state still walks from the stored cursor. It is of one claim epoch and one stored cursor
 * ([isOf]), and void once either moved.
 */
internal class PartialScan(walk: AccessWalk, val first: AggregateRef) {
    val epoch: Int = walk.epoch
    private val cursor = walk.cursor
    private val leftOut = LeftOutFieldCollector()

    /** The cursor of the page this node reads next: past every page it stamped. */
    var after: String? = walk.cursor

    /** Whether the walk was left to a node that computes whole states once, before this node stamps the rest. */
    var offered: Boolean = false

    /** Whether every page was read: nothing is left for this node to stamp. */
    var done: Boolean = false

    /** Notes [fields], which an aggregate's state is computed without here. */
    fun addFields(fields: Set<String>) = leftOut.add(fields)

    /** The event fields the partial aggregates met so far lack. */
    fun fields(): Set<String> = leftOut.snapshot()

    fun isOf(walk: AccessWalk): Boolean = walk.epoch == epoch && walk.cursor == cursor
}

/**
 * The [PartialScan] of each type's walk on this node, and how long the node leaves the walk alone ([RebuildWaits]):
 *
 * 1. **Offered**: at the first page that holds a partial aggregate the walk is left to a node that computes whole states
 *    for the first wait, its lease free.
 * 2. **Scanning**: once that wait is over, runs read on from [PartialScan.after], as many as it takes; one whose time is
 *    up, whose lease is lost or whose store fails goes on where it was.
 * 3. **Done**: past the last page the walk is another node's alone. This node takes its lease no more and only says so
 *    again, ever less often.
 *
 * A walk whose stored cursor or claim epoch moved is walked as any other ([leaves]).
 */
internal class PartialScans(time: TimeSource) {
    private val scans = ConcurrentHashMap<AggregateType, PartialScan>()

    /** The walks, by type and claim epoch, this node leaves alone for now. */
    private val waits = RebuildWaits<Pair<AggregateType, Int>>(time)

    /** The scan of [walk], [type]'s; null when this node started none, or [walk] moved on since. */
    fun of(type: AggregateType, walk: AccessWalk): PartialScan? = scans[type]?.takeIf { it.isOf(walk) }

    /** Whether this node has nothing left to stamp in [walk], [type]'s, though it is not completed. */
    fun done(type: AggregateType, walk: AccessWalk): Boolean = of(type, walk)?.done == true

    /** The scan of [walk], [type]'s, started at [first] unless one is under way; [first] lacks the fields [leftOut]. */
    fun start(
        type: AggregateType,
        walk: AccessWalk,
        first: AggregateRef,
        leftOut: Set<String> = emptySet(),
    ): PartialScan {
        val scan = of(type, walk) ?: PartialScan(walk, first).also { scans[type] = it }
        scan.addFields(leftOut)
        return scan
    }

    /** Whether this run leaves [walk], [type]'s, alone; forgets the scan of a walk that moved on. */
    fun leaves(type: AggregateType, walk: AccessWalk): Boolean {
        val scan = scans[type] ?: return false
        val key = type to scan.epoch
        if (!scan.isOf(walk)) {
            scans -= type
            waits.end(key)
            return false
        }
        if (waits.waiting(key)) return true
        if (scan.done) leave(type, scan, progressed = false)
        return scan.done
    }

    /** Leaves the walk [scan] is of alone for a while: for the first wait again when the run [progressed]. */
    fun leave(type: AggregateType, scan: PartialScan, progressed: Boolean) {
        val wait = waits.wait(type to scan.epoch, progressed)
        val told = {
            val next = if (scan.done) {
                "The rest is stamped, and this node looks again in $wait."
            } else {
                "This node stamps the rest in $wait."
            }
            "The access walk of $type leaves ${scan.first} (whose events hold fields this node's classes do not " +
                "know: ${LeftOutFieldCollector.formatForLog(scan.fields())}) to a node of a newer release, and stays " +
                "open for it. $next Finish the upgrade; or, when no release is to read a field, name it in " +
                "@JsonIgnoreProperties."
        }
        if (wait == RebuildWaits.LONGEST) logger.warn(message = told) else logger.info(message = told)
    }

    /** Forgets every scan and every wait. */
    fun clear() {
        scans.clear()
        waits.clear()
    }

    private companion object {
        /** The walks' own: an operator's filter names it. */
        val logger = KotlinLogging.logger(AccessWalking::class.java.name)
    }
}
