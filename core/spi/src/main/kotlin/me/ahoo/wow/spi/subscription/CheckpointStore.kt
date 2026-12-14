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

package me.ahoo.wow.spi.subscription

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi

/**
 * The checkpoints of subscriptions (documentation/designs/04-subscriptions.md §1): one per (checkpoint group,
 * subscription, partition), the lowest log sequence up to which every entry of the partition is completed; and the
 * incarnations of a topic the subscriptions of a lease group have read ([recordIncarnation]), which are not
 * checkpoints and are never listed with them.
 *
 * A checkpoint only moves forward: [save] ignores a position lower than the stored one, and saving the stored one
 * again changes nothing. When a source reports Kafka leader epochs ([Checkpoint.leaderEpoch]), the store also fences
 * writes by epoch: a save carrying a lower leader epoch than the stored one is ignored even at a higher position, a
 * save carrying no epoch keeps the stored one, and a higher epoch (or the first epoch) at the same or higher position
 * advances the stored checkpoint. That is what makes a lease handover safe without fencing: while ownership of
 * a partition moves, the old owner may still save for a short while; its positions are never ahead of what it really
 * completed, so the store keeps the highest completed position whichever owner wrote last, and a late, lower write
 * from a zombie owner is harmless. Replaying from an earlier position is not a backward save: it is a new subscription.
 *
 * A backend keys a checkpoint by its group's parts, each a column of its own (the service, the group's name, the
 * incarnation), with the subscription and the partition: two groups that differ in any part keep their checkpoints
 * apart, whatever their parts hold.
 */
@WowSpi
interface CheckpointStore {
    /** The checkpoint of [subscription] in [group] for [partition], or null when it has none yet. */
    suspend fun load(group: CheckpointGroup, subscription: String, partition: Int): Long?

    /**
     * The checkpoint of [subscription] in [group] for [partition], including its [Checkpoint.leaderEpoch] when
     * recorded, or null when it has none yet. A backend overrides this to read position and leader epoch in one
     * lookup; this default wraps [load] with no leader epoch.
     */
    suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int): Checkpoint? =
        load(group, subscription, partition)?.let { Checkpoint.of(subscription, partition, it) }

    /**
     * Every checkpoint of [group], of each subscription and partition, in no order: the subscriptions of the group
     * that have read its stream. A subscription that starts where its service joins a stream reads it from the
     * beginning only when no other subscription of the group did. Checkpoints only: an incarnation recorded
     * ([recordIncarnation]) is none.
     */
    suspend fun list(group: CheckpointGroup): List<Checkpoint>

    /**
     * The checkpoints of [subscription] in [group], one per partition it has read, in no order: what a subscription's
     * progress over the partitions run elsewhere reads, the validator of a count query. A backend reads them by the
     * prefix of its key (group, subscription), so the read does not grow with the group's other subscriptions; this
     * default filters [list].
     */
    suspend fun list(group: CheckpointGroup, subscription: String): List<Checkpoint> =
        list(group).filter { it.subscription == subscription }

    /** Moves the checkpoint to [position] if that is ahead of the stored one; otherwise does nothing. */
    suspend fun save(group: CheckpointGroup, subscription: String, partition: Int, position: Long)

    /**
     * Moves the checkpoint to [position] with [leaderEpoch] (when known) if it moves forward and does not regress
     * below the stored [Checkpoint.leaderEpoch]; otherwise does nothing. A backend overrides this to persist
     * [leaderEpoch] and enforce the epoch fence; this default delegates to [save] without an epoch.
     */
    suspend fun save(
        group: CheckpointGroup,
        subscription: String,
        partition: Int,
        position: Long,
        leaderEpoch: Int?,
    ) {
        save(group, subscription, partition, position)
    }

    /**
     * [save]s each of [checkpoints] in [group]: what a subscription runtime's periodic save stores at once, one per
     * subscription and partition whose checkpoint moved. Each is saved as [save] would, on its own: a failure may leave
     * some saved and others not, which only means those are saved again later. A backend stores them in as few round
     * trips as it can; this default saves them one by one.
     */
    suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
        checkpoints.forEach {
            if (it.leaderEpoch == null) {
                save(group, it.subscription, it.partition, it.position)
            } else {
                save(group, it.subscription, it.partition, it.position, it.leaderEpoch)
            }
        }
    }

    /**
     * Records [incarnation] of a topic as one the subscriptions of [group] have read, [at] epoch milliseconds: once,
     * the first time standing, so recording it again changes nothing. Their checkpoints in it are those of
     * `CheckpointGroup(group, incarnation)`.
     */
    suspend fun recordIncarnation(group: LeaseGroup, incarnation: String, at: Long)

    /**
     * The incarnations recorded for [group] ([recordIncarnation]), of no other group, in the order they were recorded:
     * by [RecordedIncarnation.recordedAt], one recorded at the same time ordered by its name.
     */
    suspend fun incarnations(group: LeaseGroup): List<RecordedIncarnation>
}

