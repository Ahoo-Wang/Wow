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

package me.ahoo.wow.spi.ledger

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi

/**
 * The entries of one aggregate that an operator skipped, which its subscription does not handle again, not after a
 * restart below them either: those whose ordinal is [from] or later and whose sequence in their partition is [through]
 * or earlier. It is a range, not one bound, since an aggregate may be parked again below what was skipped: a retry then
 * handles what comes before the range and passes over the range itself.
 *
 * [from] orders an aggregate's entries among themselves: its stream's version, or, in a topic of commands or receipts,
 * its place in the topic. [through] orders the entries of a partition, as the subscription's checkpoint does, so the
 * range is of no use once the stored checkpoint is at [through] or past it. The two are not measured alike, so neither
 * bounds the other: a topic that starts at an aggregate's version 500 holds it at sequence 1.
 *
 * It counts for the partition and the topic incarnation of the [ParkedAggregate] that carries it, and for no other. So
 * where a published topic gains partitions and an aggregate's later records go to another one, its next parking there
 * drops the range of the partition it left: a restart below that range handles its entries there again.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class SkippedRange @InternalWowApi constructor(
    val from: Long,
    val through: Long,
) {
    init {
        require(from >= 0) { "An entry's ordinal is never negative." }
        require(through >= 0) { "A partition's sequence is never negative." }
    }

    /** Whether the entry at [ordinal] among its aggregate's, and at [sequence] in its partition, was skipped. */
    @InternalWowApi
    fun covers(ordinal: Long, sequence: Long): Boolean = ordinal >= from && sequence <= through

    /**
     * The range of this one and [other]. What lies between the two was handled, since an aggregate's entries are
     * handled in order: only a copy of it could still come, by a restart or a retry from below, and passing over a copy
     * loses nothing. In one case more than a copy comes: a snapshot that another durable commit covers is written with
     * `synchronous_commit = off`. One written between two skips is lost if the database crashes before the checkpoint
     * is stored, and its entry is then passed over: the snapshot stays behind until the aggregate's next commit
     * overwrites it.
     *
     * So the range does not say which executions were skipped: [AwaitedReceipts.skippedVersions] does.
     */
    @InternalWowApi
    fun mergedWith(other: SkippedRange?): SkippedRange =
        if (other == null) this else SkippedRange(minOf(from, other.from), maxOf(through, other.through))

    companion object {
        /** The range from the ordinal [from] through the partition's sequence [through]. */
        @JvmStatic
        fun of(from: Long, through: Long): SkippedRange = SkippedRange(from, through)
    }
}

