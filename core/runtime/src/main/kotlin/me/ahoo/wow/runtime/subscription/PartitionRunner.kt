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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.runtime.health.launchWorker
import me.ahoo.wow.runtime.sink.SinkHistory
import me.ahoo.wow.spi.Fatals
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Reads one partition once for every subscription of the group (shared tail).
 *
 * The shared tail fans each entry out to the *joined* workers, in sequence order, and records it as `head`. A worker
 * whose read position does not match `head` (behind in offset, or differing in first-read mode or leader epoch — a
 * separate tail for [me.ahoo.wow.spi.transport.ReadPosition.First] vs [me.ahoo.wow.spi.transport.ReadPosition.Resume]
 * on topics is intentional so a first read is never tied to a resuming worker's gap or truncation stop) cannot join:
 * it reads the partition itself from its own cursor (catch-up) and joins once its read position matches `head` (or
 * advances `head` when ahead and no worker is joined). The check and the join happen under `lock`, which the shared
 * tail also holds while it fans an entry out and moves `head`, so the first entry the shared tail fans to a newly
 * joined worker is the one right after `head`: nothing is skipped. An entry the worker already took is dropped by the
 * worker, so nothing is taken twice.
 *
 * A joined worker without room for the next entry is detached rather than waited for, so one slow subscription never
 * holds up the others; it catches up on its own and joins again. In the steady state every worker is joined and the
 * partition is read once, whatever the number of subscriptions.
 *
 * Nothing is read, by the shared tail or a catch-up, before [reads] completes, when given: a partition held back while
 * its node starts the others ([SubscriptionRuntime.startPartition]). Then, with the node's [catchUps], a partition
 * whose workers start behind the head of the source by more than [SMALL_BACKLOG] waits for a permit before it reads,
 * and gives it back once each worker has taken every entry up to that head, is paused on a systemic failure, or has
 * taken nothing for [STALLED] ([SubscriptionOptions.maxCatchUps]). One behind by that much or less is slightly
 * behind, not catching up: it reads at once, without a permit. That is the gap a hand-over or a fail-over leaves, so
 * a partition that changed owner never waits for another's catch-up (#6407). The backlog is measured once, at the
 * head the partition opened behind: entries committed after it are live and change nothing, while waiting for a permit
 * re-reads the head inside the permit so the concurrency bound holds for the current backlog. Before opening after a
 * wait, [PartitionOpening.syncFirstReads] adopts any checkpoint another owner stored meanwhile for first-read workers,
 * then sets `head`, `joined`, and catch-ups from their final cursors before releasing readers.
 *
 * A subscription that starts at an instant is not among those: where it starts is searched for once the partition reads
 * ([StartSearch]), opened as a [me.ahoo.wow.spi.transport.ReadPosition.First] read (#11056), and it catches up from
 * there. When that lies behind the head by more than [SMALL_BACKLOG], it waits for a permit of its own, held as the
 * partition's is; the search itself holds none. In a partition whose every subscription still searches, the shared tail
 * starts with the first of them that has found its start.
 *
 * A worker whose sink's destination may hold a history the log lost takes nothing before the partition is checked
 * ([ExternalSink.history]): it catches up from there. The node's start checks every partition it can, so none waits
 * then; partitions that could not be read at the start wait through [SinkHistory.awaitChecked], which asks one
 * partition at a time while the destination is away and reports them in [failing].
 *
 * A read that fails is made again until it succeeds; until then its reader's partition is [failing].
 */
internal class PartitionRunner(
    private val partition: Int,
    private val source: EntrySource,
    private val readers: CoroutineScope,
    private val options: SubscriptionOptions,
    private val outages: ReadOutages = ReadOutages("partition-$partition"),
    private val reads: Job? = null,
    private val catchUps: Semaphore? = null,
) {
    private val lock = Mutex()
    private val joined = LinkedHashSet<SubscriptionWorker>()

    /** Every worker of the partition, attached ones included. */
    private val workers = CopyOnWriteArrayList<SubscriptionWorker>()

    /** Completes once the partition reads: past [reads], and holding a catch-up permit when it needs one. */
    private val opened = CompletableDeferred<Unit>()

    /**
     * Completes once `head` is set: where the most advanced worker stands as the partition opens, or, when every worker
     * still searches for its start, where the first to find it does.
     */
    private val headed = CompletableDeferred<Unit>()

    /** The searches for where some of the partition's workers start, those that ended included. */
    private val searches = CopyOnWriteArrayList<StartSearch>()

    /** Whether the partition reads: no longer held back, nor waiting for a catch-up permit. */
    val reading: Boolean get() = opened.isCompleted

    /** Whether the partition reads for [worker] ([reading]): it no longer searches for its start, nor waits to go on. */
    fun readsFor(worker: SubscriptionWorker): Boolean =
        reading && searches.none { !it.ended && worker in it.workers }

    /** The failing reads of the shared tail, and before it of where the partition starts and the head it opens at. */
    private val tailReader = outages.reader(partition)

    /** The failing reads of each worker that catches up. */
    private val catchUpFailures = ConcurrentHashMap<SubscriptionWorker, ReadFailures>()

    /** Closes the shared tail's outage tracker when the partition's readers stop or hand off. */
    fun close() {
        tailReader.close()
    }

    /** Each worker whose reads or sink history check of the partition fail at [now]: the shared tail's are joined workers'. */
    fun failing(now: Long): List<FailingPartition> = workers.mapNotNull { worker ->
        val name = worker.subscription.name
        val catchUp = catchUpFailures[worker]
        uncheckedHistoryOf(worker)?.failing(partition, now)
            ?: catchUp?.of(name, partition, now)
            ?: tailReader.failures.takeIf { catchUp == null || !opened.isCompleted }?.of(name, partition, now)
    }

    /** The sequence, leader epoch, and first-read state of the shared tail. Guarded by `lock`. */
    private val head = ReadCursor()

    /**
     * Starts reading for [workers]: at once, or, with [PartitionOpening.place], which moves non-preparable untold
     * workers to where they start, once that succeeds. Unprepared [me.ahoo.wow.spi.sink.PreparableSink] workers prepare
     * and place in their own catch-up coroutines ([PartitionOpening.workerPlaces]) so the partition's other
     * subscriptions go on without waiting. Those of [PartitionOpening.searches] start once their search ends.
     */
    fun start(workers: List<SubscriptionWorker>, opening: PartitionOpening = PartitionOpening()) {
        opening.searches.forEach(::search)
        this.workers += workers
        val known = knownStarts()
        val place = opening.place
        if (place == null) {
            read(known, opening)
            return
        }
        readers.launchWorker("start of partition $partition") {
            retryForever(options.readRetry, { "find where partition $partition starts" }, log = tailReader) {
                place()
            }
            tailReader.succeeded()
            read(known, opening)
            // Placed once: the partition is read from here on.
            false
        }
    }

    /**
     * Opens the partition and starts the shared tail where the most advanced of [startWorkers] stands once opened;
     * the others, and those whose sink is not checked or prepared yet, catch up from their own cursors.
     */
    private fun read(startWorkers: List<SubscriptionWorker>, opening: PartitionOpening) {
        readers.launchWorker("open of partition $partition") {
            open(startWorkers, opening)
            // Opened once: the partition is read from here on.
            false
        }
        readers.launchWorker("shared tail of partition $partition") {
            opened.await()
            headed.await()
            retryForever(options.readRetry, { "read the shared tail of partition $partition" }, log = tailReader) {
                tailReader.beganTail()
                val from = lock.withLock { head.readPosition() }
                source.tail(partition, from).collect {
                    fanOut(it)
                    // Once taken: an entry the workers refuse fails the read each time it is read again.
                    tailReader.succeeded()
                }
            }
            // The tail ended: the partition's reads end with it.
            false
        }
    }

    /** Hands [entry] to the joined workers; one without room for it is detached and catches up on its own. */
    private suspend fun fanOut(entry: SourcedEntry) = lock.withLock {
        if (entry.position.sequence > head.position) {
            if (entry.leaderEpoch != null) {
                for (worker in joined) {
                    worker.requireLeaderEpoch(entry)
                }
            }
            val iterator = joined.iterator()
            while (iterator.hasNext()) {
                val worker = iterator.next()
                if (!worker.tryAccept(entry)) {
                    iterator.remove()
                    catchUp(worker)
                }
            }
            head.advance(entry.position.sequence, entry.leaderEpoch, entry.clearLeaderEpoch)
        }
    }

    /** Adds [worker] to a running partition: it joins at once if its read position matches `head`, else catches up. */
    fun attach(worker: SubscriptionWorker, place: (suspend () -> Unit)? = null) {
        workers += worker
        catchUp(worker, place)
    }

    /** Adds the workers of [search] to a running partition: each catches up once it found where they start. */
    fun attach(search: StartSearch) {
        searches.addIfAbsent(search)
        workers += search.workers
        search(search)
    }

    /**
     * Runs [search] once the partition reads, so only after the first checkpoints of the workers whose start is known
     * are saved (#10764), again from the first entry after a failure, then lets its workers catch up.
     */
    private fun search(search: StartSearch) {
        searches.addIfAbsent(search)
        search.workers.forEach { catchUpFailures[it] = search.failures }
        val names = search.workers.joinToString { it.subscription.name }
        readers.launchWorker("search of partition $partition for ${search.start}") {
            try {
                opened.await()
                retryForever(
                    options.readRetry,
                    { "find the first entry of partition $partition at or after ${search.start}, where $names start" },
                    log = search.reader,
                    block = search::run,
                )
                search.reader.succeeded()
                catchUp(search)
            } finally {
                search.reader.close()
            }
            // Found once: its workers are read for from here on.
            false
        }
    }

    /**
     * Catches the workers of [search] up from where they start, with a permit when [open] would have waited for one.
     */
    private suspend fun catchUp(search: StartSearch) {
        val permits = catchUps
        val tracked = storeBoundOrAll(workers).filter { it in search.workers }
        if (permits != null && tracked.isNotEmpty()) {
            val target = retryForever(
                options.readRetry,
                { "read the head of partition $partition" },
                log = search.reader,
            ) { source.headOf(partition) }
            search.reader.succeeded()
            if (tracked.any { target - search.checkpointOf(it) > SMALL_BACKLOG }) {
                openWithPermit(
                    permits = permits,
                    reader = search.reader,
                    sync = search.syncFirstReads,
                    begin = { beginReading(search) },
                    tracked = { tracked },
                )
                return
            }
        }
        beginReading(search)
    }

    private fun beginReading(search: StartSearch) {
        search.ended = true
        search.workers.forEach { catchUp(it, search.placing(it)) }
    }

    /**
     * Opens the partition's reads once [reads] completes: at once without [catchUps], or when no worker is behind the
     * source's head by more than [SMALL_BACKLOG]; otherwise with a permit, held until the partition has caught up
     * ([awaitCaughtUp]).
     */
    private suspend fun open(startWorkers: List<SubscriptionWorker>, opening: PartitionOpening) {
        reads?.join()
        val permits = catchUps
        if (permits == null) {
            if (reads != null) {
                syncFirstReads(opening)
            }
            beginReading(startWorkers, opening)
            return
        }
        val target = retryForever(
            options.readRetry,
            { "read the head of partition $partition" },
            log = tailReader,
        ) {
            source.headOf(partition)
        }
        tailReader.succeeded()
        if (trackedWorkers().none { target - it.cursor > SMALL_BACKLOG }) {
            if (reads != null) {
                syncFirstReads(opening)
            }
            beginReading(startWorkers, opening)
            return
        }
        openWithPermit(
            permits = permits,
            reader = tailReader,
            sync = opening.syncFirstReads,
            begin = { beginReading(startWorkers, opening) },
            tracked = ::trackedWorkers,
        )
    }

    private suspend fun syncFirstReads(opening: PartitionOpening) {
        val sync = opening.syncFirstReads ?: return
        retryForever(options.readRetry, { "sync first checkpoints of partition $partition" }, log = tailReader) {
            sync()
        }
        tailReader.succeeded()
    }

    private suspend fun openWithPermit(
        permits: Semaphore,
        reader: ReadOutages.Reader,
        sync: (suspend () -> Unit)?,
        begin: suspend () -> Unit,
        tracked: () -> List<SubscriptionWorker>,
    ) {
        retryForever(options.readRetry, { "read the head of partition $partition" }, log = reader) {
            reader.began()
            permits.withPermit {
                sync?.invoke()
                val target = source.headOf(partition)
                reader.succeeded()
                begin()
                // Only cancellation may escape awaitCaughtUp; otherwise retryForever would call begin again.
                awaitCaughtUp(target, tracked)
            }
        }
    }

    /** Computes `head` and `joined` from final pre-open cursors, starts lagging catch-ups, and releases all readers. */
    private suspend fun beginReading(startWorkers: List<SubscriptionWorker>, opening: PartitionOpening) {
        val behind = lock.withLock {
            head.resetTo(startWorkers)
            if (startWorkers.isNotEmpty() || searches.isEmpty()) {
                headed.complete(Unit)
            }
            val (current, lagging) = startWorkers.partition {
                it.readPosition() == head.readPosition() &&
                    uncheckedHistoryOf(it) == null &&
                    !it.subscription.needsPreparation &&
                    it !in opening.workerPlaces
            }
            joined += current
            lagging
        }
        behind.forEach { catchUp(it, opening.workerPlaces[it]) }
        opened.complete(Unit)
    }

    /**
     * Waits until each [tracked] worker ([storeBoundOrAll]) has taken the entries up to [target], is paused on a
     * systemic failure, or has taken nothing for [STALLED]: a slow external sink or a subscription waiting on its
     * downstream must not keep the node's other partitions from catching up (#7953).
     */
    private suspend fun awaitCaughtUp(target: Long, tracked: () -> List<SubscriptionWorker>) {
        val moved = HashMap<SubscriptionWorker, Pair<Long, TimeMark>>()
        while (true) {
            val done = tracked().all { worker ->
                val cursor = worker.cursor
                val last = moved[worker]?.takeIf { it.first == cursor }
                    ?: (cursor to TimeSource.Monotonic.markNow()).also { moved[worker] = it }
                cursor >= target || worker.paused != null || last.second.elapsedNow() >= STALLED
            }
            if (done) {
                return
            }
            delay(CAUGHT_UP_CHECK)
        }
    }

    /**
     * Workers that hold this partition's catch-up permit, those whose start is searched for apart: they stand at 0
     * meanwhile, and take a permit of their own ([catchUp]). Filtering after [storeBoundOrAll] keeps an external sink
     * from holding the partition's catch-up permit while store-bound subscriptions are still searching (#7953).
     */
    private fun trackedWorkers(): List<SubscriptionWorker> =
        storeBoundOrAll(workers).filter { worker -> searches.none { worker in it.workers } }

    /** The partition's workers but those whose start is searched for, or was. */
    private fun knownStarts(): List<SubscriptionWorker> =
        workers.filter { worker -> searches.none { worker in it.workers } }

    /**
     * The store-bound among [workers], falling back to all of them only when they are external sinks alone (#7953): what
     * a catch-up permit is held for.
     */
    private fun storeBoundOrAll(workers: List<SubscriptionWorker>): List<SubscriptionWorker> =
        workers.filter { it.subscription.externalSink == null }.ifEmpty { workers }

    private fun catchUp(worker: SubscriptionWorker, place: (suspend () -> Unit)? = null) {
        val reader = outages.reader(partition, worker.subscription.name)
        catchUpFailures[worker] = reader.failures
        var placed = place == null
        readers.launchWorker("catch-up of ${worker.subscription.name} in partition $partition") {
            try {
                opened.await()
                prepare(worker)
                // Joins without reading when the worker's read position matches `head`.
                retryForever(
                    options.readRetry,
                    { "read partition $partition for ${worker.subscription.name} to catch up" },
                    log = reader,
                ) {
                    if (!placed) {
                        place?.invoke()
                        placed = true
                    }
                    uncheckedHistoryOf(worker)?.let {
                        // Do not hold a log/checkpoint outage open while SinkHistory waits on its own destination.
                        reader.succeeded()
                        it.awaitChecked(partition, options.readRetry)
                        reader.succeeded()
                    }
                    if (!tryJoin(worker)) {
                        reader.beganTail()
                        source.tail(partition, worker.readPosition())
                            .takeWhile { entry ->
                                worker.accept(entry)
                                reader.succeeded()
                                !tryJoin(worker)
                            }
                            .collect()
                    }
                }
                reader.succeeded()
                // Joined, and perhaps detached again since, catching up anew.
                catchUpFailures.remove(worker, reader.failures)
            } finally {
                reader.close()
            }
            false
        }
    }

    /**
     * Prepares [worker]'s [me.ahoo.wow.spi.sink.PreparableSink] before it places its first checkpoint or takes any
     * entry: failures pause this worker's partition and retry with systemic backoff until preparation succeeds.
     */
    private suspend fun prepare(worker: SubscriptionWorker) {
        val preparation = worker.subscription.externalSink?.preparation ?: return
        var attempt = 0
        while (!preparation.done) {
            try {
                preparation.ensure()
            } catch (cancelled: CancellationException) {
                Fatals.fatalIn(cancelled)?.let { throw it }
                currentCoroutineContext().ensureActive()
                attempt++
                worker.pause.failedPreparation(cancelled)
                delay(options.systemic.backoff(attempt))
            } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                Fatals.fatalIn(failure)?.let { throw it }
                attempt++
                worker.pause.failedPreparation(failure)
                delay(options.systemic.backoff(attempt))
            }
        }
        if (attempt > 0) {
            worker.pause.prepared()
        }
    }

    /** The history of [worker]'s sink, while what it wrote to the partition is not checked against the log. */
    private fun uncheckedHistoryOf(worker: SubscriptionWorker): SinkHistory? =
        worker.subscription.externalSink?.history?.takeUnless { it.isChecked(partition) }

    private suspend fun tryJoin(worker: SubscriptionWorker): Boolean = lock.withLock {
        val position = worker.readPosition()
        if (!headed.isCompleted) {
            head.setFrom(position)
            headed.complete(Unit)
        }
        when {
            position == head.readPosition() -> {
                joined += worker
                true
            }
            position.offset > head.position && joined.isEmpty() -> {
                head.setFrom(position)
                joined += worker
                true
            }
            else -> false
        }
    }
}

/**
 * The largest backlog a partition reads without a catch-up permit ([SubscriptionOptions.maxCatchUps]), in sequences
 * from its furthest-behind worker's cursor to the head it opened behind: an upper bound on its entries, since a
 * placeholder takes a sequence too.
 *
 * What decides it is the gap a planned hand-over or a fail-over leaves, which must fit. A partition starts behind by
 * the commands committed without its lease while it moved, which still run so that a move never stops them: their
 * rate in the partition times how long the move took. In CI's e3-handover step (E3 at 50/s over three nodes, one stopped gracefully, then restarted), the moved
 * partitions on MongoDB started behind by at most 495 (taking over) and 465 (handing back). A gap past it waits for a
 * permit behind the node's other catch-ups, as on a higher rate or a longer move. The page is no larger, because a
 * backlog that fits it is read at once: on a node's first activation over a history migrate-data imported, each
 * partition of an aggregate's log is thousands of entries behind, and waits its turn.
 */
internal const val SMALL_BACKLOG = 512

/**
 * Hooks [WorkerStarts.opening] hands [PartitionRunner.start] for placing untold starts (non-sink workers together,
 * unprepared sinks individually after prepare) and searching for the instants others start at.
 */
internal class PartitionOpening(
    val place: (suspend () -> Unit)? = null,
    val workerPlaces: Map<SubscriptionWorker, suspend () -> Unit> = emptyMap(),
    val searches: List<StartSearch> = emptyList(),
    val syncFirstReads: (suspend () -> Unit)? = null,
)

/** How often a partition holding a catch-up permit looks whether it has caught up. */
private val CAUGHT_UP_CHECK = 100.milliseconds

/** How long a worker that takes nothing keeps its partition's catch-up permit. */
internal val STALLED = 30.seconds
