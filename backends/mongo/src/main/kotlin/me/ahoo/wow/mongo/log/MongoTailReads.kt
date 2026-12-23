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

import com.mongodb.ClientSessionOptions
import com.mongodb.MongoException
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Field
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.mongo.forEachClosing
import me.ahoo.wow.mongo.hasMoreThan
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.BRANCH
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.CONTEXT
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.lastPositionId
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.LogEntry
import org.bson.Document
import org.bson.conversions.Bson
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The reads of a partition's tail ([MongoEventLog.tail]), a window of [tailBatch] sequences at a time across the
 * context's aggregate collections ([collections]), with the partition's counter, as a majority committed them.
 */
internal class MongoTailReads(
    private val client: MongoClient,
    private val committedCounters: MongoCollection<Document>,
    private val collections: MongoLogCollections,
    private val sequencer: MongoSequencer,
    private val documents: MongoLogDocuments,
    private val tailBatch: Int,
    /** The registry as a majority committed it, which [headOf] reads with the counter and the collections' heads. */
    private val committedRegistry: MongoCollection<Document>,
    private val context: String,
    /** The done blocks this log's tails take out of the counter's list: a grace after a read went through them. */
    private val doneBlocks: DoneBlocks = DoneBlocks(),
    /** Whether [client] talks to a mongos: a sharded cluster confirms before stepping over a final seal placeholder. */
    private val mongos: Boolean = false,
    /** Finishes a half-sealed done block that every tail began past (#7650). */
    private val placeholders: MongoLogPlaceholders = MongoLogPlaceholders(sequencer, collections),
    /** Maximum `$unionWith` branches per aggregation, keeping every pipeline below MongoDB's 1,000-stage limit (#8872). */
    private val maxUnions: Int = UNIONS,
    /** How long an empty `(collection, partition)` `distinct` result is cached while its counter sequence is unchanged. */
    private val inactiveCacheTtl: Duration = DEFAULT_INACTIVE_CACHE_TTL,
    /** Monotonic time source for [recentlyInactive]; replaceable in unit tests. */
    private val time: TimeSource = TimeSource.Monotonic,
) {
    init {
        require(maxUnions >= 1) { "At least one union per batch is required." }
    }

    /** When this log last warned of each collection an open block names that the registry does not list. */
    private val unlistedWarned = ConcurrentHashMap<String, TimeMark>()

    /** When this log last warned that a half-sealed done block could not be sealed under `ddl: none` (#7650). */
    private val doneSealRefusedWarned = ConcurrentHashMap<String, TimeMark>()

    /**
     * Partitions already proven to hold at least one committed stream (`version >= 1`) per collection name. Because an
     * event log is append-only, once a `(collection, partition)` becomes active it stays active forever and never
     * needs another `ReadConcern.MAJORITY` `distinct("partition")` probe.
     */
    private val knownActive = ConcurrentHashMap<String, MutableSet<Int>>()

    /**
     * Recently observed empty `(collection, partition)` checks keyed by `(collectionName, partition)`: valid only
     * while the partition counter's reserved sequence is unchanged and within [inactiveCacheTtl].
     */
    private val recentlyInactive = ConcurrentHashMap<Pair<String, Int>, InactiveCheck>()

    /** In-flight single-flight coalescing of concurrent [headsOf] calls for identical sorted partition sets. */
    private val inFlightHeads = ConcurrentHashMap<List<Int>, CompletableFuture<Map<Int, Long?>>>()

    /** Records that [collectionName] now holds a committed stream in [partition], skipping future `distinct` probes. */
    fun markActive(collectionName: String, partition: Int) {
        knownActive.computeIfAbsent(collectionName) { ConcurrentHashMap.newKeySet() }.add(partition)
        recentlyInactive.remove(collectionName to partition)
    }

    private class InactiveCheck(val counterSequence: Long, val at: TimeMark)

    /**
     * One read of the tail after [last]: the counter of [partition], then each aggregate collection's entries and
     * placeholders of the window `last + 1 .. last + tailBatch`, in one aggregation over the counters ([window]). Each
     * collection holds a sequence once, so a window is at most [tailBatch] documents a collection (a sealed block
     * leaves its placeholders in each collection it listed), and no branch needs a sort or a limit: the read orders by
     * sequence.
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
     * this read got before the block was reserved, its later branches reading the placeholder). This is the rule's one
     * statement; the log's other parts point here. A seal writes its placeholders, over the whole block, one collection
     * after another ([MongoLogPlaceholders.seal]), so until the last is written the block's node may still insert its
     * stream at a sealed sequence into a collection not sealed yet. What takes a block off the list waits until no
     * write of its node can land in it unread: a seal, once every collection holds every sequence of the block
     * (acknowledged by a majority, or held by one); a tail, once a read went through every sequence of it from before
     * its first ([DoneBlocks]); its own node's next reservation, which takes out only its done blocks, each sequence it
     * gave written. A seal's placeholder not final is not stepped over: the run stops there, as at a missing sequence,
     * and the tail waits, sealing the block itself after the grace, whoever's it is ([MongoMissingSequences]). The
     * counter is this aggregation's first stage, and on a replica set each `$unionWith` branch is read after it at a
     * majority snapshot no older than the counter's, so a block that counter knew and no longer lists has every
     * sequence held in every collection a branch reads. On a sharded cluster (`mongos`) the counter and a log
     * collection may live on different shards, and right after a log shard's failover its new primary may serve a
     * majority read at an older commit point than the counter's shard (#7619): the main read therefore runs in a
     * causally consistent session, and when the run would step over a final seal placeholder that has no entry, a
     * single confirming read of the collections runs in the same session (at `afterClusterTime` with majority) so any
     * committed stream that shard missed is delivered instead of stepped over. A closing's placeholder and a fill's are
     * final as they are: their node wrote them for sequences none of its appends can still take. On a replica set, or
     * when no final seal placeholder is stepped over, the check costs no round trip: the counter is this read's own.
     */
    fun read(partition: Int, last: Long): TailBatch {
        val known = collections.known()
        val end = last + tailBatch
        val (found, run, next) = readWindow(partition, last, end, known)
        val pastRun = pastRun(next, found.entries, found.gaps, found.notFinal)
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
        return TailBatch(run, through = next - 1, missing, again, sealing)
    }

    /**
     * Reads the window `last + 1 .. end` and its final run: on a replica set in one aggregation, on a mongos inside a
     * causally consistent session so that stepping over a final seal placeholder with no entry confirms first against
     * the collections at `afterClusterTime` with majority (#7619).
     */
    private fun readWindow(
        partition: Int,
        last: Long,
        end: Long,
        known: List<AggregateCollection>,
    ): ReadRun {
        if (!mongos) {
            val found = window(partition, last, end, known, session = null)
            val (run, next) = finalRun(found.entries, found.gaps, last, tailBatch)
            return ReadRun(found, run, next)
        }
        return client.startSession(CAUSAL_SESSION).use { session ->
            val found = window(partition, last, end, known, session)
            var (run, next) = finalRun(found.entries, found.gaps, last, tailBatch)
            val unconfirmed = unconfirmedSealed(found, last, next)
            if (unconfirmed.isNotEmpty()) {
                val recovered = confirm(partition, unconfirmed, known, session)
                if (recovered.isNotEmpty()) {
                    found.entries.putAll(recovered)
                    val updated = finalRun(found.entries, found.gaps, last, tailBatch)
                    run = updated.first
                    next = updated.second
                }
            }
            ReadRun(found, run, next)
        }
    }

    /**
     * The sequences of final seal placeholders that this run (`last + 1 until next`) would step over without an entry.
     */
    private fun unconfirmedSealed(found: Window, last: Long, next: Long): List<Long> =
        if (found.finalSealed.isEmpty()) {
            emptyList()
        } else {
            found.finalSealed.filter { it in (last + 1) until next && it !in found.entries }
        }

    /**
     * One majority read of [known] in [session], causally after the main read (`afterClusterTime`), for streams at
     * [sequences] alone: a stream a lagging shard missed in [window] is returned here and delivered instead of stepped
     * over (#7619).
     */
    private fun confirm(
        partition: Int,
        sequences: List<Long>,
        known: List<AggregateCollection>,
        session: ClientSession,
    ): Map<Long, LogEntry> {
        if (known.isEmpty()) return emptyMap()
        val filter = confirmFilter(partition, sequences)
        val entries = HashMap<Long, LogEntry>()
        var baseIndex = 0
        for (batch in known.chunked(maxUnions)) {
            aggregateCollectionBatch(batch, baseIndex, session) { index, _ ->
                listOf(Aggregates.match(filter), Aggregates.addFields(Field(BRANCH, index)))
            }.forEachClosing { document ->
                val branch = document.getInteger(BRANCH)
                entries[document.getLong(SEQUENCE)] = documents.entryOf(known[branch].aggregate, document)
            }
            baseIndex += batch.size
        }
        return entries
    }

    /**
     * Filter matching only committed streams (`version` present) at [sequences] of [partition]: one `_id` range when
     * [sequences] are contiguous (a sealed block's remainder), or `$in` otherwise so entries between them are not
     * transferred again.
     */
    private fun confirmFilter(partition: Int, sequences: List<Long>): Bson {
        val min = sequences.min()
        val max = sequences.max()
        val positions = if (sequences.size.toLong() == max - min + 1) {
            Filters.and(
                Filters.gte(ID, positionId(partition, min)),
                Filters.lte(ID, positionId(partition, max)),
            )
        } else {
            Filters.`in`(ID, sequences.map { positionId(partition, it) })
        }
        return Filters.and(
            Filters.eq(PARTITION, partition),
            positions,
            Filters.exists(VERSION),
        )
    }

    /**
     * The counter of [partition], then each of [known]'s entries and placeholders of `last + 1 .. end`, in one
     * aggregation over the counters (within [session] when given): the placeholders final by [read]'s rule are among
     * its gaps (and the seals' among [Window.finalSealed]), the seals' others apart ([Window.notFinal]). A partition
     * without its counter document is refused, as [headOf] refuses it.
     */
    private fun window(
        partition: Int,
        last: Long,
        end: Long,
        known: List<AggregateCollection>,
        session: ClientSession? = null,
    ): Window {
        val range = Filters.and(
            Filters.eq(PARTITION, partition),
            Filters.gt(ID, positionId(partition, last)),
            Filters.lte(ID, positionId(partition, end)),
        )
        val entries = HashMap<Long, LogEntry>()
        val gaps = HashMap<Long, Long>()
        val sealed = HashSet<Long>()
        var counter: Document? = null
        var baseIndex = 0
        for ((batchIndex, batch) in collectionBatches(known, maxUnions).withIndex()) {
            val cursor = if (batchIndex == 0) {
                val pipeline = listOf(
                    Aggregates.match(Filters.eq(ID, partition)),
                    Aggregates.project(
                        Projections.fields(Projections.excludeId(), Projections.include(MongoSequencer.BLOCKS, SEQUENCE)),
                    ),
                ) + batch.withIndex().map { (offset, collection) ->
                    Aggregates.unionWith(
                        collection.name,
                        listOf(Aggregates.match(range), Aggregates.addFields(Field(BRANCH, offset))),
                    )
                }
                session?.let { committedCounters.aggregate(it, pipeline) } ?: committedCounters.aggregate(pipeline)
            } else {
                aggregateCollectionBatch(batch, baseIndex, session) { index, _ ->
                    listOf(Aggregates.match(range), Aggregates.addFields(Field(BRANCH, index)))
                }
            }
            cursor.forEachClosing { document ->
                val branch = document.getInteger(BRANCH)
                val sequence = document.getLong(SEQUENCE)
                when {
                    branch == null -> counter = document
                    document.getString(GAP) == GAP_SEALED -> sealed += sequence
                    document.containsKey(GAP) -> gaps.merge(sequence, document.getLong(GAP_TO) ?: sequence, ::maxOf)
                    else -> entries[sequence] = documents.entryOf(known[branch].aggregate, document)
                }
            }
            baseIndex += batch.size
        }
        val partitionCounter = checkNotNull(counter) { "The log of $context has no counter of partition $partition." }
        val blocks = sequencer.openBlocks(partitionCounter)
        val notFinal = notFinal(sealed, blocks, partitionCounter.getLong(SEQUENCE) ?: 0L)
        val finalSealed = sealed - notFinal
        finalSealed.forEach { gaps.merge(it, it, ::maxOf) }
        return Window(partitionCounter, blocks, entries, gaps, notFinal, finalSealed)
    }

    /**
     * Whether a read of [block] alone, from before its first sequence, goes through its last: each of its sequences an
     * entry or a final placeholder by [read]'s rule, so that no write of its node can land in it unread. The read a
     * tail makes for the purpose ([DoneBlocks]), once a grace, for a done block its own read did not begin before (the
     * next owner's tail begins inside the block its previous owner closed): one aggregation, at most the block's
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
        val before = block.from - 1
        val found = window(partition, before, block.to, known)
        val (_, next) = finalRun(found.entries, found.gaps, before, (block.to - before).toInt())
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
     * Finishes a half-sealed [block] across all collections it names (#7650), honoring the registry-listed and
     * `ddl: none` safety checks of [MongoMissingSequences]. Returns true only when every collection holds every
     * sequence of [block] with majority acknowledgement, so the caller may safely take [block] off the counter's list.
     */
    private fun finishSeal(partition: Int, block: MongoSequencer.OpenBlock): Boolean {
        if (!block.collections.all(collections::lists)) {
            return false
        }
        val refusal = collections.sealRefusal(block.collections)
        if (refusal != null) {
            val key = "$partition:${block.node}:${block.from}"
            if (doneSealRefusedWarned[key]?.let { it.elapsedNow() < UNLISTED_REPEAT } != true) {
                doneSealRefusedWarned[key] = TimeSource.Monotonic.markNow()
                logger.warn {
                    "Cannot finish half-sealed block ${block.from}..${block.to} of node ${block.node} on partition " +
                        "$partition of $context under ddl none; it stays listed until it can be sealed. $refusal"
                }
            }
            return false
        }
        return try {
            placeholders.sealCollections(partition, block)
        } catch (failure: MongoException) {
            logger.warn(failure) {
                "Finishing half-sealed block ${block.from}..${block.to} of node ${block.node} on partition " +
                    "$partition of $context failed; it stays listed until the next grace."
            }
            false
        }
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
     * Whether anything lies past [next], the run's end: an entry or a final placeholder after it, or a seal's
     * placeholder not final at or after it ([notFinal]), which the tail waits at as a missing sequence, so that it seals
     * the block again.
     */
    private fun pastRun(
        next: Long,
        entries: Map<Long, LogEntry>,
        gaps: Map<Long, Long>,
        notFinal: Set<Long>,
    ): Boolean = entries.keys.any { it > next } || gaps.keys.any { it > next } || notFinal.any { it >= next }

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
     * Whether a collection of [known] holds an entry or placeholder of [partition] after the sequence [end], in one
     * aggregation over the counters: the first document past it in each, by `_id`, which is all a missing sequence
     * needs (not where it lies).
     */
    private fun beyond(partition: Int, end: Long, known: List<AggregateCollection>): Boolean {
        if (known.isEmpty()) return false
        val past = listOf(
            Aggregates.match(
                Filters.and(
                    Filters.eq(PARTITION, partition),
                    Filters.gt(ID, positionId(partition, end)),
                    Filters.lte(ID, lastPositionId(partition)),
                ),
            ),
            Aggregates.limit(1),
            Aggregates.project(Projections.include(ID)),
        )
        val prefix = listOf(Aggregates.match(Filters.eq(ID, partition)), Aggregates.project(Projections.include(ID)))
        // The counter, then whatever lies past the window, batched to stay below the 1,000-stage limit (#8872).
        return known.chunked(maxUnions).any { batch ->
            val pipeline = prefix + batch.map { Aggregates.unionWith(it.name, past) }
            committedCounters.aggregate(pipeline).hasMoreThan(1)
        }
    }

    /** The head of [partition], delegated to [headsOf] so single- and multi-partition reads share the same path. */
    fun headOf(partition: Int): Long? = headsOf(listOf(partition))[partition]

    /**
     * The head of each of [partitions] (#9550, #9591):
     * 1. Reads the partition counters first (`_id`, `sequence`) and refuses any partition without its counter.
     *    Partitions with `sequence <= 0` have head `null` immediately without touching the registry or any log
     *    collection.
     * 2. Reads the context's committed registry once to discover collections registered by another node before
     *    querying aggregate collections.
     * 3. Uses a covered `DISTINCT_SCAN` on each collection's partial `version_key` index (`version >= 1`) to skip
     *    collections and partitions with no committed streams (even when packed with seal placeholders).
     * 4. Step A (exact reserved-ID batch point lookup): for each active collection, batch-probes the exact reserved
     *    `_id` (`positionId(p, reserved[p])`) of unresolved partitions with `reserved[p] > 0`, carrying `partition` for
     *    shard targeting and hinting `_id` (zero `$unionWith`, zero `$mergeCursors`, zero `SORT`). Every partition
     *    matched at its exact reserved ceiling is immediately resolved and skipped by all later collections.
     * 5. Step B (single-partition fallback): only for partitions not resolved by Step A (open/uncommitted tail,
     *    trailing gap/seal, or a counter missing `sequence`), probes each active collection with a shard-targeted
     *    (`partition: p`), `_id`-hinted descending `find` over `(max(head, reserved - BLOCK), reserved]`, falling back
     *    below `reserved - BLOCK` only when the entire trailing block holds no committed stream.
     */
    fun headsOf(partitions: Collection<Int>): Map<Int, Long?> {
        val uniquePartitions = partitions.distinct()
        if (uniquePartitions.isEmpty()) {
            return emptyMap()
        }
        val key = uniquePartitions.sorted()
        while (true) {
            val existing = inFlightHeads[key]
            if (existing != null) {
                val result = awaitHeads(existing)
                return partitions.associateWithTo(LinkedHashMap<Int, Long?>(uniquePartitions.size)) { result[it] }
            }
            val flight = CompletableFuture<Map<Int, Long?>>()
            if (inFlightHeads.putIfAbsent(key, flight) != null) {
                continue
            }
            @Suppress("TooGenericExceptionCaught") // Every failure completes the shared flight before rethrowing.
            return try {
                val computed = computeHeads(uniquePartitions, partitions)
                flight.complete(computed)
                computed
            } catch (failure: Throwable) {
                flight.completeExceptionally(failure)
                throw failure
            } finally {
                inFlightHeads.remove(key, flight)
            }
        }
    }

    private fun awaitHeads(flight: CompletableFuture<Map<Int, Long?>>): Map<Int, Long?> = try {
        flight.get()
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    }

    private fun computeHeads(uniquePartitions: List<Int>, requested: Collection<Int>): Map<Int, Long?> {
        val counters = readCounters(uniquePartitions)
        val missing = uniquePartitions.filter { it !in counters }
        check(missing.isEmpty()) { "The log of $context has no counter of partition ${missing.min()}." }

        val heads = requested.associateWithTo(LinkedHashMap<Int, Long?>()) { null }
        val nonEmpty = LinkedHashMap<Int, Long?>()
        for (partition in uniquePartitions) {
            val reserved = counters[partition]
            if (reserved == null || reserved > 0L) {
                nonEmpty[partition] = reserved
            }
        }
        if (nonEmpty.isEmpty()) {
            return heads
        }
        val known = knownCollections()
        if (known.isEmpty()) {
            return heads
        }
        val activeByCollection = activePartitionsByCollection(known, nonEmpty)
        if (activeByCollection.isEmpty()) {
            return heads
        }

        probeExactReserved(activeByCollection, nonEmpty, heads)
        probeCollections(activeByCollection, nonEmpty, heads, tailWindowOnly = true)
        probeFallbackBelowTailWindow(activeByCollection, nonEmpty, heads)
        return heads
    }

    /** Reads `_id` and `sequence` for [uniquePartitions] from the committed counters collection. */
    private fun readCounters(uniquePartitions: List<Int>): Map<Int, Long?> {
        val filter = if (uniquePartitions.size == 1) {
            Filters.eq(ID, uniquePartitions.single())
        } else {
            Filters.`in`(ID, uniquePartitions)
        }
        val counters = HashMap<Int, Long?>(uniquePartitions.size)
        for (document in committedCounters.find(filter).projection(COUNTER_HEAD_PROJECTION)) {
            counters[document.getInteger(ID)] = document.getLong(SEQUENCE)
        }
        return counters
    }

    /**
     * Returns this log's known aggregate collections after checking the committed registry for any collection another
     * node registered since the last read, re-reading the registry once when an unknown collection appears.
     */
    private fun knownCollections(): List<AggregateCollection> {
        val known = collections.known()
        val names = known.mapTo(HashSet()) { it.name }
        var unknown = false
        for (document in committedRegistry.find(Filters.eq(CONTEXT, context)).projection(ID_ONLY)) {
            val id = document.getString(ID)
            if (id != null && id !in names) {
                unknown = true
                break
            }
        }
        if (!unknown) {
            return known
        }
        val found = collections.register().mapTo(HashSet()) { it.name } - names
        if (found.isEmpty()) {
            return known
        }
        logger.info { "The log of $context found the collections $found, registered by another node; it reads them now." }
        return collections.known()
    }

    /**
     * For each collection in [known], returns the subset of [nonEmpty] partitions holding at least one committed stream
     * (`version >= 1`). Partitions already proven active in [knownActive] are returned immediately without a MongoDB
     * `distinct` call; remaining partitions recently proven empty at the exact same counter sequence (within
     * [inactiveCacheTtl]) are skipped; only unknown or changed partitions execute a covered `DISTINCT_SCAN` on
     * `version_key`.
     */
    private fun activePartitionsByCollection(
        known: List<AggregateCollection>,
        nonEmpty: Map<Int, Long?>,
    ): List<Pair<AggregateCollection, List<Int>>> {
        val candidates = nonEmpty.keys
        return buildList {
            for (collection in known) {
                val activeSet = knownActive[collection.name]
                val resolved = ArrayList<Int>()
                val toQuery = ArrayList<Int>()
                for (partition in candidates) {
                    if (activeSet != null && partition in activeSet) {
                        resolved += partition
                    } else if (!isRecentlyInactive(collection.name, partition, nonEmpty[partition])) {
                        toQuery += partition
                    }
                }
                if (toQuery.isNotEmpty()) {
                    val found = queryActivePartitions(collection, toQuery)
                    if (found.isNotEmpty()) {
                        val set = knownActive.computeIfAbsent(collection.name) { ConcurrentHashMap.newKeySet() }
                        found.forEach { partition ->
                            set.add(partition)
                            recentlyInactive.remove(collection.name to partition)
                            resolved += partition
                        }
                    }
                    val now = time.markNow()
                    toQuery.forEach { partition ->
                        if (partition !in found) {
                            val seq = nonEmpty[partition]
                            if (seq != null && inactiveCacheTtl.isPositive()) {
                                recentlyInactive[collection.name to partition] = InactiveCheck(seq, now)
                            }
                        }
                    }
                }
                if (resolved.isNotEmpty()) {
                    add(collection to resolved)
                }
            }
        }
    }

    private fun isRecentlyInactive(collectionName: String, partition: Int, counterSequence: Long?): Boolean {
        if (counterSequence == null || !inactiveCacheTtl.isPositive()) {
            return false
        }
        val key = collectionName to partition
        val cached = recentlyInactive[key] ?: return false
        if (cached.counterSequence != counterSequence || cached.at.elapsedNow() >= inactiveCacheTtl) {
            recentlyInactive.remove(key, cached)
            return false
        }
        return true
    }

    private fun queryActivePartitions(collection: AggregateCollection, toQuery: List<Int>): Set<Int> {
        val partitionFilter = if (toQuery.size == 1) {
            Filters.eq(PARTITION, toQuery.single())
        } else {
            Filters.`in`(PARTITION, toQuery)
        }
        val filter = Filters.and(partitionFilter, Filters.gte(VERSION, 1))
        val target = toQuery.toHashSet()
        return collection.committed.distinct(PARTITION, filter, Int::class.javaObjectType)
            .filterTo(LinkedHashSet()) { it in target }
    }

    /**
     * Step A: for each active collection, batch-probes the exact reserved `_id` (`positionId(p, reserved[p])`) of
     * unresolved partitions with a known `reserved[p] > 0`, carrying `partition` for shard targeting and hinting `_id`
     * so MongoDB answers with primary-key index lookups (zero `$unionWith`, zero `$mergeCursors`, zero `SORT`).
     */
    private fun probeExactReserved(
        activeByCollection: List<Pair<AggregateCollection, List<Int>>>,
        reservedByPartition: Map<Int, Long?>,
        heads: MutableMap<Int, Long?>,
    ) {
        for ((collection, activePartitions) in activeByCollection) {
            val exactTargets = buildExactTargets(activePartitions, reservedByPartition, heads)
            if (exactTargets.isEmpty()) {
                continue
            }
            val matched = collection.committed.find(exactProbeFilter(exactTargets))
                .projection(PARTITION_AND_SEQUENCE)
                .hint(ID_HINT)
            for (document in matched) {
                val partition = document.getInteger(PARTITION)
                val sequence = document.getLong(SEQUENCE)
                heads[partition] = sequence
            }
        }
    }

    private fun buildExactTargets(
        activePartitions: List<Int>,
        reservedByPartition: Map<Int, Long?>,
        heads: Map<Int, Long?>,
    ): List<Pair<Int, Long>> = buildList(activePartitions.size) {
        for (partition in activePartitions) {
            val reserved = reservedByPartition[partition] ?: continue
            if (heads[partition] != null) {
                continue
            }
            add(partition to reserved)
        }
    }

    private fun exactProbeFilter(targets: List<Pair<Int, Long>>): Bson = if (targets.size == 1) {
        val (partition, sequence) = targets.single()
        Filters.and(
            Filters.eq(PARTITION, partition),
            Filters.eq(ID, positionId(partition, sequence)),
            Filters.exists(VERSION),
        )
    } else {
        Filters.and(
            Filters.`in`(PARTITION, targets.map { it.first }),
            Filters.`in`(ID, targets.map { (partition, sequence) -> positionId(partition, sequence) }),
            Filters.exists(VERSION),
        )
    }

    /**
     * Step B: probes each collection in [activeByCollection] for the highest committed stream per unresolved partition
     * up to [upperByPartition], advancing each partition's lower bound as higher sequences are discovered.
     */
    private fun probeCollections(
        activeByCollection: List<Pair<AggregateCollection, List<Int>>>,
        upperByPartition: Map<Int, Long?>,
        heads: MutableMap<Int, Long?>,
        tailWindowOnly: Boolean,
    ) {
        for ((collection, activePartitions) in activeByCollection) {
            val targets = buildTargets(activePartitions, upperByPartition, heads, tailWindowOnly)
            maxInCollection(collection, targets, heads)
        }
    }

    /** Fallback scan below `reserved - BLOCK` for partitions whose entire trailing block held no committed stream. */
    private fun probeFallbackBelowTailWindow(
        activeByCollection: List<Pair<AggregateCollection, List<Int>>>,
        nonEmpty: Map<Int, Long?>,
        heads: MutableMap<Int, Long?>,
    ) {
        val fallback = LinkedHashMap<Int, Long?>()
        for ((partition, reserved) in nonEmpty) {
            if (heads[partition] == null && reserved != null && reserved > MongoEventLog.BLOCK) {
                fallback[partition] = reserved - MongoEventLog.BLOCK
            }
        }
        if (fallback.isEmpty()) {
            return
        }
        val fallbackActive = activeByCollection.mapNotNull { (collection, activePartitions) ->
            val needed = activePartitions.filter { it in fallback }
            if (needed.isEmpty()) null else collection to needed
        }
        probeCollections(fallbackActive, fallback, heads, tailWindowOnly = false)
    }

    private fun buildTargets(
        activePartitions: List<Int>,
        upperByPartition: Map<Int, Long?>,
        heads: Map<Int, Long?>,
        tailWindowOnly: Boolean,
    ): List<PartitionWindow> = buildList(activePartitions.size) {
        for (partition in activePartitions) {
            val upper = upperByPartition[partition]
            val current = heads[partition]
            if (upper != null && current != null && current >= upper) {
                continue
            }
            val windowFloor = if (tailWindowOnly && upper != null) {
                (upper - MongoEventLog.BLOCK).coerceAtLeast(0L)
            } else {
                0L
            }
            val lowerExclusive = maxOf(current ?: 0L, windowFloor).takeIf { it > 0L }
            add(PartitionWindow(partition, lowerExclusive, upper))
        }
    }

    /**
     * Reads the highest committed stream of each window in [targets] from [collection]: one shard-targeted
     * (`partition`), `_id`-hinted descending `find` per unresolved partition (zero `$unionWith`, zero `$mergeCursors`,
     * zero `SORT`).
     */
    private fun maxInCollection(
        collection: AggregateCollection,
        targets: List<PartitionWindow>,
        heads: MutableMap<Int, Long?>,
    ) {
        for (target in targets) {
            val found = collection.committed.find(target.filter())
                .sort(Sorts.descending(ID))
                .limit(1)
                .projection(SEQUENCE_ONLY)
                .hint(ID_HINT)
                .first()
            if (found != null) {
                val sequence = found.getLong(SEQUENCE)
                heads[target.partition] = maxOf(heads[target.partition] ?: sequence, sequence)
            }
        }
    }

    internal companion object {
        /**
         * The entries of the final run after [last], at most [limit]: each sequence from `last + 1` is an entry of
         * [entries] or a placeholder of [gaps] (its first sequence to its last), until one is neither; and the first
         * sequence the run did not reach.
         */
        fun finalRun(
            entries: Map<Long, LogEntry>,
            gaps: Map<Long, Long>,
            last: Long,
            limit: Int,
        ): Pair<List<LogEntry>, Long> {
            val run = ArrayList<LogEntry>()
            var next = last + 1
            while (run.size < limit) {
                val entry = entries[next]
                when {
                    entry != null -> run += entry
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
 * What one aggregation of a tail's window read ([MongoTailReads.read]): the partition's [counter] and the [blocks] it
 * lists, the [entries], the final placeholders' [gaps] (each one's first sequence to its last), the seals'
 * placeholders not final yet ([notFinal]), and the seals' final placeholders ([finalSealed]).
 */
private class Window(
    val counter: Document,
    val blocks: List<MongoSequencer.OpenBlock>,
    val entries: MutableMap<Long, LogEntry>,
    val gaps: Map<Long, Long>,
    val notFinal: Set<Long>,
    val finalSealed: Set<Long>,
)

/** A window read together with its final [run] and the first sequence [next] it did not reach. */
private data class ReadRun(val found: Window, val run: List<LogEntry>, val next: Long)

/**
 * One read of a tail: its [entries], the last sequence of its final run ([through], past placeholders), the first
 * missing sequence with something past it, and whether to read again at once.
 */
internal class TailBatch(
    val entries: List<LogEntry>,
    val through: Long,
    val missing: Long?,
    val again: Boolean,
    /** Whether [missing] is a seal's placeholder not final yet: a seal begun that did not reach every collection. */
    val sealing: Boolean,
)

/** A partition's `_id` sequence window for [MongoTailReads.headsOf]: `(lowerExclusive, upperInclusive]`. */
private data class PartitionWindow(
    val partition: Int,
    val lowerExclusive: Long?,
    val upperInclusive: Long?,
) {
    fun filter(): Bson {
        val lower = if (lowerExclusive == null) {
            Filters.gte(ID, positionId(partition, 0))
        } else {
            Filters.gt(ID, positionId(partition, lowerExclusive))
        }
        val upper = Filters.lte(
            ID,
            if (upperInclusive == null) lastPositionId(partition) else positionId(partition, upperInclusive),
        )
        return Filters.and(Filters.eq(PARTITION, partition), lower, upper, Filters.exists(VERSION))
    }
}

// The log's category, which the head's line on a collection another node registered keeps.
private val logger = KotlinLogging.logger(MongoEventLog::class.java.name)

/**
 * The most `$unionWith` branches one aggregation holds: MongoDB refuses a pipeline of more than 1,000 stages by
 * default (`internalPipelineLengthLimit`), so multi-branch reads are chunked to stay well below it (#8872).
 */
internal const val UNIONS = 500

/** How often a log warns again of one collection an open block names that the registry does not list. */
private val UNLISTED_REPEAT = 1.minutes

/** Default TTL for caching empty `(collection, partition)` `distinct` checks while the counter sequence is unchanged. */
internal val DEFAULT_INACTIVE_CACHE_TTL: Duration = 5.seconds

/** Causally consistent session options used on a mongos to order a confirming read after its main read (#7619). */
private val CAUSAL_SESSION: ClientSessionOptions = ClientSessionOptions.builder().causallyConsistent(true).build()

/** Counter fields needed by [MongoTailReads.headsOf]: partition `_id` and reserved `sequence`. */
private val COUNTER_HEAD_PROJECTION: Bson = Projections.include(ID, SEQUENCE)

/** Registry `_id` alone, used to detect collections registered by another node. */
private val ID_ONLY: Bson = Projections.include(ID)

/** Single-partition head probe projection: `sequence` alone without `_id` or payload fields. */
private val SEQUENCE_ONLY: Bson = Projections.fields(Projections.include(SEQUENCE), Projections.excludeId())

/** Per-collection multi-partition head probe projection: `partition` and `sequence` without `_id`. */
private val PARTITION_AND_SEQUENCE: Bson =
    Projections.fields(Projections.include(PARTITION, SEQUENCE), Projections.excludeId())

/** Explicit `_id` index hint preventing MongoDB from choosing `version_key` + blocking `SORT` on head probes. */
private val ID_HINT: Bson = Document(ID, 1)
