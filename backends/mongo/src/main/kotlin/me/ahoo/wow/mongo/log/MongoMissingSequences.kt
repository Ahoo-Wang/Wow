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

package me.ahoo.wow.mongo.log

import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.STALL_GRACE
import me.ahoo.wow.mongo.mongo
import org.bson.Document
import kotlin.time.TimeSource

/**
 * The sequence one tail of [partition] waits at ([MongoEventLog.tail]): missing while something lies past it, where an
 * append of some node may still land, so the tail never steps over it. One this node never gave out of its current
 * block cannot fill: it is closed at once with the rest of the block ([MongoSequencer.unallocated]). Any other,
 * missing for [STALL_GRACE], is resolved through the counter's open blocks ([MongoSequencer.resolve]), read from
 * [counters] as a majority committed them: this node's own remainder is closed, its own unfilled sequence filled,
 * another node's block sealed, and a seal begun that did not reach every collection finished, whoever's block it is
 * (#7597). No block is sealed in which the log shows that it lost a committed entry ([lostEntries], #11581). One per
 * tail.
 *
 * **What bounds the closes at once.** The grace paced the closes of a partition to one a second; these are not paced,
 * and the tail reads again at once after each. Each closes one block of this node, and is met only when a sequence
 * another node wrote lies past it: this node writes past its current block only once that block is retired. So a
 * partition's closes at once are at most the blocks this node opens that another node's appends land past, no more
 * than those foreign appends, which only a partition that changes hands has. Each costs one range placeholder, and
 * the node's next append there one counter update for a new block, both of which the grace path paid as well, later.
 */