/**
 * Where a receipt was read: at [position] of [partition] of the context's receipts topic, in the topic's [incarnation]
 * ([me.ahoo.wow.spi.transport.PartitionedSource.incarnation]; null when the source tells none). Every receipt of one
 * source aggregate is in one partition, in order, so a receipt read again at the mark or before it is a copy.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class ReceiptMark @InternalWowApi constructor(
    val partition: Int,
    val position: Long,
    val incarnation: String? = null,
) {
    init {
        require(partition >= 0) { "A partition is never negative." }
        require(position >= 0) { "A receipt's position is never negative." }
        require(incarnation == null || incarnation.isNotBlank()) { "A topic's incarnation is never blank." }
    }

    /**
     * Whether [receipt] was read at this mark or before it, so it is a copy of one answered. One of another partition
     * or incarnation has no order with this mark, and is never taken for a copy.
     */
    @InternalWowApi
    fun covers(receipt: ReceiptMark): Boolean =
        partition == receipt.partition && incarnation == receipt.incarnation && receipt.position <= position

    companion object {
        /** A ReceiptMark of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(partition: Int, position: Long, incarnation: String? = null): ReceiptMark =
            ReceiptMark(partition, position, incarnation)
    }
}

/**
 * What a saga's subscription still waits to hear of the commands it sent to other contexts as it retried an aggregate:
 * the execution at the source stream's [version] was retried automatically [retries] times, and the ids [commands] of
 * what it sent have no receipt yet. A rejection of that execution parks the aggregate again with [retries], whichever
 * node reads it, so a restart or another owner does not start the retries anew.
 *
 * [automatic] is whether the retry that sent them was an automatic one: an operator's retry spends none of the entry's
 * retries, so its rejection exhausts none.
 *
 * [receipt] is the last rejection answered by parking the aggregate, null when there was none: one read again at it or
 * before it changes nothing. It outlives the commands while the aggregate is parked, or something of it is kept as
 * skipped.
 *
 * [skippedVersions] are the versions an operator skipped a parking from, whichever execution is awaited — together with
 * any later parked version displaced when an earlier rejection moved that parking back before it was skipped: a command
 * that one of them sent before may still be rejected, which parks nothing. They are not all that [SkippedRange] passes
 * over: an entry merely held back behind the parking sent nothing, and an entry handled before the parking was made or
 * between two skips was not skipped — the rejection of what such an execution sent parks the aggregate as any other.
 *
 * [coveredVersions] are later versions whose parking was displaced by an earlier rejection, or whose rejection was
 * absorbed while this aggregate remains parked at an earlier version (all strictly greater than
 * [ParkedAggregate.fromVersion]; technical failures refused behind an earlier parking are not recorded here). If an
 * operator skips the parking, they join [skippedVersions] so a late rejection of a command they had sent before parking
 * does not re-handle them; if a retry runs and hands over instead (or moves the parking past them), they are cleared so
 * rejections of commands re-sent by that retry still park normally.
 *
 * [commands] is empty only when there is a receipt, a version skipped, or a displaced version covered: no execution is
 * awaited then.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow. Within the same `wow_format`, a new
 * persisted field must be optional or defaulted and tolerate being overwritten when an older node replaces what is
 * awaited during a mixed-minor rollout (or wait for a `wow_format` increment).
 */
@WowSpi
@Poko
class AwaitedReceipts @InternalWowApi constructor(
    val version: Int,
    val retries: Int,
    val automatic: Boolean,
    val commands: Set<String>,
    val receipt: ReceiptMark? = null,
    val skippedVersions: Set<Int> = emptySet(),
    val coveredVersions: Set<Int> = emptySet(),
) {
    init {
        require(version >= 1) { "An event stream's version starts at 1." }
        require(retries >= 0) { "The retries of an execution are never negative." }
        require(commands.none { it.isBlank() }) { "A command id is never blank." }
        require(skippedVersions.all { it >= 1 }) { "A skipped version starts at 1." }
        require(coveredVersions.all { it >= 1 }) { "A covered version starts at 1." }
        require(
            commands.isNotEmpty() || receipt != null || skippedVersions.isNotEmpty() || coveredVersions.isNotEmpty(),
        ) {
            "What is awaited names a command without a receipt, the last receipt answered, a skipped version, or a " +
                "covered version."
        }
    }

    /** This AwaitedReceipts with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    @Suppress("LongParameterList")
    fun copyWith(
        version: Int = this.version,
        retries: Int = this.retries,
        automatic: Boolean = this.automatic,
        commands: Set<String> = this.commands,
        receipt: ReceiptMark? = this.receipt,
        skippedVersions: Set<Int> = this.skippedVersions,
        coveredVersions: Set<Int> = this.coveredVersions,
    ): AwaitedReceipts = AwaitedReceipts(
        version,
        retries,
        automatic,
        commands,
        receipt,
        skippedVersions,
        coveredVersions,
    )

    /** This with no version skipped, for an entry that keeps nothing as skipped; null when nothing else is in it. */
    @InternalWowApi
    fun withoutSkippedVersions(): AwaitedReceipts? =
        if (commands.isEmpty() && receipt == null && coveredVersions.isEmpty()) {
            null
        } else {
            copyWith(skippedVersions = emptySet())
        }

    /** This with no skipped or displaced-parked versions, for an entry taken over by another subscription. */
    @InternalWowApi
    fun withoutPlacementVersions(): AwaitedReceipts? =
        if (commands.isEmpty() && receipt == null) {
            null
        } else {
            copyWith(skippedVersions = emptySet(), coveredVersions = emptySet())
        }

    companion object {
        /** An AwaitedReceipts of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        @Suppress("LongParameterList")
        fun of(
            version: Int,
            retries: Int,
            automatic: Boolean,
            commands: Set<String>,
            receipt: ReceiptMark? = null,
            skippedVersions: Set<Int> = emptySet(),
            coveredVersions: Set<Int> = emptySet(),
        ): AwaitedReceipts = AwaitedReceipts(
            version,
            retries,
            automatic,
            commands,
            receipt,
            skippedVersions,
            coveredVersions,
        )
    }
}
