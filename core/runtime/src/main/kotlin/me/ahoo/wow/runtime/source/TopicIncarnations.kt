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

package me.ahoo.wow.runtime.source

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.transport.BoundedOffsets
import me.ahoo.wow.spi.transport.BoundedOffsetsSource
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceSignal
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The incarnations of one topic its subscriptions read ([PartitionedSource.incarnation]): a topic deleted and created
 * again under its name is another incarnation, whose offsets name other messages, so its subscriptions keep their
 * checkpoints per incarnation, in the group [groupOf] names, and never apply an offset of one to another.
 *
 * The incarnations read before are those the checkpoints of the topic's lease group, [base], are kept under
 * ([CheckpointStore.listByIncarnation]), so a node that starts after the topic was created again finds them
 * ([earlier]) and reports their checkpoints, which are kept and no longer read.
 *
 * The checkpoints it reports are only those of the topic's [readers]: every subscription's of [base] by default, a
 * group nothing but the topic's readers write under, a topic subscription's (`topic:<topic>`) as the intake's of a
 * context's command topic (`intake:<context>`).
 */
internal class TopicIncarnations(
    private val topic: String,
    private val base: LeaseGroup,
    private val checkpoints: CheckpointStore,
    /**
     * The subscriptions that read the topic, when only theirs of [base]'s checkpoints are to be told and checked; null,
     * the default, when every checkpoint of [base] and of its incarnations' groups is of a subscription of the topic.
     */
    private val readers: Set<String>? = null,
    /** Whether the topic is a context's command topic, read by its intake: what a refusal's wording names. */
    private val intake: Boolean = false,
) {
    /** The checkpoint group of [incarnation]: [base]'s under no incarnation for a source that cannot tell them. */
    fun groupOf(incarnation: String?): CheckpointGroup = CheckpointGroup.of(base, named(incarnation).orEmpty())

    /**
     * Stores, for each of the [subscriptions], a first checkpoint at 0 under [incarnation] in each of the [added]
     * partitions where it has none, all or none ([CheckpointStore.begin]): whichever node then starts one reads it from
     * its beginning, whatever the subscription's start, which is about the history before. Not the first offset retained
     * ([TopicBeginnings]): these were reading the topic, so what was deleted there meanwhile is lost to them, an offset
     * gap. A checkpoint that a node that saw the growth first stored, and moved on, stays as it is.
     */
    suspend fun beginAdded(incarnation: String?, subscriptions: Set<String>, added: IntRange) {
        val first = subscriptions.flatMap { subscription -> added.map { Checkpoint.of(subscription, it, 0L) } }
        checkpoints.begin(groupOf(incarnation), first)
    }

    /**
     * The checkpoints of [readers] (all of [base]'s when null) by the incarnation they are kept under, the empty name
     * for those of a source that told none, first; an incarnation none of [readers] has a checkpoint in is left out.
     */
    private suspend fun kept(readers: Set<String>?): Map<String, List<Checkpoint>> =
        checkpoints.listByIncarnation(base)
            .mapValues { (_, saved) -> saved.filter { readers?.contains(it.subscription) ?: true } }
            .filterValues { it.isNotEmpty() }
            .toSortedMap()

    /**
     * The checkpoints of the topic's [readers] left under incarnations other than [current], by incarnation: those of
     * a source that told none, under the empty name, first. Empty for a source that tells no incarnation, whose
     * checkpoints are [base]'s own.
     */
    suspend fun earlier(current: String?): Map<String, List<Checkpoint>> {
        val now = named(current) ?: return emptyMap()
        return kept(readers) - now
    }

    /**
     * The checkpoints of [readers] (the topic's [readers] by default) kept under no incarnation, while the topic names
     * [current] and that `(subscription, partition)` has no checkpoint under any incarnation named: those of a source
     * that told no incarnation then. Nothing tells whether the topic was created again since they were saved, so they
     * are neither read nor passed over ([requireAdopted]), including in a mixed state where other readers or
     * partitions already have named checkpoints (#8086). Empty otherwise, and for a source that tells no incarnation.
     * A checkpoint of a subscription that no longer reads the topic counts on neither side.
     */
    suspend fun unadopted(current: String?, readers: Set<String>? = this.readers): List<Checkpoint> =
        unadoptedState(current, readers).unadopted

    /**
     * The subscriptions of this topic that keep checkpoints under any earlier named incarnation (other than [current]);
     * empty when [current] is null. One with checkpoints under no incarnation alone is none: nothing tells which topic
     * they are of. Used by `StartFrom.JOIN` so a subscription that already read the topic before it was created again
     * starts the new incarnation from its beginning across every partition, rather than skipping to the end where
     * another subscription saved a checkpoint first (#8086).
     */
    suspend fun earlierReaders(current: String?): Set<String> = readersOf(earlier(current))

    /** [earlierReaders], told from the checkpoints [earlier] answered. */
    fun readersOf(earlier: Map<String, List<Checkpoint>>): Set<String> =
        (earlier - UNNAMED).values.flatten().mapTo(mutableSetOf()) { it.subscription }

    private class UnadoptedState(val unadopted: List<Checkpoint>, val mixed: Boolean)

    private suspend fun unadoptedState(current: String?, readers: Set<String>?): UnadoptedState {
        if (named(current) == null) {
            return UnadoptedState(emptyList(), false)
        }
        val kept = kept(readers)
        // Checkpoints under no incarnation adopt none, their own least of all (#8064).
        val adopted = (kept - UNNAMED).values.flatten().mapTo(mutableSetOf()) { it.subscription to it.partition }
        val missing = kept[UNNAMED].orEmpty().filter { (it.subscription to it.partition) !in adopted }
        return UnadoptedState(missing, mixed = adopted.isNotEmpty())
    }

    /**
     * Refuses [readers] in [current] while they have [unadopted] checkpoints, before any of them reads: an
     * [UnadoptedCheckpointsException] that names them and the ways out.
     */
    suspend fun requireAdopted(current: String?, readers: Set<String>? = this.readers) {
        refusalOf(current, readers)?.let { throw it }
    }

    /**
     * The refusal [requireAdopted] throws, at a node's start, the incarnation as [incarnation] reads it, for the node
     * to refuse every such group at once: null when there is none, and when the incarnation or the checkpoints cannot
     * be read now, the broker or the store away, for the check before the readers first read to judge (the topic's
     * join, the intake's first read): the node starts then, as it does without the check.
     */
    suspend fun unadoptedAtStart(
        readers: Set<String>? = this.readers,
        incarnation: suspend () -> String?,
    ): UnadoptedCheckpointsException? = try {
        refusalOf(incarnation(), readers)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") unreadable: Exception) {
        logger.info(FailureReasons.DEFAULT.forLog(unreadable)) {
            "The incarnation of $topic or its checkpoints cannot be read as the node starts " +
                "(${FailureReasons.DEFAULT.reasonOf(unreadable)}); they are judged before its subscriptions first read it."
        }
        null
    }

    private suspend fun refusalOf(current: String?, readers: Set<String>?): UnadoptedCheckpointsException? {
        val now = named(current) ?: return null
        val state = unadoptedState(now, readers)
        return state.unadopted.takeIf { it.isNotEmpty() }?.let {
            UnadoptedCheckpointsException(topic, base, now, it, mixed = state.mixed, intake = intake)
        }
    }

    /**
     * [source] as the subscriptions of [incarnation] read it: each read it places, each read of a partition's offsets
     * and each bounded read first asks the source which incarnation the topic is now, so none is placed in another
     * incarnation; a bounded read asks again once it has read (whether it finishes its range or its collector stops
     * early), before it answers. Another incarnation is refused by name ([TopicIncarnationException]) until the
     * subscriptions join it. [source] itself for a source that tells no incarnation: nothing is asked then.
     *
     * A read placed hands the source's messages on as they are, asked nothing more: nothing is added per message. A
     * topic deleted and created again after the read's check is met as the source meets it. One of Kafka goes on
     * fetching its offset under the topic's name, and ends on an offset out of range once the new partition is shorter
     * than it, as a topic just created is, or at a record of a lower leader epoch than the one before it (#7399); only
     * one whose first fetch after the recreation finds the new partition already at its offset, at no lower epoch (a
     * topic whose leader never changed is at epoch 0 on both sides), reads on in it until the refresh round joins the
     * new incarnation: what it reads then is handled again in the new one, and nothing is lost.
     *
     * What guards a [BoundedOffsetsSource] is one too, and what guards any other source is not: who reads the topic's
     * heads tells by it whether the source bounds each partition itself.
     */
    fun guarded(source: PartitionedSource, incarnation: String?): PartitionedSource =
        named(incarnation)?.let { joined -> guarded(source, AT_REFRESH) { joined } } ?: source

    /**
     * [source] guarded as [guarded] does, for an incarnation known only once [incarnation] answers it, which it is
     * asked before each check: a reader whose incarnation is resolved when it first reads (a context's command intake,
     * [me.ahoo.wow.runtime.command.IntakeIncarnation]). Nothing is checked while it answers none. A refusal says the
     * reader joins the new incarnation [joins], when it does.
     */
    fun guarded(source: PartitionedSource, joins: String, incarnation: suspend () -> String?): PartitionedSource =
        if (source is BoundedOffsetsSource) {
            BoundedGuarded(source, source, topic, joins, incarnation)
        } else {
            Guarded(source, topic, joins, incarnation)
        }

    /**
     * What a join of [incarnation] tells of the checkpoints kept under the topic's other incarnations
     * ([earlier]), which nothing reads any more, [left] being the one read until now; null when none is kept. They
     * are harmless, and left alone: no read is placed from one, and that a subscription has them is what tells a
     * `JOIN` one that it read the topic before ([earlierReaders]), so without them it could start at the end.
     */
    suspend fun earlierReport(incarnation: String?, left: String?): String? =
        reportOf(earlier(incarnation), incarnation, left)

    /** [earlierReport], told from the checkpoints [earlier] answered for [incarnation]. */
    fun reportOf(earlier: Map<String, List<Checkpoint>>, incarnation: String?, left: String?): String? {
        if (earlier.isEmpty()) return null
        val kept = earlier.entries.joinToString("; ") { (id, saved) ->
            val names = saved.map { it.subscription }.distinct().sorted().joinToString()
            "${id.ifEmpty { "none named" }}: ${saved.size} ($names)"
        }
        val count = earlier.values.sumOf { it.size }
        return (left?.let { "Topic $topic was created again: its subscriptions leave its incarnation $it and " } ?: "") +
            "${if (left == null) "Its subscriptions read topic $topic" else "read"} at its incarnation " +
            "$incarnation, each from where its start says. $count checkpoints of its earlier incarnations are " +
            "kept and no longer read, by incarnation: $kept. They are harmless: leave them."
    }

    private open class Guarded(
        private val source: PartitionedSource,
        private val topic: String,
        private val joins: String,
        private val incarnation: suspend () -> String?,
    ) : PartitionedSource by source {
        /** Refuses [topic] when it is another incarnation now than the one its subscriptions joined. */
        protected suspend fun check(topic: String) {
            if (topic != this.topic) return
            val joined = named(incarnation()) ?: return
            val current = named(source.incarnation(topic))
            if (current != joined) {
                throw TopicIncarnationException(topic, joined, current, joins)
            }
        }

        override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> = flow {
            check(topic)
            if (until == null) {
                emitAll(source.read(topic, partition, from, null))
            } else {
                try {
                    emitAll(source.read(topic, partition, from, until))
                } catch (aborted: CancellationException) {
                    if (currentCoroutineContext().isActive) {
                        check(topic)
                    }
                    throw aborted
                }
                check(topic)
            }
        }

        override suspend fun offsets(topic: String, partition: Int): PartitionOffsets {
            check(topic)
            return source.offsets(topic, partition)
        }

        override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> {
            check(topic)
            return source.offsets(topic, partitions)
        }
    }

    /** [Guarded] over a source that bounds the offsets of each partition itself, [bounded], as this one does. */
    private class BoundedGuarded(
        private val bounded: BoundedOffsetsSource,
        source: PartitionedSource,
        topic: String,
        joins: String,
        incarnation: suspend () -> String?,
    ) : Guarded(source, topic, joins, incarnation), BoundedOffsetsSource {
        /**
         * The check comes first and takes its time out of [timeout]: another incarnation fails the whole topic, and a
         * check that leaves no time leaves every partition unanswered.
         */
        override suspend fun offsetsWithin(
            topic: String,
            partitions: Collection<Int>,
            timeout: Duration,
        ): BoundedOffsets {
            val deadline = TimeSource.Monotonic.markNow() + timeout
            check(topic)
            val remaining = deadline - TimeSource.Monotonic.markNow()
            if (!remaining.isPositive()) {
                return BoundedOffsets(emptyMap())
            }
            return bounded.offsetsWithin(topic, partitions, remaining)
        }
    }

    companion object {
        private val logger = KotlinLogging.logger {}

        /** The incarnation of the checkpoints of a source that tells none, or told none then. */
        private const val UNNAMED = ""

        /**
         * [incarnation] as a name, null for none: a source never answers a blank one
         * ([PartitionedSource.incarnation]), and one that did would name the group's checkpoints of no incarnation.
         */
        fun named(incarnation: String?): String? = incarnation?.takeUnless { it.isBlank() }

        /** When a topic's subscriptions join its new incarnation ([TopicIncarnationException.joins]). */
        const val AT_REFRESH = "at the next refresh of the topic's partitions"
    }
}

