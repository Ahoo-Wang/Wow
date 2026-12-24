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

package me.ahoo.wow.simulation

/** A caller sent [requestId] as command [commandId] to [aggregate] through [node]. */
data class Invoke(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val commandId: String,
    val requestId: String,
    val aggregate: String,
    val kind: String,
) : Event

/** The answer the caller of [commandId] got. */
data class Answer(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val commandId: String,
    val requestId: String,
    val outcome: Outcome,
) : Event

/** What a caller was answered, as the checker reads it. */
sealed interface Outcome {
    /** This command committed at [version]. */
    data class Committed(val version: Int) : Outcome

    /** The request had committed already, at [version]. */
    data class Duplicate(val version: Int) : Outcome

    /** Refused, nothing written. */
    data object Rejected : Outcome

    /** Accepted, nothing changed. */
    data object Unchanged : Outcome

    /** Other writers kept winning its version. */
    data object Contended : Outcome

    /** Not executed: a full lane, or a peer with too many forwards. */
    data object Busy : Outcome

    /** Not executed: a scheduled command due later than the kernel waits for, which its firing sends again later. */
    data object NotDue : Outcome

    /** Whether it committed is not known. */
    data class Unknown(val cause: String) : Outcome

    /** The caller stopped waiting, or the node it waited on went down: it was told nothing. */
    data object Lost : Outcome

    /** The execution failed with a failure the simulation injected (a store's): nothing written. */
    data class Failed(val cause: String) : Outcome

    /** A failure nothing injected: a defect, of the simulation or of what it runs. */
    data class Unexpected(val cause: String) : Outcome
}

/**
 * [node] began executing [commandId], with its partition's lease [held] or not: the lease of the command's own call. A
 * command a batch takes runs under the lease of the batch's leader.
 */
data class Exec(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val commandId: String,
    val requestId: String,
    val held: Boolean,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
) : Event

/** A decide that does I/O began for [requestId] on the state at [stateVersion]. */
data class IoDecide(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val commandId: String,
    val requestId: String,
    val aggregate: String,
    val stateVersion: Int,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
) : Event

/** The log committed [aggregate]@[version] for [requestId], appended by [node], at [sequence] of [partition]. */
data class Commit(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val aggregate: String,
    val version: Int,
    val requestId: String,
    val commandId: String,
    val partition: Int,
    val sequence: Long,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
) : Event

/** [node]'s state cache was told [aggregate] reached [version] ([me.ahoo.wow.kernel.StateCache.dropBefore]). */
data class Notice(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val aggregate: String,
    val version: Int,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
) : Event

/** [node]'s state cache gave the state of [aggregate] at [version], null on a miss. */
data class Take(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val aggregate: String,
    val version: Int?,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
    /** The command whose execution took it ([Running]): a batch's leader; null outside an execution. */
    val commandId: String?,
) : Event

/**
 * [node]'s log answered its append of [aggregate] at [version] as committed: the node knows it. An append whose answer
 * was lost (the store failed after it wrote) commits without this.
 */
data class Acknowledged(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val aggregate: String,
    val version: Int,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
) : Event

/**
 * [node]'s execution of [commandId] settled as [outcome], whatever its caller is told: a reply may be lost, and a caller
 * may give up, while the node's cache still holds what the execution learnt.
 */
data class Settled(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val commandId: String,
    val outcome: Outcome,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
) : Event

/** [node]'s kernel put the state of [aggregate] at [version] back in its cache. */
data class Put(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val aggregate: String,
    val version: Int,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
) : Event

/** [node]'s state cache dropped the states of [partition] ([me.ahoo.wow.kernel.StateCache.invalidate]). */
data class Invalidate(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val partition: Int,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
) : Event

/** [node]'s log served a read of [aggregate] ([name]): what the log held at this step is what the read saw. */
data class Read(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val aggregate: String,
    val name: String,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
) : Event

/** A pure decide of [commandId] began on the state of [aggregate] at [stateVersion]. */
data class Decided(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val commandId: String,
    val aggregate: String,
    val stateVersion: Int,
    /** Which run of [node] between restarts: 0 for the first. */
    val incarnation: Int,
) : Event

/** The run stopped its nodes and closed its raw tails: what commits after this, no tail is still reading. */
data class RunEnd(override val step: Long, override val at: Long, override val node: Int) : Event

/**
 * Raw tail [tail] opened on [partition] after [after], as [start] says ([TailStart]): a reader of the log apart from the
 * nodes (its [node] is -1), whose deliveries [Checker]'s I3 reads.
 */
data class TailOpen(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val tail: Int,
    val partition: Int,
    val start: TailStart,
    val after: Long,
) : Event

/** Raw tail [tail] delivered the entry at [sequence] of [partition]: [aggregate] at [version]. */
data class TailDelivered(
    override val step: Long,
    override val at: Long,
    override val node: Int,
    val tail: Int,
    val partition: Int,
    val sequence: Long,
    val aggregate: String,
    val version: Int,
) : Event
