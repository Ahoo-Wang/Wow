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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.VirtualThreads
import org.springframework.context.SmartLifecycle
import java.time.Clock

/**
 * A node's subscription to the analytics catalog's publication feed (`wow.query.dataset.catalog.*`):
 *
 * - Polls `GET /analytics-catalog/publications` in bounded cursor pages (`limit`, `after`, `next`) with incremental
 *   `since` cursors, running a full reconciliation every `reconcileInterval`. Multi-page answers are collected whole
 *   by [CatalogFeedClient] before anything is applied: a failure on any page leaves live datasets, cursor,
 *   `lastFullSync`, and LKG untouched, and the next poll restarts from page 1.
 * - Where the catalog refuses the full feed on any page (its snapshots are rebuilding or behind, say), polls what
 *   changed instead in the same round, so that withdrawals still arrive: nothing is removed for being absent,
 *   `degraded` stays set and the full feed stays due.
 * - Persists the active dataset set atomically to `lkgPath` when configured; on cold-start outage loads the LKG
 *   snapshot and surfaces `degraded = "catalog-unreachable"` so queries continue serving without interruption.
 * - Applies what it read through [PublicationApplier], as the catalog's own nodes do: a dataset whose newest publication
 *   is unavailable, or cannot be read or decoded, is served unavailable (withdrawn if a listener refuses that too)
 *   until a servable one arrives, and a listener's refusal of a servable one leaves what was served before. What a
 *   listener has yet to follow is made again at every sync; of these, only a publication asks for a full feed. It is
 *   saved only where a dataset file declares the name too, which a restart would serve in its place; a publication that
 *   does not read is saved as one that does not.
 * - Takes only an answer of the feed it asked for: one that is no feed ([CatalogFeedReading]), one of another channel, or
 *   an incremental one where it asked for all fails the poll, and what is served and saved stays as it was. An answer,
 *   full or incremental, with a publication that names no dataset removes nothing for being absent, saves nothing (the
 *   LKG snapshot stays as it was), surfaces `degraded = "catalog-feed-incomplete"`, and makes the next poll a full one.
 * - Enforces [DatasetPrecedence] (`FILE_FIRST`, `CATALOG_FIRST`, `REJECT_CONFLICT`) against initial file datasets.
 */
