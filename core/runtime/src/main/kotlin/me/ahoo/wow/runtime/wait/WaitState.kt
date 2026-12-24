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

package me.ahoo.wow.runtime.wait

import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage

/**
 * How long a later hop is held for its command's commit, at most ([WaitState.holders]), unless the wait's deadline
 * comes first: from the moment that command's hop began to be held. A commit that follows its hop arrives within
 * milliseconds: on the node that ran the command, at once, or in its owner's forward reply; from another node, in the
 * [SignalSender] request sent right after the hop's. It covers the HTTP sender's retries of a request that failed
 * fast or was answered busy: the first 50 ms after the failure, the fifth and last after 750 ms of backoff in all. A
 * commit not there by then is late (a connect timeout of 1 s before a retry, a slow origin, a backlog in the sender's
 * queue, a slow forward reply) or lost: the held hop is answered as reached, without the commit's results, as it was
 * before the hold, and a commit that comes later changes nothing the release applied.
 */
internal const val HOLD_GRACE_MILLIS: Long = 1_000

/**
 * Where one wait's chain stands: which hop it waits for, for which commands, and what
 * arrived early. Not thread-safe: [Waiting] guards it.
 *
 * The [hops] are split into generations: the root command's, then, after each saga hop, the commands that saga
 * derived. A hop completes when every command of its generation has reached it; a saga hop's results name the next
 * generation (`derived`), and an empty one ends the chain at once, short of its plan when hops remain:
 * the final result is the saga hop's, marked [CommandResult.chainEnded], with the hops not reached as
 * [CommandResult.pending]. A failure of any command of the current generation fails the wait at once.
 *
 * A rejection with events ends the wait at once too, by whichever of two results arrives first, which are the same
 * result ([rejectedResult]): the command's own at COMMITTED, from the node that ran it, and the signal of the
 * subscription the wait waits for, which handled the rejection's stream. So no buffering waits for the commit: the
 * answer depends neither on their order nor on the second arriving at all (#7288).
 *
 * Each command's result at the hop its generation waits for is emitted as it applies, so a hop of N commands emits N
 * results, the last of them completing it; the stream of a chain shows each derived command as it settles.
 *
 * A result that cannot be applied yet, because its command belongs to a generation not known yet or its hop comes
 * later in the current generation, is buffered and applied again, in arrival order, whenever the chain moves. Results
 * are deduplicated by their [SignalKey]: the hop, the command, and the source, the context and function
 * that produced the result. A copy from the same source is dropped, whichever node or delivery sent it, while the same
 * hop reported by another context's function is not taken for it. A refusal at ACCEPTED, of a command topic's intake or
 * an owner that cannot read the body, is no copy of the ACCEPTED its command reached: it ends the wait, unless the
 * command is known to have committed, when a copy of its record is what was refused (#10749).
 *
 * The results a command's decide function put ([me.ahoo.wow.api.decide.DecideScope.putResult]) are
 * answered with its commit only, at COMMITTED, and are not persisted, so a subscription that handles the commit
 * cannot know them. The state keeps each command's from its result at COMMITTED, whenever that arrives, even after
 * the wait ended, and [carry] puts them on its results at the later hops: the default wait, which ends at the
 * snapshot, answers them too. A duplicate request was not decided again, so it has none to carry. So that every later
 * hop has them to carry, a command's SUCCEEDED result at a HANDLED hop of the plan applies only once its result at
 * COMMITTED reached the wait: one that comes first, as a subscription that handles the commit before the append
 * returns signals it, is held until then, whichever path brings either (#7896). A failed or rejected later hop is never
 * held — it ends the wait at once — so it carries commit `results` only when the commit arrived before settlement
 * (#7996). A held SUCCEEDED HANDLED hop proves its command committed: a non-SUCCEEDED pre-HANDLED result (such as a
 * FAILED UNKNOWN commit) that arrives after it completes COMMITTED instead of failing the wait, and [release] also
 * treats COMMITTED as reached so a timeout stage is never earlier than COMMITTED (#7996). A hold is short ([holders]):
 * a commit that does not come within [HOLD_GRACE_MILLIS] (its signal lost or late, or not sent after a technical
 * failure) does not hold the wait longer, and [release] applies what was held, as reached, as it would have applied at
 * once without the hold. A hop of several commands completes with the last to apply, so when one of them was held, its
 * final result may be another command's than the arrival order alone gives.
 *
 * A duplicate of the root command is not signalled again: once its result at COMMITTED applied, with the later hop it
 * reached at once (handed over before it, and buffered until then), the wait ends there unless that hop ended it
 * already: the duplicate stops at its last known hop, whichever path brought it (the node's own settlement, or a
 * signal of the owner that ran a command sent through a command topic).
 */
