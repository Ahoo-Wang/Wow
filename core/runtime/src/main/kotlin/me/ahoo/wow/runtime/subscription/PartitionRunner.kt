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
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.health.launchWorker
import me.ahoo.wow.runtime.sink.SinkHistory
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
 * whose cursor is behind `head` cannot join: it reads the partition itself from its own cursor (catch-up) and joins
 * once its cursor reaches `head`. The check and the join happen under `lock`, which the shared tail also holds while
 * it fans an entry out and moves `head`, so the first entry the shared tail fans to a newly joined worker is the one
 * right after `head`: nothing is skipped. An entry the worker already took (its cursor may be past `head`) is dropped
 * by the worker, so nothing is taken twice.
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
 * head the partition opened behind: entries committed after it are live and change nothing, unless a first start
 * (from the beginning, #10855, or at an instant, #11056) moved during the wait, in which case the head is read again
 * inside the permit so the concurrency bound holds for the refreshed backlog. Before opening after a wait,
 * [PartitionOpening.refresh] asks once more for the first retained offset of workers placed at the beginning by this
 * start, then sets `head`, `joined`, and catch-ups from their final cursors before releasing readers.
 *
 * A subscription that starts at an instant is not among those: where it starts is searched for once the partition reads
 * ([StartSearch]), re-checked against the first retained offset before reading begins (#11056), and it catches up from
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
    private val tailFailures = ReadFailures()

    /** The failing reads of each worker that catches up. */
    private val catchUpFailures = ConcurrentHashMap<SubscriptionWorker, ReadFailures>()

    /** Each worker whose reads or sink history check of the partition fail at [now]: the shared tail's are every worker's. */
    fun failing(now: Long): List<FailingPartition> = workers.mapNotNull { worker ->
        val name = worker.subscription.name
        uncheckedHistoryOf(worker)?.failing(partition, now)
            ?: catchUpFailures[worker]?.of(name, partition, now)
            ?: tailFailures.of(name, partition, now)
    }

    /** The sequence of the last entry the shared tail fanned out, or where it started. Guarded by `lock`. */
    private var head = 0L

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
            read(known, opening, waited = false)
            return
        }
        readers.launchWorker("start of partition $partition") {
            retryForever(options.readRetry, { "find where partition $partition starts" }, tailFailures::failed) {
                place()
            }
            tailFailures.succeeded()
            read(known, opening, waited = true)
            // Placed once: the partition is read from here on.
            false
        }
    }

    /**
     * Opens the partition and starts the shared tail where the most advanced of [startWorkers] stands once opened;
     * the others, and those whose sink is not checked or prepared yet, catch up from their own cursors.
     */
    private fun read(startWorkers: List<SubscriptionWorker>, opening: PartitionOpening, waited: Boolean) {
        readers.launchWorker("open of partition $partition") {
            open(startWorkers, opening, waited)
            // Opened once: the partition is read from here on.
            false
        }
        readers.launchWorker("shared tail of partition $partition") {
            opened.await()
            headed.await()
            retryForever(options.readRetry, { "read the shared tail of partition $partition" }, tailFailures::failed) {
                tailFailures.began()
                source.tail(partition, head.takeIf { it > 0 }).collect {
                    fanOut(it)
                    // Once taken: an entry the workers refuse fails the read each time it is read again.
                    tailFailures.succeeded()
                }
            }
            // The tail ended: the partition's reads end with it.
            false
        }
    }

    /** Hands [entry] to the joined workers; one without room for it is detached and catches up on its own. */
    private suspend fun fanOut(entry: SourcedEntry) = lock.withLock {
        if (entry.position.sequence > head) {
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
            head = entry.position.sequence
        }
    }

    /** Adds [worker] to a running partition: it joins at once if it is not behind, otherwise it catches up first. */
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
            opened.await()
            retryForever(
                options.readRetry,
                { "find the first entry of partition $partition at or after ${search.start}, where $names start" },
                search.failures::failed,
                search::run,
            )
            search.failures.succeeded()
            catchUp(search)
            // Found once: its workers are read for from here on.
            false
        }
    }

    /**
     * Catches the workers of [search] up from where they start, with a permit when [open] would have waited for one,
     * re-checking the earliest retained offset right before reading begins (#11056).
     */
    private suspend fun catchUp(search: StartSearch) {
        val permits = catchUps
        val tracked = storeBoundOrAll(workers).filter { it in search.workers }
        if (permits != null && tracked.isNotEmpty()) {
            val target = retryForever(
                options.readRetry,
                { "read the head of partition $partition" },
                search.failures::failed,
            ) { source.headOf(partition) }
            search.failures.succeeded()
            if (tracked.any { target - search.checkpointOf(it) > SMALL_BACKLOG }) {
                openWithPermit(
                    permits = permits,
                    failures = search.failures,
                    initialTarget = target,
                    refresh = search::refresh,
                    begin = { beginReading(search) },
                    tracked = { tracked },
                )
                return
            }
        }
        refreshBeforeOpen(search.failures) { search.refresh {} }
        beginReading(search)
    }

    private fun beginReading(search: StartSearch) {
        search.ended = true
        search.clearOpened()
        search.workers.forEach { catchUp(it, search.placing(it)) }
    }

    /**
     * Opens the partition's reads once [reads] completes: at once without [catchUps], or when no worker is behind the
     * source's head by more than [SMALL_BACKLOG]; otherwise with a permit, held until the partition has caught up
     * ([awaitCaughtUp]). Whenever the partition waited, [PartitionOpening.refresh] runs before [beginReading].
     */
    private suspend fun open(startWorkers: List<SubscriptionWorker>, opening: PartitionOpening, waited: Boolean) {
        val waitedBeforeHead = waited || reads != null
        reads?.join()
        val permits = catchUps
        if (permits == null) {
            if (waitedBeforeHead) {
                refreshBeforeOpen(tailFailures) { opening.refresh {} }
            }
            beginReading(startWorkers, opening)
            return
        }
        var headRetried = false
        val target = retryForever(
            options.readRetry,
            { "read the head of partition $partition" },
            { cause ->
                headRetried = true
                tailFailures.failed(cause)
            },
        ) {
            source.headOf(partition)
        }
        tailFailures.succeeded()
        if (trackedWorkers().none { target - it.cursor > SMALL_BACKLOG }) {
            if (waitedBeforeHead || headRetried) {
                refreshBeforeOpen(tailFailures) { opening.refresh {} }
            }
            beginReading(startWorkers, opening)
            return
        }
        openWithPermit(
            permits = permits,
            failures = tailFailures,
            initialTarget = target,
            refresh = opening.refresh,
            begin = { beginReading(startWorkers, opening) },
            tracked = ::trackedWorkers,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun openWithPermit(
        permits: Semaphore,
        failures: ReadFailures,
        initialTarget: Long,
        refresh: suspend (() -> Unit) -> Unit,
        begin: suspend () -> Unit,
        tracked: () -> List<SubscriptionWorker>,
    ) {
        var target = initialTarget
        var moved = false
        retryForever(options.readRetry, { "find where partition $partition starts" }, failures::failed) {
            failures.began()
            permits.withPermit {
                refresh { moved = true }
                if (moved) {
                    target = source.headOf(partition)
                    moved = false
                }
                failures.succeeded()
                begin()
                // Only cancellation may escape awaitCaughtUp; otherwise retryForever would call begin again.
                awaitCaughtUp(target, tracked)
            }
        }
    }

    private suspend fun refreshBeforeOpen(failures: ReadFailures, refresh: suspend () -> Unit) {
        retryForever(options.readRetry, { "find where partition $partition starts" }, failures::failed) {
            failures.began()
            refresh()
        }
        failures.succeeded()
    }

    /** Computes `head` and `joined` from final pre-open cursors, starts lagging catch-ups, and releases all readers. */
    private suspend fun beginReading(startWorkers: List<SubscriptionWorker>, opening: PartitionOpening) {
        val behind = lock.withLock {
            head = startWorkers.maxOfOrNull { it.cursor } ?: 0L
            if (startWorkers.isNotEmpty() || searches.isEmpty()) {
                headed.complete(Unit)
            }
            val (current, lagging) = startWorkers.partition {
                it.cursor >= head &&
                    uncheckedHistoryOf(it) == null &&
                    !it.subscription.needsPreparation &&
                    it !in opening.workerPlaces
            }
            joined += current
            lagging
        }
        behind.forEach { catchUp(it, opening.workerPlaces[it]) }
        opened.complete(Unit)
        opening.onOpened()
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
        val failures = ReadFailures()
        catchUpFailures[worker] = failures
        var placed = place == null
        readers.launchWorker("catch-up of ${worker.subscription.name} in partition $partition") {
            opened.await()
            prepare(worker)
            // Joins without reading when the worker is not behind.
            retryForever(
                options.readRetry,
                { "read partition $partition for ${worker.subscription.name} to catch up" },
                failures::failed,
            ) {
                if (!placed) {
                    place?.invoke()
                    placed = true
                }
                uncheckedHistoryOf(worker)?.let {
                    it.awaitChecked(partition, options.readRetry)
                    failures.succeeded()
                }
                if (!tryJoin(worker)) {
                    failures.began()
                    source.tail(partition, worker.cursor.takeIf { it > 0 })
                        .takeWhile { entry ->
                            worker.accept(entry)
                            failures.succeeded()
                            !tryJoin(worker)
                        }
                        .collect()
                }
            }
            // Joined, and perhaps detached again since, catching up anew.
            catchUpFailures.remove(worker, failures)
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
                currentCoroutineContext().ensureActive()
                attempt++
                worker.pause.failedPreparation(cancelled)
                delay(options.systemic.backoff(attempt))
            } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                if (NodeFatals.isFatal(failure)) {
                    throw failure
                }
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
        if (!headed.isCompleted) {
            head = worker.cursor
            headed.complete(Unit)
        }
        if (worker.cursor >= head) {
            joined += worker
            true
        } else {
            false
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
 * unprepared sinks individually after prepare), refreshing beginning starts after a wait, and searching for the instants
 * others start at.
 */
internal class PartitionOpening(
    val place: (suspend () -> Unit)? = null,
    val workerPlaces: Map<SubscriptionWorker, suspend () -> Unit> = emptyMap(),
    val refresh: suspend (() -> Unit) -> Unit = {},
    val onOpened: () -> Unit = {},
    val searches: List<StartSearch> = emptyList(),
)

/** How often a partition holding a catch-up permit looks whether it has caught up. */
private val CAUGHT_UP_CHECK = 100.milliseconds

/** How long a worker that takes nothing keeps its partition's catch-up permit. */
internal val STALLED = 30.seconds
