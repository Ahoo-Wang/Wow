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

import com.mongodb.MongoException
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.mongo.forEachClosing
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.lastPositionId
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import org.bson.Document
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The reads of a partition's tail ([MongoEventLog.tail]), an adaptive window of up to `tailBatch` sequences at a time
 * across the context's aggregate collections ([collections]), with the partition's counter, as a majority committed
 * them ([TailWindowBudget]).
 */
internal class MongoTailReads(
    private val client: MongoClient,
    private val committedCounters: MongoCollection<Document>,
    private val collections: MongoLogCollections,
    private val sequencer: MongoSequencer,
    private val documents: MongoLogDocuments,
    tailBatch: Int,
    /** The registry as a majority committed it, which [headOf] reads with the counter and the collections' heads. */
    private val committedRegistry: MongoCollection<Document>,
    private val context: String,
    /** The done blocks this log's tails take out of the counter's list: a grace after a read went through them. */
    private val doneBlocks: DoneBlocks = DoneBlocks(),
    /** Whether [client] talks to a mongos: a sharded cluster confirms before stepping over a final seal placeholder. */
    private val mongos: Boolean = false,
    /** Finishes a half-sealed done block that every tail began past (#7650). */
    private val placeholders: MongoLogPlaceholders = MongoLogPlaceholders(sequencer, collections),
    /** The replica set's primary as [client] knows it now ([electedPrimary]); required so no caller forgets the guard. */
    private val primary: () -> ElectedPrimary?,
    /** Per-partition adaptive window sizing and oversized-document alerting (#11613). */
    private val budget: TailWindowBudget = TailWindowBudget(tailBatch, context),
    /** The node's observer, told when a half-sealed done block cannot be sealed ([finishSeal]). */
    private val observer: Observer = Observer.NONE,
    /** Asked before a half-sealed done block is finished whether the log lost an entry in it (#11581). */
    private val lostEntries: MongoLostEntries = MongoLostEntries(collections),
) {
    /** When this log last warned of each collection an open block names that the registry does not list. */
    private val unlistedWarned = ConcurrentHashMap<String, TimeMark>()

    /** When this log last said of each half-sealed done block, and for which cause, that it is not sealed (#7650). */
    private val doneSealRefusedWarned = ConcurrentHashMap<String, TimeMark>()

    /** Bounded `_id`-indexed head reads for [headOf] and [headsOf]. */
    private val heads = MongoLogHeads(committedCounters, collections, committedRegistry, context)

    /** Bounded `mongos` causal confirmation pass for stepping over final seal placeholders (#7619, #11613). */
    private val confirmation = MongoTailConfirmation(documents, budget)

    /**
     * One read of the tail after [last]: the counter of [partition], then each aggregate collection's entries and
     * placeholders of an adaptive window `last + 1 .. end` (up to `tailBatch` sequences wide, [TailWindowBudget]), a
     * `find` each, one after another ([window]). Each collection holds a sequence once, and each `find` hints and
     * sorts ascending by `_id` (the `_id` index order, zero blocking sort), which the mid-window byte-budget trim
     * relies on so stopping a cursor at `cutEnd` never misses an earlier sequence in that collection (#11613).
     *
     * It gives the entries of the final run from `last + 1` (placeholders stepped over), the sequence that run reaches,
     * and that sequence as missing when anything lies past it. Past the window it looks only when the window holds
     * nothing past the run and the counter reserved sequences beyond it ([beyond]): a hole as long as the window, with
     * streams past it, is found whatever the window against a block. Reads again at once when the run reached the
     * window's end, or when the counter's open blocks name a collection this log does not know, or a sequence is
     * missing (a collection created since: the registry is read again).
     *
     * **A seal's placeholder is final only against a counter that knew its block and no longer lists it** (#7597):
     * not while the counter lists a block that holds it, nor while it lies past the counter's own sequence (a counter
     * this read got before the block was reserved, its later finds reading the placeholder). This is the rule's one
     * statement; the log's other parts point here. A seal writes its placeholders, over the whole block, one collection
     * after another ([MongoLogPlaceholders.seal]), so until the last is written the block's node may still insert its
     * stream at a sealed sequence into a collection not sealed yet. What takes a block off the list waits until no
     * write of its node can land in it unread: a seal, once every collection holds every sequence of the block
     * (acknowledged by a majority, or held by one); a tail, once a read went through every sequence of it from before
     * its first ([DoneBlocks]); its own node's next reservation, which takes out only its done blocks, each sequence it
     * gave written. A seal's placeholder not final is not stepped over: the run stops there, as at a missing sequence,
     * and the tail waits, sealing the block itself after the grace, whoever's it is ([MongoMissingSequences]).
     *
     * The counter is this read's first `find`, and the rule needs each collection read after it at a majority snapshot
     * no older than the counter's: a block that counter knew and no longer lists then has every sequence held in every
     * collection read. On a replica set one primary answers every `find`, and its majority snapshots only move on. A
     * new primary may, right after a failover, serve a majority read at an older commit point (#7619): a read during
     * which the primary changed ([primary]) therefore takes no seal's placeholder as final, and the next read decides.
     * On a sharded cluster (`mongos`) the counter and a log collection may live on different shards, each with a commit
     * point of its own: the counter read therefore runs in a causally consistent session to record its operation time,
     * while the window's collection `find`s stay outside the session so normal and idle polls carry no
     * `afterClusterTime` (avoiding cross-shard no-op oplog writes and majority waits on idle log shards). When the run
     * would step over a final seal placeholder that has no entry, a confirming read of the collections runs in the same
     * session (at `afterClusterTime` with majority), so any committed stream a lagging shard missed is delivered
     * instead of stepped over. A closing's placeholder and a fill's are final as they are: their node wrote them for
     * sequences none of its appends can still take. On a replica set, or when no final seal placeholder is stepped
     * over, the check costs no round trip: the counter is this read's own, and the driver knows the primary.
     *
     * With [aggregates] named, the batch holds their entries alone, and the collections of the others are read by
     * position, never by payload (#11619). Every rule above still holds over every collection: a stream not asked for
     * is stepped over as an entry is, and a sequence neither holds is missing, whatever aggregate it is of.
     */
    fun read(partition: Int, last: Long, aggregates: Set<String> = emptySet()): TailBatch {
        val known = collections.known()
        val limits = budget.limitsFor(partition, aggregates)
        val requestedEnd = last + limits.window
        val (found, run, next) = readWindow(partition, last, requestedEnd, limits.cursorBatch, known, aggregates)
        val end = found.end
        budget.record(
            partition = partition,
            entryCount = found.entries.size,
            totalBytes = found.entryBytes,
            maxEntryBytes = found.maxEntryBytes,
            cutByBudget = found.cutByBudget,
            reachedEnd = next > end,
            aggregates = aggregates,
            // A filtered read went through more sequences than it holds entries: its window is sized by those.
            sequencesCovered = if (aggregates.isEmpty()) found.entries.size.toLong() else next - 1 - last,
        )
        val pastRun = pastRun(next, found.entries, found.skipped, found.gaps, found.notFinal)
        val missing = next.takeIf { pastRun || pastWindow(found.counter, next, end, partition, known) }
        val again = again(partition, next, end, found.blocks, known.map { it.name }.toSet(), missing)
        // A listed block wholly at or below the run this read went through is done, whoever's it is. A grace after a
        // read first went through it, its node's next reservation having not come by then, it is taken out of the
        // counter's list if a read went through every sequence of it from before its first: this one, when it began
        // before the block, else one made for the purpose (DoneBlocks). A write only then; none on a poll before.
        doneBlocks.due(partition, found.blocks, through = next - 1) { block ->
            block.from > last || readThrough(partition, block, known)
        }.forEach { sequencer.remove(partition, it) }
        val sealing = missing != null && missing in found.notFinal
        return TailBatch(run, through = next - 1, found.streamThrough(last, next), missing, again, sealing)
    }

    /**
     * Reads the window `last + 1 .. end` and its final run: on a replica set without a session, on a mongos inside a
     * causally consistent session so that stepping over a final seal placeholder with no entry confirms first against
     * the collections at `afterClusterTime` with majority (#7619).
     */
    private fun readWindow(
        partition: Int,
        last: Long,
        end: Long,
        cursorBatch: Int,
        known: List<AggregateCollection>,
        aggregates: Set<String>,
    ): ReadRun {
        if (!mongos) {
            val found = window(partition, last, end, cursorBatch, known, aggregates, session = null)
            val (run, next) = finalRunOf(found, last)
            return ReadRun(found, run, next)
        }
        return client.startSession(CAUSAL_SESSION).use { session ->
            val found = window(partition, last, end, cursorBatch, known, aggregates, session)
            var (run, next) = finalRunOf(found, last)
            if (confirmation.confirm(partition, found, last, next, cursorBatch, known, session, aggregates)) {
                val updated = finalRunOf(found, last)
                run = updated.first
                next = updated.second
            }
            ReadRun(found, run, next)
        }
    }

    /** The final run of [found], read after [last], up to its window's end as it now stands ([finalRun]). */
    private fun finalRunOf(found: TailWindow, last: Long): Pair<List<LogEntry>, Long> =
        finalRun(found.entries, found.gaps, found.skipped, last, windowSize(last, found.end))

    private fun windowSize(last: Long, end: Long): Int =
        (end - last).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

    /**
     * The counter of [partition] (in [session] when given, so a confirming read after it carries `afterClusterTime`),
     * then each of [known]'s entries and placeholders of `last + 1 .. end`, a `find` each ([MongoWindow]) outside the
     * session so idle polls carry no `afterClusterTime`: the placeholders final by [read]'s rule are among its gaps
     * (and the seals' among [TailWindow.finalSealed]), the seals' others apart ([TailWindow.notFinal]). A partition
     * without its counter document is refused, as [headOf] refuses it, before any collection is read. Once each
     * sequence of the window has its entry, no other collection is read; a placeholder does not count, as another
     * collection may hold a stream at a sealed sequence.
     *
     * With [aggregates] named, their collections are read first, whole, and the others after them by position alone:
     * what the first cut or fill, the others are not asked for.
     */
    private fun window(
        partition: Int,
        last: Long,
        end: Long,
        cursorBatch: Int,
        known: List<AggregateCollection>,
        aggregates: Set<String>,
        session: ClientSession? = null,
    ): TailWindow {
        val elected = primary()
        val partitionCounter = checkNotNull(committedCounters.counterOf(partition, session)) {
            "The log of $context has no counter of partition $partition."
        }
        val state = TailWindowState(partition, last, end, cursorBatch)
        val (whole, passed) = known.partition { aggregates.isEmpty() || it.aggregate in aggregates }
        for (collection in whole) {
            if (state.filled) break
            readCollectionWindow(collection, state)
        }
        for (collection in passed) {
            if (state.filled) break
            state.positions.ofPositionOnly(collection).forEachClosing {
                sortPosition(it, state.skipped, state.gaps, state.sealed)
            }
        }
        val finality = resolveSealFinality(partitionCounter, elected, state.sealed, state.gaps)
        return TailWindow(
            counter = partitionCounter,
            blocks = finality.blocks,
            entries = state.entries,
            entrySizes = state.entrySizes,
            skipped = state.skipped,
            gaps = state.gaps,
            notFinal = finality.notFinal,
            finalSealed = finality.finalSealed,
            end = state.end,
            entryBytes = state.windowBytes,
            maxEntryBytes = state.maxEntryBytes,
            cutByBudget = state.cutByBudget,
        )
    }

    /**
     * Reads [collection]'s entries and placeholders within [state]'s current `_id`-ordered window, trimming entries at
     * the high end of the window whenever total retained bytes reach [TailWindowBudget.byteBudget] and closing the
     * cursor as soon as the collection reaches [TailWindowState.end] (#11613). Because [MongoWindow.of] sorts by `_id`
     * ascending, trimming from the highest sequence preserves lower-sequence entries from later collections instead of
     * discarding large earlier-collection entries and refetching them on the next read.
     */
    private fun readCollectionWindow(collection: AggregateCollection, state: TailWindowState) {
        state.positions.of(collection).iterator().use { cursor ->
            while (cursor.hasNext()) {
                val document = cursor.next()
                val sequence = document.getLong(SEQUENCE)
                if (sequence > state.end) {
                    if (state.cutByBudget) break else continue
                }
                when {
                    document.getString(GAP) == GAP_SEALED -> state.sealed += sequence
                    document.containsKey(GAP) ->
                        state.gaps.merge(sequence, document.getLong(GAP_TO) ?: sequence, ::maxOf)
                    else -> {
                        val entry = documents.entryOf(collection.aggregate, document)
                        val bytes = TailWindowBudget.estimatedEntryBytes(entry)
                        budget.checkLargeDocument(
                            collection.name,
                            state.partition,
                            sequence,
                            entry.stream.events.size,
                            bytes,
                        )
                        state.addEntry(sequence, entry, bytes)
                        state.trimToBudget(budget.byteBudget)
                        if (state.cutByBudget && sequence >= state.end) {
                            return
                        }
                    }
                }
            }
        }
    }

    /**
     * Position-only read of `last + 1 .. end` for [readThrough]: projects only `sequence`, `gap`, and `gap_to`
     * ([POSITION_PROJECTION]) with full `batchSize = size` so verifying a done block never decodes large event
     * payloads, takes extra `getMore` batches, or truncates at [TailWindowBudget.byteBudget].
     */
    private fun positionWindow(
        partition: Int,
        last: Long,
        end: Long,
        known: List<AggregateCollection>,
    ): PositionWindow {
        val elected = primary()
        val partitionCounter = checkNotNull(committedCounters.counterOf(partition, session = null)) {
            "The log of $context has no counter of partition $partition."
        }
        val positions = MongoWindow(partition, last, end)
        val streams = HashSet<Long>()
        val gaps = HashMap<Long, Long>()
        val sealed = HashSet<Long>()
        for (collection in known) {
            positions.of(collection).projection(POSITION_PROJECTION).forEachClosing {
                sortPosition(it, streams, gaps, sealed)
            }
            if (streams.size >= positions.size) break
        }
        val finality = resolveSealFinality(partitionCounter, elected, sealed, gaps)
        return PositionWindow(finality.blocks, streams, gaps, finality.notFinal)
    }

    /**
     * Single implementation of #7597 and #7619 seal-placeholder finality shared by [window] and [positionWindow]: a
     * seal placeholder is final only against a counter that knew its block and no longer lists it, and on a replica
     * set only while [primary] remained at [elected] throughout the read.
     */
    private fun resolveSealFinality(
        partitionCounter: Document,
        elected: ElectedPrimary?,
        sealed: Set<Long>,
        gaps: MutableMap<Long, Long>,
    ): SealFinality {
        val blocks = sequencer.openBlocks(partitionCounter)
        val notFinal = if (mongos || (elected != null && elected == primary())) {
            notFinal(sealed, blocks, partitionCounter.getLong(SEQUENCE) ?: 0L)
        } else {
            sealed
        }
        val finalSealed = sealed - notFinal
        finalSealed.forEach { gaps.merge(it, it, ::maxOf) }
        return SealFinality(blocks, notFinal.toMutableSet(), finalSealed)
    }

    /**
     * Whether a read of [block] alone, from before its first sequence, goes through its last: each of its sequences an
     * entry or a final placeholder by [read]'s rule, so that no write of its node can land in it unread. The read a
     * tail makes for the purpose ([DoneBlocks]), once a grace, for a done block its own read did not begin before (the
     * next owner's tail begins inside the block its previous owner closed): one [window], at most the block's
     * sequences in each collection it names. Its counter decides as the tail's does: one that still lists the block
     * keeps the seals' placeholders in it from counting, and after one that no longer lists it the pull is a no-op.
     *
     * When the run stops at a seal's placeholder that is not final because [block] is still listed (#7650), another
     * tail already began sealing [block] (fencing its node) and stopped half done. Finishing the seal across every
     * collection [block] names ensures every sequence is held everywhere before [block] leaves the counter's list,
     * preserving #7606's finality rule while preventing a half-sealed block every tail started past from being re-read
     * once every grace forever.
     */
    private fun readThrough(
        partition: Int,
        block: MongoSequencer.OpenBlock,
        known: List<AggregateCollection>,
    ): Boolean {
        val found = positionWindow(partition, block.from - 1, block.to, known)
        var next = block.from
        while (next <= block.to) {
            next = when {
                next in found.streams -> next + 1
                next in found.gaps -> found.gaps.getValue(next) + 1
                else -> break
            }
        }
        if (next > block.to) {
            return true
        }
        val listed = found.blocks.holding(next)
        if (next !in found.notFinal || listed != block) {
            return false
        }
        return finishSeal(partition, listed)
    }

    /**
     * Finishes a half-sealed [block] across all collections it names (#7650), honoring the registry-listed, `ddl: none`
     * and lost-entry ([lostEntries]) checks of [MongoMissingSequences]. Returns true only when every collection holds
     * every sequence of [block] with majority acknowledgement, so the caller may safely take it off the counter's list.
     */
    private fun finishSeal(partition: Int, block: MongoSequencer.OpenBlock): Boolean {
        if (!block.collections.all(collections::lists)) {
            return false
        }
        val refusal = collections.sealRefusal(block.collections)
        if (refusal != null) {
            if (says("ddl", partition, block)) {
                logger.warn {
                    "Cannot finish half-sealed block ${block.from}..${block.to} of node ${block.node} on partition " +
                        "$partition of $context under ddl none; it stays listed until it can be sealed. $refusal"
                }
            }
            return false
        }
        return try {
            val lost = lostEntries.provenIn(partition, block)
            if (lost && says("lost", partition, block)) {
                logger.error { "Cannot finish a seal begun: ${MongoLostEntries.lossOf(context, partition, block)}" }
            }
            !lost && placeholders.sealCollections(partition, block)
        } catch (failure: MongoException) {
            Fatals.fatalIn(failure)?.let { throw it }
            observer.observed(NodeStepFailed.of(NodeStepFailed.Step.TAIL_SEAL, "$context:$partition", failure))
            logger.warn(failure) {
                "Finishing half-sealed block ${block.from}..${block.to} of node ${block.node} on partition " +
                    "$partition of $context failed; it stays listed until the next grace."
            }
            false
        }
    }

    /** Whether to say now that [block] is not sealed for [cause]: at the first time, then each [UNLISTED_REPEAT]. */
    private fun says(cause: String, partition: Int, block: MongoSequencer.OpenBlock): Boolean {
        val key = "$cause:$partition:${block.node}:${block.from}"
        if (doneSealRefusedWarned[key]?.let { it.elapsedNow() < UNLISTED_REPEAT } == true) return false
        doneSealRefusedWarned[key] = TimeSource.Monotonic.markNow()
        return true
    }

    /**
     * Whether to read again at once: the run reached the window's end ([end]), or the counter's [blocks] name a
     * collection [names] lacks, or a sequence is [missing] (a collection created since: the registry is read again).
     */
    private fun again(
        partition: Int,
        next: Long,
        end: Long,
        blocks: List<MongoSequencer.OpenBlock>,
        names: Set<String>,
        missing: Long?,
    ): Boolean {
        val unknown = blocks.any { block -> block.collections.any { it !in names } }
        return when {
            next > end -> true
            unknown || missing != null -> registryChanged(partition, blocks, names, unknown)
            else -> false
        }
    }

    /**
     * Of [sealed], the sequences of the seals' placeholders read, those not final by [read]'s rule: held by a block of
     * [blocks], or past [reserved], the counter's own sequence.
     */
    private fun notFinal(sealed: Set<Long>, blocks: List<MongoSequencer.OpenBlock>, reserved: Long): Set<Long> =
        sealed.filterTo(HashSet()) { sequence -> blocks.sealing(sequence, reserved) }

    /**
     * Whether anything lies past [next], the run's end: an entry, a stream not asked for ([skipped]) or a final
     * placeholder after it, or a seal's placeholder not final at or after it ([notFinal]), which the tail waits at as a
     * missing sequence, so that it seals the block again.
     */
    private fun pastRun(
        next: Long,
        entries: Map<Long, LogEntry>,
        skipped: Set<Long>,
        gaps: Map<Long, Long>,
        notFinal: Set<Long>,
    ): Boolean = entries.keys.any { it > next } ||
        skipped.any { it > next } ||
        gaps.keys.any { it > next } ||
        notFinal.any { it >= next }

    /**
     * Reads the registry again: whether it lists other collections than [names]. When an open block of [blocks] names
     * a collection [names] lacks ([unknown]), warns of each it still does not list ([unlisted]).
     */
    private fun registryChanged(
        partition: Int,
        blocks: List<MongoSequencer.OpenBlock>,
        names: Set<String>,
        unknown: Boolean,
    ): Boolean {
        val listed = collections.register().mapTo(HashSet()) { it.name }
        if (unknown) unlisted(partition, blocks, listed)
        return listed != names
    }

    /**
     * Warns of each collection an open block of [blocks] names that the registry, read as [listed], does not list, at
     * most once a minute each (#6768): its entries are read by no tail or head but its writer's, which made sure of it
     * since it started. A node of this version records a collection before it reserves a block for it, so such a block
     * is an earlier version's, or the registry lost the record.
     */
    private fun unlisted(partition: Int, blocks: List<MongoSequencer.OpenBlock>, listed: Set<String>) {
        blocks.flatMap { it.collections }.distinct().filter { it !in listed }.forEach { name ->
            if (unlistedWarned[name]?.let { it.elapsedNow() < UNLISTED_REPEAT } == true) return@forEach
            unlistedWarned[name] = TimeSource.Monotonic.markNow()
            logger.warn {
                "An open block of partition $partition of $context names the log collection $name, which the registry " +
                    "${MongoEventLog.REGISTRY} does not list: no node's tail or head reads its entries but its writer's " +
                    "until a node records it, as a node of this version does at its first use of the aggregate type, " +
                    "once the store's account may insert into ${MongoEventLog.REGISTRY} (Operate > MongoDB)."
            }
        }
    }

    /**
     * Whether something lies past the window ending at [end] that its read could not see ([unread]), found by a read
     * past it ([beyond]).
     */
    private fun pastWindow(
        counter: Document,
        next: Long,
        end: Long,
        partition: Int,
        known: List<AggregateCollection>,
    ): Boolean = unread(counter, next, end) && beyond(partition, end, known)

    /**
     * Whether something may lie past the window ending at [end] that its read could not see: the run stopped inside it
     * at [next], and [counter] reserved sequences after it (blocks of some node, in part at least).
     */
    private fun unread(counter: Document, next: Long, end: Long): Boolean =
        next <= end && (counter.getLong(SEQUENCE) ?: 0L) > end

    /**
     * Whether a collection of [known] holds an entry or placeholder of [partition] after the sequence [end]: one
     * document past it, by `_id`, in one collection after another until one holds any, which is all a missing sequence
     * needs (not where it lies).
     */
    private fun beyond(partition: Int, end: Long, known: List<AggregateCollection>): Boolean {
        val past = Filters.and(
            Filters.eq(PARTITION, partition),
            Filters.gt(ID, positionId(partition, end)),
            Filters.lte(ID, lastPositionId(partition)),
        )
        return known.any { collection ->
            collection.committed.find(past).projection(ID_ONLY).hint(ID_HINT).limit(1).first() != null
        }
    }

    /** The head of [partition], delegated to [MongoLogHeads]. */
    fun headOf(partition: Int): Long? = heads.headOf(partition)

    /** The head of each of [partitions], delegated to [MongoLogHeads]. */
    fun headsOf(partitions: Collection<Int>): Map<Int, Long?> = heads.headsOf(partitions)

    internal companion object {
        /** The final run of a read that asked for every aggregate, so skipped no stream. */
        fun finalRun(
            entries: Map<Long, LogEntry>,
            gaps: Map<Long, Long>,
            last: Long,
            limit: Int,
        ): Pair<List<LogEntry>, Long> = finalRun(entries, gaps, emptySet(), last, limit)

        /**
         * The entries of the final run after [last], at most [limit]: each sequence from `last + 1` is an entry of
         * [entries], a stream not asked for ([skipped]) or a placeholder of [gaps] (its first sequence to its last),
         * until one is none of them; and the first sequence the run did not reach.
         */
        fun finalRun(
            entries: Map<Long, LogEntry>,
            gaps: Map<Long, Long>,
            skipped: Set<Long>,
            last: Long,
            limit: Int,
        ): Pair<List<LogEntry>, Long> {
            val run = ArrayList<LogEntry>()
            var next = last + 1
            while (run.size < limit) {
                val entry = entries[next]
                when {
                    entry != null -> run += entry
                    next in skipped -> Unit
                    next in gaps -> next = gaps.getValue(next)
                    else -> break
                }
                next++
            }
            return run to next
        }
    }
}

/**
 * One read of a tail: its [entries], the last sequence of its final run ([through], past placeholders), the first
 * missing sequence with something past it, and whether to read again at once.
 */
internal class TailBatch(
    val entries: List<LogEntry>,
    val through: Long,
    /** The last stream of the run, asked for or not, so never past the partition's head ([TailWindow.streamThrough]). */
    val streamThrough: Long,
    val missing: Long?,
    val again: Boolean,
    /** Whether [missing] is a seal's placeholder not final yet: a seal begun that did not reach every collection. */
    val sealing: Boolean,
)

// The log's category, which the tail's warning on an unlisted collection keeps.
private val logger = KotlinLogging.logger(MongoEventLog::class.java.name)

/** How often a log warns again of one collection an open block names that the registry does not list. */
private val UNLISTED_REPEAT = 1.minutes