internal class WaitState(private val hops: List<Hop>, private val rootCommandId: String) {
    private var index = 0

    // Null while the current generation is the root command alone: avoids allocating a singleton Set and LinkedHashMap
    // for every non-saga command.
    private var derivedGeneration: Set<String>? = null
    private var reached: LinkedHashMap<String, CommandResult>? = null

    // The first signal is tracked inline so single-hop waits allocate neither a SignalKey nor a HashSet.
    private var firstSeenHop: Hop? = null
    private var firstSeenCommandId: String? = null
    private var firstSeenSource: FunctionInfo? = null
    private var moreSeen: HashSet<SignalKey>? = null

    // Made on first use, as most waits never use them: the generations a saga left behind (a chain's alone), the
    // results that arrived early (out of order alone), and the results decide functions put (a few commands').
    private var past: MutableSet<String>? = null
    private var buffered: MutableList<CommandResult>? = null
    private var committedResults: MutableMap<String, Map<String, Any>>? = null

    /**
     * The commands whose later hops apply ([held]): their result at COMMITTED reached the wait, or a failure of theirs
     * came after a later hop that proves they committed. The root command is tracked as a boolean to avoid allocating a
     * HashSet on every non-saga command.
     */
    private var rootCommitted = false
    private var otherCommitted: HashSet<String>? = null

    /** The commands whose held later hops were [release]d: their later hops no longer wait for their commit. */
    private var released: MutableSet<String>? = null

    /**
     * The last hop reached: the last completed hop, or the root command's furthest stage when it is further and no saga
     * hop completed yet (its commit before or after an ACCEPTED hop, #7895), which never goes back to an earlier one
     * whatever order its results arrive in.
     */
    var lastReached: CommandResult? = null
        private set

    /**
     * Whether a result reached the wait: a hop reached, a result buffered until an earlier one applies, or its end. A
     * command sent through a command topic was written once one has: only its owner signals it.
     */
    val heard: Boolean get() = lastReached != null || outcome != null || buffered != null

    /** The result the wait ended with, once it ended. */
    var outcome: CommandResult? = null
        private set

    /**
     * Applies [result] and whatever it lets the buffered results apply; returns the results that reached the hop
     * their generation waits for, one per command, in order, ending with the final one when the wait ended. Null
     * when [result] is a duplicate or the wait already ended.
     */
    fun offer(result: CommandResult): List<CommandResult>? {
        val id = result.commandId
        // A held SUCCEEDED HANDLED hop proves the command committed; a FAILED UNKNOWN commit signal arriving after it
        // completes COMMITTED instead of failing the wait (#7996).
        val proven = result.hop.stage == Stage.COMMITTED &&
            result.status == CommandResult.Status.FAILED &&
            result.error?.code == FrameworkCodes.COMMAND_UNKNOWN &&
            holds(id)
        val commit = result.hop.stage == Stage.COMMITTED && markCommitted(id)
        if (result.hop.stage == Stage.COMMITTED && result.results.isNotEmpty()) {
            (committedResults ?: HashMap<String, Map<String, Any>>().also { committedResults = it })
                .putIfAbsent(result.commandId, result.results)
        }
        if (outcome != null || !markSeen(result)) {
            return null
        }
        val completed = ArrayList<CommandResult>(2)
        if (proven) {
            proveCommit(id, result.function, completed)
            reapply(true, completed)
            return completed
        }
        // A command's first commit lets the later hops held for it apply.
        reapply(apply(result, completed) || (commit && holds(id)), completed)
        endAtDuplicate(result, completed)
        return completed
    }