/**
 * A read of [topic] placed by the subscriptions of its incarnation [joined], when the topic is [current] now (null:
 * it does not exist now). The read places nothing: the subscriptions join the new incarnation [joins], when they next
 * read the topic's partitions for a topic subscription, and a node that starts joins the one it finds.
 */
internal class TopicIncarnationException(
    val topic: String,
    val joined: String,
    val current: String?,
    val joins: String = TopicIncarnations.AT_REFRESH,
) : IllegalStateException(
    if (current == null) {
        "Topic $topic does not exist now; its subscriptions read its incarnation $joined, and wait for it."
    } else {
        "Topic $topic was created again: it is incarnation $current now, and its subscriptions' offsets are of " +
            "$joined. No read is placed until they join $current, $joins."
    },
)

/**
 * The checkpoints a topic's subscriptions keep in their lease [group] under no incarnation ([checkpoints]), while the
 * [topic] is its incarnation [incarnation] now and they keep none under any of its incarnations: saved while the
 * broker told none. Nothing tells whether the topic was created again
 * since, so they are neither read, which would apply another topic's offsets, nor passed over, which would read the
 * topic again from where each subscription starts (its whole history for a saga of another service's stream). None of
 * the topic's subscriptions starts until an operator decides, every node of the service stopped. A node's start
 * refuses every such group at once: this one, then [others] ([refused]). [intake] tells a context's command topic,
 * read by its intake, from a topic its subscriptions read, for the wording.
 */
