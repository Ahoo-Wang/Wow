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

package me.ahoo.wow.runtime.command

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.runtime.cluster.intakeGroup
import me.ahoo.wow.runtime.source.TopicIncarnations
import me.ahoo.wow.runtime.source.UnadoptedCheckpointsException
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.RecordedIncarnation
import me.ahoo.wow.spi.transport.PartitionedSource

/**
 * The incarnation of a context's command [topic] its intake reads ([PartitionedSource.incarnation]): a topic deleted
 * and created again under its name holds other commands at the same offsets, so the intake keeps its checkpoints per
 * incarnation, as a topic subscription does ([TopicIncarnations]).
 *
 * The intake's runtime is built with its context and runs in its log group's ownership ([group], whose leases it runs
 * under and by whose name its runtime keys its checkpoints), so the incarnation is resolved once, at its first read of
 * its [checkpoints] as it starts, and kept until the node stops: a command topic created again while the node runs is
 * refused by name ([source], [TopicIncarnations.guarded]) until the node starts again, and is then read from where the
 * intake starts ([CommandIntake]: the beginning, or the end for the ledger's commands alone).
 *
 * Its checkpoints are offsets of the topic, not positions in the log, so they are kept in a group of the intake's own,
 * `intake:<context>` beside the log group `<context>` ([intakeGroup]), under the incarnation it reads, or under none for
 * a source that tells none (#8613): never among the log subscriptions' checkpoints of [group], where a subscription
 * that joins the stream would take them for a subscription that has read the log's partition. The incarnation is
 * recorded for the intake's group ([TopicIncarnations.record]), and the checkpoints of the incarnations before it are
 * told once, at that start.
 */
internal class IntakeIncarnation(
    private val source: PartitionedSource,
    private val topic: String,
    private val group: LeaseGroup,
    private val store: CheckpointStore,
) {
    private val intake = intakeGroup(group.service, group.name)
    private val incarnations = TopicIncarnations(topic, intake, store, intake = true)

    /** [group]'s checkpoints under no incarnation: the log group's, which the intake's runtime is built with. */
    private val logGroup = CheckpointGroup.of(group)
    private val lock = Mutex()

    @Volatile
    private var resolved = false

    /**
     * Whether the intake reads its topic: its runtime has a subscription, which a node that takes no commands and
     * whose command topic the ledger cannot read has not. An intake that reads nothing is not refused ([resolve]).
     */
    @Volatile
    var reads: () -> Boolean = { true }

    /**
     * The group an operator meets the intake under, in its views, parked entries, notices, spans, metrics and health:
     * its own (`intake:<context>`) under the incarnation it reads once resolved, under none before and for a source
     * that tells none.
     */
    val shown: CheckpointGroup get() = incarnations.groupOf(incarnation)

    /** The incarnation the intake reads, once resolved ([resolve]); null before, and for a source that tells none. */
    @Volatile
    var incarnation: String? = null
        private set

    /** The incarnation the intake reads, asked of the source the first time and kept from then on. */
    suspend fun resolve(): String? {
        if (resolved) return incarnation
        lock.withLock {
            if (!resolved) {
                val current = source.incarnation(topic)
                // Before the intake reads: checkpoints of no incarnation refuse it until an operator decides (#8064).
                if (reads()) {
                    incarnations.requireAdopted(current)
                }
                incarnations.record(current)
                incarnations.earlierReport(current, left = null)?.let { report -> logger.warn { report } }
                incarnation = current
                resolved = true
            }
        }
        return incarnation
    }

    /**
     * [source] as the intake reads it: each read it places is checked against the incarnation resolved, and one of
     * another incarnation is refused, its refusal saying the intake joins it when its node starts again ([JOINS]).
     */
    val guarded: PartitionedSource = incarnations.guarded(source, JOINS) { resolve() }

    /** The intake's entries of [topic], of a log of [partitions] partitions: read [guarded], parked with [incarnation]. */
    fun entries(partitions: Int, observer: Observer): MessageEntries =
        MessageEntries.commands(topic, guarded, partitions, observer) { incarnation }

    /**
     * The intake's checkpoints: those its runtime keeps in [group] are kept in the intake's own group, under the
     * incarnation it reads, or under none for a source that tells none; the incarnations recorded are [store]'s. Every
     * member is forwarded, the leader epoch's too: a command topic's entries carry their leader epochs, and a member
     * left to its default would drop the epoch and with it the fence a start reads (#9787).
     */
    val checkpoints: CheckpointStore = object : CheckpointStore {
        private suspend fun of(group: CheckpointGroup): CheckpointGroup =
            if (group == logGroup) incarnations.groupOf(resolve()) else group

        override suspend fun load(group: CheckpointGroup, subscription: String, partition: Int): Long? =
            store.load(of(group), subscription, partition)

        override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int): Checkpoint? =
            store.loadCheckpoint(of(group), subscription, partition)

        override suspend fun list(group: CheckpointGroup): List<Checkpoint> = store.list(of(group))

        override suspend fun list(group: CheckpointGroup, subscription: String): List<Checkpoint> =
            store.list(of(group), subscription)

        override suspend fun save(group: CheckpointGroup, subscription: String, partition: Int, position: Long) =
            store.save(of(group), subscription, partition, position)

        override suspend fun save(
            group: CheckpointGroup,
            subscription: String,
            partition: Int,
            position: Long,
            leaderEpoch: Int?,
        ) = store.save(of(group), subscription, partition, position, leaderEpoch)

        override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) =
            store.saveAll(of(group), checkpoints)

        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> =
            store.begin(of(group), checkpoints)

        override suspend fun recordIncarnation(group: LeaseGroup, incarnation: String, at: Long) =
            store.recordIncarnation(group, incarnation, at)

        override suspend fun incarnations(group: LeaseGroup): List<RecordedIncarnation> = store.incarnations(group)
    }

    companion object {
        private val logger = KotlinLogging.logger {}

        /**
         * At its node's start, before any handler runs: the refusal of the checkpoints the intake of the command
         * [topic] of the context of the log [group] keeps in its own group (`intake:<context>`) under no incarnation
         * ([TopicIncarnations.unadoptedAtStart]); null when there is none, and when they cannot be read now, which its
         * first read judges then ([resolve]).
         */
        suspend fun unadoptedAtStart(
            source: PartitionedSource,
            topic: String,
            group: LeaseGroup,
            store: CheckpointStore,
        ): UnadoptedCheckpointsException? =
            TopicIncarnations(topic, intakeGroup(group.service, group.name), store, intake = true)
                .unadoptedAtStart { source.incarnation(topic) }

        /** When the intake joins a new incarnation of its topic, as its refusals say. */
        private const val JOINS = "when its node starts again"
    }
}