    /**
     * The commands of the current generation whose later hop is [held] for their commit: [Waiting] gives each commit
     * a grace to come. A held hop of a later generation is not counted until its generation is the current one.
     */
    fun holders(): Set<String> {
        val pending = buffered ?: return emptySet()
        var result: HashSet<String>? = null
        for (item in pending) {
            if (inGeneration(item.commandId) && held(item)) {
                (result ?: HashSet<String>().also { result = it }).add(item.commandId)
            }
        }
        return result ?: emptySet()
    }

    /**
     * The grace of [commandIds], or the deadline, passed while the wait goes on: applies their later hops held for a
     * commit that has not come, as reached, and returns the results they completed. Their later hops no longer wait
     * for their commit; a commit that comes after changes nothing it applied.
     */
    fun release(commandIds: Set<String>): List<CommandResult> {
        (released ?: HashSet<String>().also { released = it }) += commandIds
        val completed = ArrayList<CommandResult>(2)
        commandIds.forEach { id ->
            if (!isCommitted(id)) {
                proveCommit(id, null, completed)
            }
        }
        reapply(true, completed)
        return completed
    }

    /**
     * Proves [commandId]'s COMMITTED stage from its held SUCCEEDED HANDLED hop: records [commandId] as committed,
     * ensures [lastReached] for the root command is at least COMMITTED, and applies the proven COMMITTED result so a
     * plan naming COMMITTED before the HANDLED hop completes COMMITTED and advances to the held hop (#7996).
     */
    private fun proveCommit(commandId: String, function: FunctionInfo?, completed: MutableList<CommandResult>) {
        val handled = buffered?.firstOrNull {
            it.commandId == commandId && it.hop.stage == Stage.HANDLED && it.status == CommandResult.Status.SUCCEEDED
        } ?: return
        val commit = handled.copyWith(
            hop = Hop.committed(handled.ref.type.context),
            status = CommandResult.Status.SUCCEEDED,
            function = function ?: handled.function,
            derived = emptyList(),
            results = emptyMap(),
        )
        if (past == null && commandId == rootCommandId && !behind(Stage.COMMITTED)) {
            lastReached = commit
        }
        markCommitted(commandId)
        apply(commit, completed)
    }

    /** Applies the buffered results again, in arrival order, for as long as [moved] says the chain moved. */
    private fun reapply(moved: Boolean, completed: MutableList<CommandResult>) {
        var again = moved
        while (again && outcome == null) {
            val pending = buffered ?: break
            buffered = null
            again = false
            pending.forEach { again = apply(it, completed) || again }
        }
    }

    /** Whether a later hop of [commandId] is held for its commit. */
    private fun holds(commandId: String): Boolean =
        buffered?.any {
            it.commandId == commandId && it.hop.stage == Stage.HANDLED && it.status == CommandResult.Status.SUCCEEDED
        } == true

    /**
     * Whether [result] is a SUCCEEDED later hop the plan names, one the wait answers with, of a command whose commit
     * has not reached the wait yet, while it may still. A hop the plan does not name is only progress for a timeout,
     * and a failure ends the wait at once: neither waits for the commit's results.
     */
    private fun held(result: CommandResult): Boolean =
        result.status == CommandResult.Status.SUCCEEDED && result.hop.stage == Stage.HANDLED && result.hop in hops &&
            !isCommitted(result.commandId) && released?.contains(result.commandId) != true

    /**
     * Buffers [result] when it cannot apply yet: its command belongs to a generation not known yet, or it is a later
     * hop [held] for its command's commit. True when it was buffered.
     */
    private fun deferred(result: CommandResult): Boolean {
        if (inGeneration(result.commandId) && !held(result)) {
            return false
        }
        buffer(result)
        return true
    }