internal class DatasetCatalogSubscriber(
    private val datasets: QueryDatasets,
    private val options: DatasetCatalogOptions,
    private val launch: (loop: String, round: suspend () -> Boolean) -> Job,
    private val client: CatalogFeedClient = HttpCatalogFeedClient(options),
    private val clock: Clock = Clock.systemUTC(),
) : SmartLifecycle, AutoCloseable {
    private val lkg: DatasetCatalogLkgStore? =
        options.lkgPath?.let { DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(it, options)) }

    private val applier = PublicationApplier(datasets, FileDatasets(datasets, options.precedence))

    // The applier's publications the LKG snapshot has; null before the first is written, and after a write that failed.
    private var savedPublications: List<Publication>? = null

    // Whether an answer left out what it did not name, or this node does not serve all the copy it started from, and no
    // full answer named all since: such a set is not one to save.
    private var partial = false

    // Held by one sync at a time, until what came of it is recorded: the last one to end says what the health is. It is
    // not reentrant: what is named `...Locked` runs under it.
    private val syncMutex = Mutex()
    private var cursor: Long = 0L
    private var lastFullSync: Long = 0L

    @Volatile
    private var job: Job? = null

    @Volatile
    var synced: Boolean = false
        private set

    @Volatile
    var servingLkg: Boolean = false
        private set

    @Volatile
    var lkgSavedAt: Long? = null
        private set

    @Volatile
    var degraded: String? = null
        private set

    /** Value-free class name of the last failed LKG snapshot write; cleared once a subsequent [persistLkg] succeeds. */
    @Volatile
    var lkgPersistFailure: String? = null
        private set

    @Volatile
    var lastSuccess: Long = 0L
        private set

    /** Why the newest publication of each dataset listed is not served, or its removal not followed. */
    val refused: Map<DatasetName, String> get() = applier.refused
    val appliedCount: Int get() = applier.appliedCount

    /** Total non-fatal [me.ahoo.wow.query.dataset.QueryDatasetListener] commit failures on [datasets]. */
    val commitFailures: Long get() = datasets.commitFailures

    /** Datasets whose latest mutation failed during listener commit, mapped to the failure class name. */
    val failedCommits: Map<DatasetName, String> get() = datasets.failedCommits

    /**
     * Runs the initial startup sync; when the catalog endpoint is unreachable and a valid LKG snapshot exists on disk,
     * applies the LKG snapshot, [degraded] as [DEGRADED_CATALOG_UNREACHABLE]. No other sync comes between the two, and
     * a node that has synced already keeps what it has: the copy may be older.
     */
    @Suppress("TooGenericExceptionCaught") // Cold-start outage falls back to LKG snapshot when present.
    suspend fun initialSync() {
        syncMutex.withLock {
            try {
                syncLocked()
            } catch (cancelled: CancellationException) {
                rethrowIfFatal(cancelled)
                throw cancelled
            } catch (failure: Exception) {
                rethrowIfFatal(failure)
                handleColdStartOutageLocked(failure)
            }
        }
    }

    private suspend fun handleColdStartOutageLocked(failure: Exception) {
        if (synced) {
            logger.warn {
                "Analytics catalog unreachable (${failure.javaClass.name}); the datasets synced before stay served " +
                    "(degraded=$DEGRADED_CATALOG_UNREACHABLE)."
            }
            return
        }
        val store = lkg
        val snapshot = store?.let { runInterruptible(VirtualThreads.dispatcher) { it.load() } }
        if (snapshot != null && snapshot.channel != options.channel) {
            logger.warn(failure) {
                "Analytics catalog unreachable at startup; ignoring LKG snapshot [${store.path}] saved for channel " +
                    "'${snapshot.channel}', which does not match configured channel '${options.channel}' " +
                    "(degraded=$DEGRADED_CATALOG_UNREACHABLE); retrying every ${options.pollInterval}."
            }
            return
        }
        if (snapshot != null) {
            applySnapshot(snapshot)
            servingLkg = true
            lkgSavedAt = snapshot.savedAt
            logger.warn(failure) {
                "Analytics catalog unreachable at startup; serving $appliedCount dataset(s) from LKG " +
                    "[${store.path}] savedAt=${snapshot.savedAt} (degraded=$DEGRADED_CATALOG_UNREACHABLE)."
            }
        } else {
            logger.warn(failure) {
                "Analytics catalog unreachable at startup and no LKG snapshot available " +
                    "(degraded=$DEGRADED_CATALOG_UNREACHABLE); retrying every ${options.pollInterval}."
            }
        }
    }

    /**
     * Polls the catalog feed: in full at first, every `reconcileInterval` and after an answer that did not name each of
     * its datasets, and incrementally otherwise, also where the full feed is due and refused. Returns the changes
     * applied. A failure is thrown, and recorded in [degraded] until a sync succeeds.
     */
    suspend fun sync(): Int = syncMutex.withLock { syncLocked() }

    @Suppress("TooGenericExceptionCaught") // Any failure of a sync is health until one succeeds.
    private suspend fun syncLocked(): Int = try {
        pollFeedLocked()
    } catch (failure: Exception) {
        Fatals.fatalIn(failure)?.let { throw it }
        // The caller's own cancellation is no failure of the catalog's; any other is one.
        currentCoroutineContext().ensureActive()
        degraded = DEGRADED_CATALOG_UNREACHABLE
        throw failure
    }

    private suspend fun pollFeedLocked(): Int {
        val now = clock.millis()
        val due = fullSyncDue(now)
        val all = if (due) fetchAll() else null
        val read = all ?: client.fetch(since = cursor)
        read.requireAnswer(options.channel, full = all != null)
        // Only an answer that names each of its datasets says which are gone, and is one to save: what another leaves
        // out may be saved and, on a node that just started, not applied, so the copy saved stays.
        val incomplete = read.unnamed > 0
        val reconciled = all != null && !incomplete
        // One publication the node does not follow stops neither the rest of the feed nor the sync's bookkeeping (#9804).
        val updates = read.unread.map { PublicationUpdate.Unreadable(it.name, it.reason) } +
            read.feed.datasets.map(::updateOf)
        // Refuse to commit live state if the caller was cancelled while decoding or combining pages.
        currentCoroutineContext().ensureActive()
        val changes = applier.pass(updates, complete = reconciled)
        // Not before all of it is applied: a pass that ended early completes no set.
        partial = !reconciled && (partial || incomplete)
        // The catalog caps its cursor to its own clock, and a change read twice is applied once: so one behind this
        // cursor is taken too. Else a cursor a skewed clock left ahead would hide every change until that time, while
        // the full feed is refused.
        cursor = read.feed.cursor
        // 0 makes the next poll a full one, also after a poll in between that failed.
        if (due || incomplete) lastFullSync = if (reconciled) now else 0L
        lastSuccess = now
        synced = true
        servingLkg = false
        lkgSavedAt = null
        // The full feed is due still when the catalog refused it.
        degraded = if (incomplete) DEGRADED_FEED_INCOMPLETE else DEGRADED_CATALOG_UNREACHABLE.takeIf { lastFullSync == 0L }
        if (reconciled || applier.publications != savedPublications) persistLkg(now)
        return changes
    }

    private fun fullSyncDue(now: Long): Boolean = lastFullSync == 0L ||
        now - lastFullSync >= options.reconcileInterval.toMillis() ||
        applier.awaitsPublication

    /** Every dataset of the feed, or null when the catalog refuses them and the node can go on from its [cursor]. */
    @Suppress("TooGenericExceptionCaught") // Thrown again unless the catalog refused the full feed alone.
    private suspend fun fetchAll(): CatalogFeedReading.Read? = try {
        client.fetch(since = null)
    } catch (failure: Exception) {
        // The copy a node serves may be that of an empty catalog, whose cursor is 0.
        val resumable = synced || servingLkg || cursor > 0L
        if (!resumable || !failure.refusesFeed()) throw failure
        degraded = DEGRADED_CATALOG_UNREACHABLE
        logger.warn { "The analytics catalog refuses its full feed ($failure); asking it for what changed alone." }
        null
    }

    /** Applies the copy saved. One this node does not serve all of stays as it is until a full feed completes the set. */
    private fun applySnapshot(snapshot: LkgSnapshot) {
        val (named, unnamed) = snapshot.datasets.filter { it.status != STATUS_RETIRED }
            .partition { datasetNameOrNull(it.context, it.dataset) != null }
        unnamed.forEach { _ ->
            logger.warn { "An LKG snapshot publication names no valid dataset; it is left out." }
        }
        var whole = unnamed.isEmpty()
        applier.pass(named.map(Publication::savedUpdate), complete = false) { _, outcome ->
            if (outcome == PublicationOutcome.REFUSED || outcome == PublicationOutcome.OWED) whole = false
        }
        if (!whole) partial = true
        // The copy has all of what this node serves: it is written again once that changes.
        savedPublications = applier.publications
        cursor = maxOf(cursor, snapshot.cursor)
    }

    private fun updateOf(publication: Publication): PublicationUpdate = if (publication.status == STATUS_RETIRED) {
        PublicationUpdate.Retired(publication.datasetName)
    } else {
        PublicationUpdate.Published(publication)
    }

    @Suppress("TooGenericExceptionCaught") // LKG write failure must not break live serving.
    private suspend fun persistLkg(now: Long) {
        val store = lkg?.takeUnless { partial } ?: return
        val publications = applier.publications
        // Until it is written: a write that fails is made again at the next sync.
        savedPublications = null
        val snapshot = LkgSnapshot(
            channel = options.channel,
            cursor = cursor,
            savedAt = now,
            datasets = publications,
        )
        try {
            runInterruptible(VirtualThreads.dispatcher) { store.save(snapshot) }
            savedPublications = publications
            lkgPersistFailure = null
        } catch (cancelled: CancellationException) {
            rethrowIfFatal(cancelled)
            throw cancelled
        } catch (failure: Exception) {
            rethrowIfFatal(failure)
            currentCoroutineContext().ensureActive()
            lkgPersistFailure = failure.javaClass.name
            logger.warn(failure) { "Failed to write dataset catalog LKG snapshot to [${store.path}]." }
        }
    }

    private fun rethrowIfFatal(failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
    }

    @Suppress("TooGenericExceptionCaught") // Poll retries on next interval without crashing host.
    private suspend fun pollOnce() {
        try {
            sync()
        } catch (failure: Exception) {
            Fatals.fatalIn(failure)?.let { throw it }
            currentCoroutineContext().ensureActive()
            // The sync recorded it in `degraded`, in its turn: a later one may have succeeded since.
            logger.warn(failure) {
                "Analytics catalog publication sync failed; retrying in ${options.pollInterval}."
            }
        }
    }

    /** Runs the initial sync, then the polls. Another start waits for it, and so does a [stop]. */
    @Synchronized
    override fun start() {
        if (isRunning) return
        runBlocking { initialSync() }
        job = launch(WORKER) {
            delay(options.pollInterval.toMillis())
            withContext(Dispatchers.IO) { pollOnce() }
            true
        }
    }

    @Synchronized
    override fun stop() {
        val activeJob = job
        activeJob?.cancel()
        try {
            (client as? AutoCloseable)?.close()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            Fatals.fatalIn(failure)?.let { throw it }
        }
        if (activeJob != null) {
            runBlocking { withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS) { activeJob.join() } }
        }
        job = null
    }

    override fun close() = stop()

    override fun isRunning(): Boolean = job?.isActive == true

    companion object {
        /** Degraded reason surfaced in status/health when serving LKG, or when the full feed due does not come. */
        const val DEGRADED_CATALOG_UNREACHABLE: String = "catalog-unreachable"

        /**
         * Degraded reason surfaced in status/health when an answer, full or incremental, holds a publication that names
         * no dataset: what it names is served, and nothing it leaves out is removed.
         */
        const val DEGRADED_FEED_INCOMPLETE: String = "catalog-feed-incomplete"

        /** Degraded reason surfaced in health when persisting the LKG snapshot to disk failed. */
        const val DEGRADED_LKG_PERSIST_FAILED: String = "lkg-persist-failed"

        /** Why a dataset whose publication this node cannot read the protection of is unavailable. */
        const val UNREADABLE_PROTECTION: String = PublicationApplier.UNREADABLE_PROTECTION

        /** Why a dataset whose publication this node could not read is unavailable (#10158). */
        const val UNREADABLE_PUBLICATION: String = PublicationApplier.UNREADABLE_PUBLICATION

        const val WORKER: String = "dataset catalog"
        private const val STOP_JOIN_TIMEOUT_MS: Long = 1_000L

        private val logger = KotlinLogging.logger {}
    }
}
