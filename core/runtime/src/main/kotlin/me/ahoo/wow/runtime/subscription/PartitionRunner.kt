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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.runtime.health.launchWorker
import me.ahoo.wow.runtime.sink.SinkHistory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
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
 * advances `head` when ahead and no worker is joined). One whose filter names aggregates reads theirs alone where the
 * source can ([tailOf]), and on the log, never on a topic, joins too once a run it passed over took it from below `head`
 * to past it ([steppedPast]). The check and the join happen under `lock`, which the shared
 * tail also holds while it fans an entry out and moves `head`, so the first entry the shared tail fans to a newly
 * joined worker is the one right after `head`: nothing is skipped. An entry the worker already took is dropped by the
 * worker, so nothing is taken twice.
 *
 * A joined worker without room for the next entry is detached rather than waited for, so one slow subscription never
 * holds up the others; it catches up on its own and joins again. In the steady state every worker is joined and the
 * partition is read once, whatever the number of subscriptions.
 *
 * Nothing is read, by the shared tail or a catch-up, before [reads] completes, when given: a partition held back while
 * its node starts the others ([SubscriptionRuntime.startPartition]). Then, with [catchUps], the workers that start
 * behind the head of the source by more than [SMALL_BACKLOG] wait together for one permit before they read, and give
 * it back once each of them has taken every entry up to that head, is paused on a systemic failure, or has taken
 * nothing for [STALLED] ([SubscriptionOptions.maxCatchUps]). One behind by that much or less is slightly behind, not
 * catching up: it reads at once, without a permit, whatever the partition's other workers wait for, so a live
 * subscription never waits behind another's backlog (#11569). That is also the gap a hand-over or a fail-over leaves,
 * so a partition that changed owner never waits for another's catch-up (#6407). An external sink as far behind waits
 * with lagging store-bound workers on the same partition so they share one tail, while never holding their permit, and
 * reads at once when no store-bound worker is that far behind. A partition whose every worker waits reads nothing
 * meanwhile, and starts one shared tail for all of them once it holds the permit; a worker added meanwhile, as far
 * behind, waits with them.
 *
 * The backlog is measured once, at the head the partition opened behind: entries committed after it are live and
 * change nothing, while waiting for a permit re-reads the head inside the permit so the concurrency bound holds for the
 * current backlog. Before workers read after a wait, [PartitionOpening.syncFirstReads] adopts any checkpoint another
 * owner stored meanwhile for those of them on their first read, never for one that reads already; then `head`,
 * `joined`, and catch-ups are set from their final cursors.
 *
 * A subscription that starts at an instant is not among those: where it starts is searched for once the partition reads
 * ([StartSearch]), opened as a [me.ahoo.wow.spi.transport.ReadPosition.First] read (#11056), and it catches up from
 * there. When that lies behind the head by more than [SMALL_BACKLOG], it waits for a permit of its own, held as the
 * others' is; the search itself holds none. In a partition whose every subscription still searches, the shared tail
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

    /** Completes once the partition opened: past [reads], the workers that need a catch-up permit in [permitWaiting]. */
    private val opened = CompletableDeferred<Unit>()

    /**
     * Completes once `head` is set: where the most advanced worker that needs no permit stands as the partition opens,
     * or, when each waits for a permit or still searches for its start, where the first to go on does.
     */
    private val headed = CompletableDeferred<Unit>()

    /** The searches for where some of the partition's workers start, those that ended included. */
    private val searches = CopyOnWriteArrayList<StartSearch>()

    /** The workers that wait for a catch-up permit now: they read nothing until they hold it. */
    private val permitWaiting: MutableSet<SubscriptionWorker> = ConcurrentHashMap.newKeySet()

    /** The workers the partition started too far behind to read without a permit; null for none, set before [opened]. */
    @Volatile
    private var cohort: CatchUpCohort? = null

    /**
     * Whether the partition reads for any of its workers: no longer held back, nor with each of them waiting for a
     * catch-up permit or searching for its start.
     */
    val reading: Boolean get() = opened.isCompleted && (headed.isCompleted || workers.isEmpty())

    /** Whether the partition reads for [worker]: it no longer searches for its start, nor waits for a permit. */
    fun readsFor(worker: SubscriptionWorker): Boolean =
        opened.isCompleted && worker !in permitWaiting && searches.none { !it.ended && worker in it.workers }

    /** Whether any of the partition's workers waits for a catch-up permit now. */
    val waitingForCatchUp: Boolean get() = permitWaiting.isNotEmpty()

    /** The names of the subscriptions whose workers wait for a catch-up permit now. */
    fun catchUpWaitingWorkers(): Set<String> = permitWaiting.mapTo(HashSet()) { it.subscription.name }

    /** The failing reads of the shared tail, and before it of where the partition starts and the head it opens at. */
    private val tailReader = outages.reader(partition)

    /** The failing reads of each worker that catches up, or waits for the permit to. */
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

    /**
     * Adds [worker] to a running partition: it joins at once if its read position matches `head`, else catches up,
     * after the workers that wait for the partition's permit when it is as far behind ([awaitCohort]).
     */
    fun attach(worker: SubscriptionWorker, place: (suspend () -> Unit)? = null) {
        workers += worker
        catchUp(worker, place, added = true)
    }

    /** Adds the workers of [search] to a running partition: each catches up once it found where they start. */
    fun attach(search: StartSearch) {
        searches.addIfAbsent(search)
        workers += search.workers
        search(search)
    }

    /**
     * Runs [search] once the partition opened, so only after the first checkpoints of the workers whose start is known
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
                    waiting = search.workers,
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
     * Opens the partition's reads once [reads] completes: at once without [catchUps], or when no tracked worker is
     * behind the source's head by more than [SMALL_BACKLOG]; otherwise every worker within [SMALL_BACKLOG] reads at
     * once while every worker further behind (external sinks included) waits together for one catch-up permit, held
     * until its tracked workers caught up ([openBehind]).
     */
    private suspend fun open(startWorkers: List<SubscriptionWorker>, opening: PartitionOpening) {
        reads?.join()
        val permits = catchUps
        if (permits == null) {
            openNow(startWorkers, opening)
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
        val tracked = trackedWorkers()
        if (tracked.none { target - it.cursor > SMALL_BACKLOG }) {
            openNow(startWorkers, opening)
            return
        }
        val (gated, immediate) = startWorkers.partition { target - it.cursor > SMALL_BACKLOG }
        val gatedTracked = gated.filter { it in tracked }
        openBehind(permits, CatchUpCohort(target, gated, gatedTracked), immediate, opening)
    }

    /** Lets [startWorkers] read without a permit, their first reads synced when [reads] held the partition back. */
    private suspend fun openNow(startWorkers: List<SubscriptionWorker>, opening: PartitionOpening) {
        val sync = opening.syncFirstReads
        if (reads != null && sync != null) {
            retryForever(options.readRetry, { "sync first checkpoints of partition $partition" }, log = tailReader) {
                sync(startWorkers)
            }
            tailReader.succeeded()
        }
        beginReading(startWorkers, opening)
    }

    /**
     * Lets [immediate] read at once, and the workers of [behind] once they hold one permit for all of them, until they
     * have caught up ([awaitCaughtUp]). What fails while these wait is theirs alone, never the shared tail's, which the
     * others read by.
     */
    private suspend fun openBehind(
        permits: Semaphore,
        behind: CatchUpCohort,
        immediate: List<SubscriptionWorker>,
        opening: PartitionOpening,
    ) {
        val gated = behind.started
        val reader = outages.reader(partition, "catch-up permit")
        cohort = behind
        gated.forEach { catchUpFailures[it] = reader.failures }
        // Before the partition opens: none of them is ever taken for one that reads and lacks an entry.
        permitWaiting += gated
        try {
            if (immediate.isEmpty()) {
                // The shared tail still waits for `head`, which the first worker to go on sets.
                opened.complete(Unit)
            } else {
                openNow(immediate, opening)
            }
            openWithPermit(
                permits = permits,
                reader = reader,
                waiting = gated,
                sync = opening.syncFirstReads?.let { sync -> suspend { sync(gated) } },
                begin = {
                    gated.forEach { catchUpFailures.remove(it, reader.failures) }
                    beginReading(gated, opening)
                    behind.begun.complete(Unit)
                },
                tracked = { behind.tracked },
            )
        } finally {
            permitWaiting.removeAll(gated)
            gated.forEach { catchUpFailures.remove(it, reader.failures) }
            reader.close()
        }
    }

    /** Lets [waiting] go on ([begin]) once a permit is held, and holds it until the [tracked] workers caught up. */
    private suspend fun openWithPermit(
        permits: Semaphore,
        reader: ReadOutages.Reader,
        waiting: List<SubscriptionWorker>,
        sync: (suspend () -> Unit)?,
        begin: suspend () -> Unit,
        tracked: () -> List<SubscriptionWorker>,
    ) {
        permitWaiting += waiting
        try {
            retryForever(options.readRetry, { "read the head of partition $partition" }, log = reader) {
                reader.began()
                permits.withPermit {
                    sync?.invoke()
                    val target = source.headOf(partition)
                    reader.succeeded()
                    permitWaiting.removeAll(waiting)
                    begin()
                    // Only cancellation may escape awaitCaughtUp; otherwise retryForever would call begin again.
                    awaitCaughtUp(target, tracked)
                }
            }
        } finally {
            permitWaiting.removeAll(waiting)
        }
    }

    /**
     * Lets [startWorkers] read from their final pre-open cursors and releases all readers. The first of the partition
     * set `head` and `joined`, those behind it catching up; once `head` is set, each catches up to the shared tail.
     */
    private suspend fun beginReading(startWorkers: List<SubscriptionWorker>, opening: PartitionOpening) {
        val behind = lock.withLock {
            if (headed.isCompleted) {
                startWorkers
            } else {
                val joinable = startWorkers.filter {
                    uncheckedHistoryOf(it) == null &&
                        !it.subscription.needsPreparation &&
                        it !in opening.workerPlaces
                }
                if (joinable.isEmpty()) {
                    if (startWorkers.isEmpty() && searches.isEmpty()) {
                        head.resetTo(emptyList())
                        headed.complete(Unit)
                    }
                    startWorkers
                } else {
                    head.resetTo(joinable)
                    headed.complete(Unit)
                    val (current, lagging) = startWorkers.partition {
                        it in joinable && it.readPosition() == head.readPosition()
                    }
                    joined += current
                    lagging
                }
            }
        }
        behind.forEach { catchUp(it, opening.workerPlaces[it]) }
        opened.complete(Unit)
    }

    /**
     * Holds an added [worker] back while others wait for the partition's catch-up permit, when it is as far behind the
     * head they wait behind, and has it share that permit: its backlog counts in the node's bound when tracked.
     */
    private suspend fun awaitCohort(worker: SubscriptionWorker) {
        val waiting = cohort?.takeUnless { it.begun.isCompleted } ?: return
        if (waiting.target - worker.cursor <= SMALL_BACKLOG) {
            return
        }
        permitWaiting += worker
        if (worker in trackedWorkers()) {
            waiting.tracked += worker
        }
        try {
            waiting.begun.await()
        } finally {
            permitWaiting -= worker
        }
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
     * Workers that need this partition's catch-up permit when far behind, those whose start is searched for apart: they
     * stand at 0 meanwhile, and take a permit of their own ([catchUp]). Filtering after [storeBoundOrAll] keeps an
     * external sink from holding the permit while store-bound subscriptions are still searching (#7953).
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

    /** Reads for [worker], placed by [place] first, until it joins the shared tail; one [added] may wait before it. */
    private fun catchUp(worker: SubscriptionWorker, place: (suspend () -> Unit)? = null, added: Boolean = false) {
        val reader = outages.reader(partition, worker.subscription.name)
        catchUpFailures[worker] = reader.failures
        var placed = place == null
        readers.launchWorker("catch-up of ${worker.subscription.name} in partition $partition") {
            try {
                opened.await()
                prepareWorker(worker, options.systemic)
                // Joins without reading when the worker's read position matches `head`.
                retryForever(
                    options.readRetry,
                    { "read partition $partition for ${worker.subscription.name} to catch up" },
                    log = reader,
                ) {
                    if (!placed) {
                        place?.invoke()
                        placed = true
                        reader.succeeded()
                    }
                    uncheckedHistoryOf(worker)?.let {
                        it.awaitChecked(partition, options.readRetry, onLogRead = reader::succeeded)
                        reader.succeeded()
                    }
                    if (added) {
                        awaitCohort(worker)
                    }
                    if (!tryJoin(worker)) {
                        reader.beganTail()
                        source.tailOf(worker, partition)
                            .takeWhile { entry ->
                                val before = worker.cursor
                                worker.accept(entry)
                                reader.succeeded()
                                !tryJoin(worker, before)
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

    /** The history of [worker]'s sink, while what it wrote to the partition is not checked against the log. */
    private fun uncheckedHistoryOf(worker: SubscriptionWorker): SinkHistory? =
        worker.subscription.externalSink?.history?.takeUnless { it.isChecked(partition) }

    /** Joins [worker] to the shared tail when it may; [previousCursor] is where it stood before the entry it just took. */
    private suspend fun tryJoin(worker: SubscriptionWorker, previousCursor: Long? = null): Boolean = lock.withLock {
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
            // It drops what the shared tail still brings it up to its cursor: nothing is skipped, nor taken twice.
            source.steppedPast(position, head.readPosition(), previousCursor) -> {
                joined += worker
                true
            }
            else -> false
        }
    }
}