    /**
     * Ends the wait with [result], into [completed], when it is the root command's commit as a duplicate and the wait
     * goes on: what the duplicate did not reach with its commit, it will not reach, since nothing signals it again.
     * A commit the plan names was just emitted as that hop, last: it is the wait's end too, one result emitted once
     * (#6882).
     */
    private fun endAtDuplicate(result: CommandResult, completed: MutableList<CommandResult>) {
        if (outcome != null || !result.duplicate || result.hop.stage != Stage.COMMITTED) {
            return
        }
        if (result.commandId == rootCommandId) {
            outcome = result
            if (completed.lastOrNull() !== result) completed += result
        }
    }

    /**
     * [result] with the results its command answered at COMMITTED, when it is a result at a later hop that has none
     * of its own; [result] itself otherwise. A failed or rejected later hop is never held for COMMITTED, so it carries
     * commit results only when COMMITTED arrived before settlement (#7996).
     */
    fun carry(result: CommandResult): CommandResult {
        if (result.hop.stage != Stage.HANDLED || result.results.isNotEmpty()) {
            return result
        }
        return committedResults?.get(result.commandId)?.let { result.copyWith(results = it) } ?: result
    }

    /** Ends the wait with [result], unless it already ended; returns it as the final result. */
    fun finish(result: CommandResult): List<CommandResult>? {
        if (outcome != null) {
            return null
        }
        outcome = result
        return listOf(result)
    }

    /** Applies [result]; true when it moved the chain to a next hop or ended the wait. */
    private fun apply(result: CommandResult, completed: MutableList<CommandResult>): Boolean {
        val id = result.commandId
        if (past?.contains(id) == true || outcome != null) {
            return false
        }
        if (deferred(result)) {
            return false
        }
        if (result.status != CommandResult.Status.SUCCEEDED) {
            outcome = result
            completed += result
            return true
        }
        val target = hops[index]
        return when {
            result.hop == target -> recordTargetReached(id, result, completed)

            laterInGeneration(result.hop) -> {
                buffer(result)
                false
            }

            else -> {
                // Progress the plan does not wait for, such as COMMITTED before the snapshot: kept for a timeout,
                // after an ACCEPTED hop too (#7895), until a saga hop moved the chain to derived commands. A stage
                // never goes back: a COMMITTED that came first stays when the ACCEPTED of a command topic, offered
                // once the broker acknowledged it, arrives after it.
                if (past == null && progress(result, target) && !behind(result.hop.stage)) {
                    lastReached = result
                }
                false
            }
        }
    }

    private fun recordTargetReached(
        id: String,
        result: CommandResult,
        completed: MutableList<CommandResult>,
    ): Boolean {
        val gen = derivedGeneration
        if (gen == null) {
            completed += result
            completeSingle(result)?.let { ended -> completed[completed.lastIndex] = ended }
            return true
        }
        val map = reached ?: LinkedHashMap<String, CommandResult>(gen.size * 2).also { reached = it }
        if (map.put(id, result) == null) {
            completed += result
        }
        if (map.size == gen.size) {
            // A hop completes only with the first result of its last command, emitted just now: a chain
            // that ended early ends with that result marked as its end, not with one more result.
            completeMulti(map)?.let { ended -> completed[completed.lastIndex] = ended }
            return true
        }
        return false
    }

    /**
     * Whether [result], the root command's, is progress short of [target]: a stage up to its, or the command's own
     * commit, which a command topic's owner may signal before the broker's acknowledgement (ACCEPTED) arrived.
     */
    private fun progress(result: CommandResult, target: Hop): Boolean =
        result.hop.stage <= target.stage || result.hop.stage == Stage.COMMITTED

    private fun buffer(result: CommandResult) {
        (buffered ?: ArrayList<CommandResult>().also { buffered = it }) += result
    }

    /** Whether [stage] is before the stage the wait already reached. */
    private fun behind(stage: Stage): Boolean = lastReached?.let { stage < it.hop.stage } == true

    private fun laterInGeneration(hop: Hop): Boolean {
        for (next in index + 1 until hops.size) {
            if (isSaga(next - 1)) {
                return false
            }
            if (hops[next] == hop) {
                return true
            }
        }
        return false
    }