internal class MongoMissingSequences(
    private val context: String,
    private val partition: Int,
    private val sequencer: MongoSequencer,
    private val placeholders: MongoLogPlaceholders,
    private val collections: MongoLogCollections,
    private val counters: MongoCollection<Document>,
    private val dispatcher: CoroutineDispatcher,
    /** Asked before a block is sealed whether the log lost an entry in it. */
    private val lostEntries: MongoLostEntries = MongoLostEntries(collections),
    private val time: TimeSource = TimeSource.Monotonic,
) {
    /** The sequence waited at, [NOWHERE] for none, and since when. */
    private var stalled = NOWHERE
    private var since = time.markNow()

    /** How many graces in a row the sequence waited at has had no open block holding it. */
    private var unheld = 0

    /** How many seals in a row this tail could not write under `ddl: none`, a collection missing or without its keys. */
    private var refusedSeals = 0

    /**
     * How many graces in a row the log has shown that it lost an entry in [lostIn], the block of the sequence waited
     * at, by its node and first sequence ([lost]).
     */
    private var lostGraces = 0
    private var lostIn: Pair<String, Long>? = null

    /**
     * The tail's read found [missing], null for none: closed at once when it is this node's never given out, else
     * resolved once it has been missing for the grace, and sealed whoever's block holds it when it is a seal's
     * placeholder not final yet ([sealing], #7597). True when it was closed at once: the tail reads again unpaced.
     */
    suspend fun met(missing: Long?, sealing: Boolean): Boolean {
        if (missing != null && closedAtOnce(missing)) {
            waitAt(NOWHERE)
            return true
        }
        when {
            missing == null -> waitAt(NOWHERE)
            missing != stalled -> {
                waitAt(missing)
                since = time.markNow()
            }

            since.elapsedNow() >= STALL_GRACE -> {
                dispatcher.mongo { resolve(missing, sealing) }
                since = time.markNow()
            }
        }
        return false
    }

    /** Waits at [sequence] from now, [NOWHERE] for none: what was counted of the one before is forgotten. */
    private fun waitAt(sequence: Long) {
        stalled = sequence
        unheld = 0
        lostGraces = 0
    }

    /** Whether [sequence] was this node's never given out: its block's remainder is then one range placeholder. */
    private suspend fun closedAtOnce(sequence: Long): Boolean {
        val closing = sequencer.unallocated(partition, sequence) ?: return false
        dispatcher.mongo { placeholders.close(closing, deadline = null) }
        return true
    }

    /**
     * Resolves [sequence], missing past the grace while something lies past it, through the counter's open blocks
     * ([MongoSequencer.resolve]). A seal's placeholder not final yet ([sealing]) is a seal begun that did not reach
     * every collection: the block that holds it is sealed, by its own node's tail too, whose lane would wait at a
     * sequence it gave out; the seal is idempotent, and a write of that node still to come meets a taken position.
     */
    private fun resolve(sequence: Long, sealing: Boolean) {
        val counter = counters.find(Filters.eq(ID, partition)).projection(BLOCKS_PROJECTION).first()
        val blocks = sequencer.openBlocks(counter)
        unheld(sequence, blocks)
        val holder = blocks.holding(sequence)
        val resolution = if (sealing && holder != null) {
            MongoSequencer.Resolution.Seal(holder)
        } else {
            sequencer.resolve(partition, sequence, blocks)
        }
        when (resolution) {
            MongoSequencer.Resolution.Wait -> Unit
            is MongoSequencer.Resolution.Close -> placeholders.close(resolution.closing, deadline = null)
            is MongoSequencer.Resolution.Fill ->
                placeholders.fill(
                    collections.named(resolution.collection),
                    partition,
                    sequence,
                    resolution.reason,
                    deadline = null,
                    since = resolution.since,
                )

            is MongoSequencer.Resolution.Seal -> sealListed(sequence, resolution.block)
        }
    }

    /**
     * Seals [block], the whole of it ([MongoLogPlaceholders.seal]), unless it names a collection the registry does not
     * list (#6768): [sequence], the one the tail waits at, is only what its error names. The seal places a placeholder
     * at each of the block's sequences in every collection it names; a tail that does not read one of them would find
     * the placeholder where that collection holds a stream, and step over the stream. So such a block is left: the
     * tail waits at [sequence], and warns of the collection ([MongoTailReads]), until a node records it, as a node of
     * this version does at its first use of the type.
     *
     * Under `ddl: none` neither is a block sealed while a collection it names does not exist or lacks its unique keys
     * (#7545): the seal would create it without them. The tail waits, with an error naming the partition and the
     * collection, at its first grace and then every [UNHELD_REPEAT], until the collection exists with its keys.
     *
     * Nor is a block sealed while the log shows that it lost a committed entry in it ([lost]).
     */
    private fun sealListed(sequence: Long, block: MongoSequencer.OpenBlock) {
        if (!block.collections.all(collections::lists)) return
        val refusal = collections.sealRefusal(block.collections)
        if (refusal == null) {
            refusedSeals = 0
            if (!lost(sequence, block)) placeholders.seal(partition, block)
            return
        }
        if (refusedSeals++ % UNHELD_REPEAT == 0) {
            logger.error {
                "The tail of partition $partition of $context waits at sequence $sequence: the block it seals, node " +
                    "${block.node}'s, names a log collection a seal may not write under ddl none, and every tail of " +
                    "the partition waits until it can. $refusal"
            }
        }
    }

    /**
     * Whether the log lost a committed entry in [block] ([MongoLostEntries.provenIn]), so the tail waits at [sequence]
     * instead of sealing it (#11581). One grace that shows it keeps the block; the next one that does tells the
     * operator: right after a failover one read may be served an older commit point than the read before it. Nothing
     * but a restore brings the entry back, so a loss shown twice is taken as it is and looked for again, and told
     * again, every [UNHELD_REPEAT] graces alone ([looksAt]). A failed look is thrown and counts as no grace.
     */
    private fun lost(sequence: Long, block: MongoSequencer.OpenBlock): Boolean {
        val held = block.node to block.from
        if (held != lostIn) {
            lostIn = held
            lostGraces = 0
        }
        val grace = lostGraces + 1
        val looks = looksAt(grace)
        if (looks && !lostEntries.provenIn(partition, block)) {
            lostGraces = 0
            return false
        }
        lostGraces = grace
        if (looks && grace >= LOST_CONFIRMED) {
            logger.error {
                "The tail of partition $partition of $context waits at sequence $sequence: " +
                    MongoLostEntries.lossOf(context, partition, block)
            }
        }
        return true
    }

    /**
     * Counts the graces [sequence] has had no open block of [blocks] holding it, and warns once it has had none for
     * [UNHELD_WARN] graces, then every [UNHELD_REPEAT]. Nothing resolves such a sequence on its own (e.g. an
     * unregistered log collection holding the stream, or a log entry missing after a damaged or incomplete restore), so
     * the tail warns instead of stalling silently. Nobody writes to the log by hand: a node records an unregistered
     * collection, and a complete backup brings a lost entry back (Operate › MongoDB).
     */
    private fun unheld(sequence: Long, blocks: List<MongoSequencer.OpenBlock>) {
        if (blocks.holding(sequence) != null) {
            unheld = 0
            return
        }
        unheld++
        if (!warnsAt(unheld)) return
        logger.warn {
            "The tail of partition $partition of $context has waited at sequence $sequence, which no open block holds, " +
                "for $unheld graces: no append can land there any more, and a tail never steps over a missing " +
                "sequence. Either a log collection of $context that the registry ${MongoEventLog.REGISTRY} does not " +
                "list holds the stream: a node records it at its first use of the aggregate type, once the store's " +
                "account may insert into ${MongoEventLog.REGISTRY}. Or the log has lost the entry, as an incomplete " +
                "restore does: stop every node and restore a complete backup. Write nothing into the log by hand " +
                "(Operate > MongoDB)."
        }
    }

    internal companion object {
        /** Projection for [resolve]: the counter's open blocks alone, without `_id` or the sequence. */
        private val BLOCKS_PROJECTION =
            Projections.fields(Projections.include(MongoSequencer.BLOCKS), Projections.excludeId())

        /** The graces without a holder after which the tail warns: ten, about ten seconds. */
        const val UNHELD_WARN = 10

        /** The graces without a holder after which it warns again: sixty, about a minute. */
        const val UNHELD_REPEAT = 60

        /** The graces in a row that show a lost entry after which the tail tells of it. */
        const val LOST_CONFIRMED = 2

        /** No sequence waited at: a partition's first is 1. */
        private const val NOWHERE = 0L

        /**
         * Whether a tail looks for the lost entry at the [grace]-th grace in a row it keeps a block for it: at each
         * until it is confirmed ([LOST_CONFIRMED]), then each [UNHELD_REPEAT]-th after.
         */
        fun looksAt(grace: Int): Boolean =
            grace <= LOST_CONFIRMED || (grace - LOST_CONFIRMED) % UNHELD_REPEAT == 0

        /** Whether a tail warns at its [graces]-th grace without a holder: the [UNHELD_WARN]-th, then each [UNHELD_REPEAT]-th. */
        fun warnsAt(graces: Int): Boolean = graces == UNHELD_WARN || graces % UNHELD_REPEAT == 0
    }
}

// The log's category, which the tail's lines keep.
private val logger = KotlinLogging.logger(MongoEventLog::class.java.name)