/**
 * The group a checkpoint is kept in: the lease [group] whose subscriptions read, and the [incarnation] of the topic
 * they read, `''` for none (a log, or a source that tells no incarnation). A topic deleted and created again under
 * its name is another incarnation, whose offsets name other messages, so its checkpoints are kept apart.
 *
 * Construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class CheckpointGroup @InternalWowApi constructor(val group: LeaseGroup, val incarnation: String = "") {
    /**
     * The group as logs and messages print it, [LeaseGroup.display] and `#<incarnation>` when it has one: never
     * stored, and never read back.
     */
    val display: String get() = if (incarnation.isEmpty()) group.display else "${group.display}#$incarnation"

    override fun equals(other: Any?): Boolean =
        this === other || other is CheckpointGroup && group == other.group && incarnation == other.incarnation

    override fun hashCode(): Int = 31 * group.hashCode() + incarnation.hashCode()

    override fun toString(): String = "CheckpointGroup(group=$group, incarnation=$incarnation)"

    companion object {
        /** The checkpoint group of [group] in [incarnation]; parameters added later come last, with a default. */
        @JvmStatic
        fun of(group: LeaseGroup, incarnation: String = ""): CheckpointGroup = CheckpointGroup(group, incarnation)
    }
}

/**
 * The checkpoint of [subscription] in [partition], at [position], with the broker [leaderEpoch] of the last completed
 * record when the source reports one (null for the event log or a source that reports none), as
 * [CheckpointStore.saveAll] saves it.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class Checkpoint @InternalWowApi constructor(
    val subscription: String,
    val partition: Int,
    val position: Long,
    val leaderEpoch: Int? = null,
) {
    init {
        require(leaderEpoch == null || leaderEpoch >= 0) { "A leader epoch is never negative: $leaderEpoch." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is Checkpoint && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "Checkpoint(subscription=$subscription, partition=$partition, position=$position, leaderEpoch=$leaderEpoch)"

    private fun valueFields(): List<Any?> = listOf(subscription, partition, position, leaderEpoch)

    companion object {
        /** A Checkpoint of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            subscription: String,
            partition: Int,
            position: Long,
            leaderEpoch: Int? = null,
        ): Checkpoint = Checkpoint(subscription, partition, position, leaderEpoch)

        /**
         * The checkpoint resulting from saving [next] over [stored], or null when [next] does not move forward or is
         * fenced by a lower [Checkpoint.leaderEpoch]. Preserves [stored]'s leader epoch when [next] carries none.
         */
        @InternalWowApi
        fun advance(stored: Checkpoint?, next: Checkpoint): Checkpoint? {
            if (stored == null) {
                return next
            }
            if (stored.leaderEpoch != null && next.leaderEpoch != null && next.leaderEpoch < stored.leaderEpoch) {
                return null
            }
            if (next.position < stored.position) {
                return null
            }
            val mergedEpoch = next.leaderEpoch ?: stored.leaderEpoch
            val moved = next.position > stored.position ||
                (next.position == stored.position && mergedEpoch != stored.leaderEpoch)
            return if (moved) Checkpoint(next.subscription, next.partition, next.position, mergedEpoch) else null
        }
    }
}

/**
 * An [incarnation] of a topic recorded for a lease group ([CheckpointStore.recordIncarnation]), first [recordedAt]
 * (epoch milliseconds).
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class RecordedIncarnation @InternalWowApi constructor(val incarnation: String, val recordedAt: Long) {
    override fun equals(other: Any?): Boolean =
        this === other || other is RecordedIncarnation && incarnation == other.incarnation &&
            recordedAt == other.recordedAt

    override fun hashCode(): Int = 31 * incarnation.hashCode() + recordedAt.hashCode()

    override fun toString(): String = "RecordedIncarnation(incarnation=$incarnation, recordedAt=$recordedAt)"

    companion object {
        /** A RecordedIncarnation of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(incarnation: String, recordedAt: Long): RecordedIncarnation =
            RecordedIncarnation(incarnation, recordedAt)
    }
}