    /** A HANDLED hop followed by more hops: a saga's, whose results name the next generation. */
    private fun isSaga(at: Int): Boolean = hops[at].stage == Stage.HANDLED && at < hops.lastIndex

    /**
     * Completes the current hop, whose results were already emitted one per command: the next generation is what the
     * saga hop's results derived together, and the hop as a whole, with all of them, is what a timeout reports.
     *
     * A saga hop that derived nothing, with hops still to come, ends the chain early: the wait ends at
     * this hop, with its own status, its result marked [CommandResult.chainEnded] and naming the hops not reached
     * ([CommandResult.pending]). Returns that result; null when the chain goes on or reached its plan's last hop.
     */
    private fun completeSingle(last: CommandResult): CommandResult? {
        val saga = isSaga(index)
        val derived = if (saga) last.derived.toCollection(LinkedHashSet()) else emptySet()
        val result = if (saga) last.copyWith(derived = derived.toList()) else last
        return finishHop(result, saga, derived)
    }

    private fun completeMulti(map: LinkedHashMap<String, CommandResult>): CommandResult? {
        val saga = isSaga(index)
        val derived = if (saga) map.values.flatMapTo(LinkedHashSet()) { it.derived } else emptySet()
        val last = map.values.last()
        val result = if (saga) last.copyWith(derived = derived.toList()) else last
        map.clear()
        return finishHop(result, saga, derived)
    }

    private fun finishHop(result: CommandResult, saga: Boolean, derived: Set<String>): CommandResult? {
        // The root command's commit stays when its ACCEPTED hop completes after it (#7895).
        if (past != null || !behind(result.hop.stage)) {
            lastReached = result
        }
        index++
        if (saga) {
            val previous = past ?: HashSet<String>().also { past = it }
            val gen = derivedGeneration
            if (gen == null) previous += rootCommandId else previous += gen
            derivedGeneration = derived
        }
        if (index == hops.size) {
            outcome = result
        } else if (saga && derived.isEmpty()) {
            return result.copyWith(chainEnded = true, pending = hops.subList(index, hops.size).toList()).also {
                outcome = it
            }
        }
        return null
    }

    private fun inGeneration(commandId: String): Boolean =
        derivedGeneration?.contains(commandId) ?: (commandId == rootCommandId)

    private fun isCommitted(commandId: String): Boolean =
        if (commandId == rootCommandId) rootCommitted else otherCommitted?.contains(commandId) == true

    private fun markCommitted(commandId: String): Boolean = if (commandId == rootCommandId) {
        if (rootCommitted) {
            false
        } else {
            rootCommitted = true
            true
        }
    } else {
        (otherCommitted ?: HashSet<String>(4).also { otherCommitted = it }).add(commandId)
    }

    /**
     * Whether [result] is no copy of one offered before, noted from now on. A refusal at ACCEPTED is none either,
     * unless its command is known to have committed.
     */
    private fun markSeen(result: CommandResult): Boolean {
        if (result.hop.stage == Stage.ACCEPTED && result.status == CommandResult.Status.REJECTED) {
            return !isCommitted(result.commandId) && !holds(result.commandId)
        }
        val firstHop = firstSeenHop
        if (firstHop == null) {
            firstSeenHop = result.hop
            firstSeenCommandId = result.commandId
            firstSeenSource = result.function
            return true
        }
        if (firstHop == result.hop &&
            firstSeenCommandId == result.commandId &&
            firstSeenSource == result.function
        ) {
            return false
        }
        return (moreSeen ?: HashSet<SignalKey>(4).also { moreSeen = it }).add(SignalKey.of(result))
    }
}

/**
 * What identifies a signal of a wait (the wait itself aside): the [hop] reached, by which [commandId], and
 * its [source], the function that produced the result, of the context that signalled ([FunctionInfo.context]): a
 * subscription, or the decide function of a command that another context executed.
 */
internal data class SignalKey(val hop: Hop, val commandId: String, val source: FunctionInfo) {
    companion object {
        fun of(result: CommandResult): SignalKey = SignalKey(result.hop, result.commandId, result.function)
    }
}