@InternalWowApi
class UnadoptedCheckpointsException(
    val topic: String,
    val group: LeaseGroup,
    val incarnation: String,
    val checkpoints: List<Checkpoint>,
    val others: List<UnadoptedCheckpointsException> = emptyList(),
    val mixed: Boolean = false,
    val intake: Boolean = false,
) : IllegalStateException() {
    /** Every group refused, each decided on its own: this one first. */
    val refused: List<UnadoptedCheckpointsException> get() = listOf(this) + others

    /** The checkpoint group the stamp moves [checkpoints] to: the one this version reads in [incarnation]. */
    val adopted: CheckpointGroup = CheckpointGroup.of(group, incarnation)

    private val kept: String = "Topic $topic is its incarnation $incarnation, and ${checkpoints.size} checkpoints of " +
        "its subscriptions (${checkpoints.map { it.subscription }.distinct().sorted().joinToString()}) are kept in " +
        "group ${group.display} under no incarnation, " +
        (if (mixed) "with no checkpoint for those partitions under any incarnation of the topic" else "none under any incarnation of the topic") +
        ": the statements for ${if (intake) "an intake" else "a topic"} take service '${group.service}' and " +
        "group '${group.name}', and the stamp's incarnation '$incarnation'."

    /** What is kept, group by group, and why the node does not start on it. */
    val reason: String = (listOf(kept) + others.map { it.kept }).joinToString(" ") + " A broker that told no topic " +
        "id then saved them. Nothing tells whether a topic was created again since, so none of its subscriptions " +
        "starts on them."

    /** The ways out, each an operator's for each group, in the order the Kafka page gives them. */
    val fix: String = "With every node of the service stopped, one of three ways for each group (Kafka, Checkpoints " +
        "of no incarnation, $GUIDE): 1. adopt them, only if the topic was never created again since and every node " +
        "of the service and of the topic's publishers stopped cleanly after the subscriptions caught up (backlog 0, " +
        "parked 0): the stamp moves them to the incarnation named, and each subscription goes on from its own; " +
        "2. read from each subscription's start: delete them with the page's statement, and each subscription " +
        "reads the topic from where it starts: for a saga of another service's stream its beginning, but the end " +
        "of a partition another subscription has a checkpoint of under the topic's id, for an intake (wow.commands) " +
        "the commands the topic retains, and for a ledger-only intake (wow.ledger.commands) the topic's end (check " +
        "the failure ledger afterwards and give again any operator action that is missing); 3. start at the " +
        "end: delete them, and wow.subscriptions.[<context>.<name>].start set to end starts that subscription at the " +
        "topic's end."

    override val message: String = "$reason $fix"

    @InternalWowApi
    companion object {
        private const val GUIDE = "operate/kafka#checkpoints-of-no-incarnation"

        /** One refusal of every group in [refused], in their order. */
        fun of(refused: List<UnadoptedCheckpointsException>): UnadoptedCheckpointsException = refused.first().let {
            UnadoptedCheckpointsException(
                it.topic,
                it.group,
                it.incarnation,
                it.checkpoints,
                refused.drop(1),
                it.mixed,
                it.intake,
            )
        }
    }
}
