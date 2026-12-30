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
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.VirtualThreads
import org.springframework.context.SmartLifecycle
import java.time.Clock

/**
 * A node's subscription to the analytics catalog's publication feed (`wow.query.dataset.catalog.*`):
 *
 * - Polls `GET /analytics-catalog/publications` with incremental `since` cursors, running a full reconciliation every
 *   `reconcileInterval`.
 * - Persists the active dataset set atomically to `lkgPath` when configured; on cold-start outage loads the LKG
 *   snapshot and surfaces `degraded = "catalog-unreachable"` so queries continue serving without interruption.
 * - Serves a dataset whose newest publication cannot be decoded as unavailable (withdrawn if a listener refuses that
 *   too) until a readable publication arrives; a listener refusal on a decoded dataset leaves what was served before.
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

    // The datasets the files declare, kept: one the catalog's replaced comes back when the catalog's leaves (#9805).
    private val fileDatasets: Map<DatasetName, QueryDataset> = datasets.all.associateBy { it.name }
    private val applied = linkedMapOf<DatasetName, Publication>()
    private val refusedByName = linkedMapOf<DatasetName, String>()
    private val skipped = HashSet<DatasetName>()

    // Why each of [applied] refused for its protection is: served unavailable, or not at all, as long as it is applied.
    private val withheld = HashMap<DatasetName, String>()

    // The names served unavailable for a publication this node could not read, none of them applied (#10158).
    private val unreadable = HashSet<DatasetName>()

    // Names this subscriber put into [datasets] whose listener commit failed: retried on the next sync and still
    // eligible for retirement/file restoration, while omitted from [applied] and LKG snapshots (#11582).
    private val uncommitted = HashSet<DatasetName>()

    // Whether the LKG snapshot misses what was applied last: written again at the next sync.
    private var unsaved = false
    private val syncMutex = Mutex()
    private var cursor: Long = 0L
    private var lastFullSync: Long = 0L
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

    @Volatile
    var refused: Map<DatasetName, String> = emptyMap()
        private set

    val appliedCount: Int get() = applied.size

    /** Total non-fatal [me.ahoo.wow.query.dataset.QueryDatasetListener] commit failures on [datasets]. */
    val commitFailures: Long get() = datasets.commitFailures

    /** Datasets whose latest mutation failed during listener commit, mapped to the failure class name. */
    val failedCommits: Map<DatasetName, String> get() = datasets.failedCommits

    /**
     * Runs the initial startup sync; when the catalog endpoint is unreachable and a valid LKG snapshot exists on disk,
     * applies the LKG snapshot and marks [degraded] as [DEGRADED_CATALOG_UNREACHABLE].
     */
    @Suppress("TooGenericExceptionCaught") // Cold-start outage falls back to LKG snapshot when present.
    suspend fun initialSync() {
        try {
            sync()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Fatals.fatalIn(failure)?.let { throw it }
            handleColdStartOutage(failure)
        }
    }

    private suspend fun handleColdStartOutage(failure: Exception) {
        degraded = DEGRADED_CATALOG_UNREACHABLE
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
                "Analytics catalog unreachable at startup; serving ${applied.size} dataset(s) from LKG " +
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
     * its datasets, and incrementally otherwise. Returns the changes applied.
     */
    suspend fun sync(): Int = syncMutex.withLock {
        val now = clock.millis()
        val full = lastFullSync == 0L ||
            now - lastFullSync >= options.reconcileInterval.toMillis() ||
            uncommitted.isNotEmpty()
        val since = if (full) null else cursor
        val read = client.fetch(since = since)
        requireAnswer(read.feed, full)
        // Only an answer that names each of its datasets says which are gone, and is one to save: what another leaves
        // out may be saved and, on a node that just started, not applied, so the copy saved stays.
        val incomplete = read.unnamed > 0
        val reconciled = full && !incomplete
        val changes = applyFeed(read.feed, read.unread, full = reconciled)
        cursor = maxOf(cursor, read.feed.cursor)
        // 0 makes the next poll a full one, also after a poll in between that failed.
        lastFullSync = when {
            incomplete -> 0L
            full -> now
            else -> lastFullSync
        }
        lastSuccess = now
        synced = true
        servingLkg = false
        lkgSavedAt = null
        degraded = DEGRADED_FEED_INCOMPLETE.takeIf { incomplete }
        val shouldPersist = changes > 0 || reconciled || unsaved
        if (!incomplete && shouldPersist) persistLkg(now)
        changes
    }

    /** Refuses [feed] when it answers for another channel than the node's, or in part when all was asked for ([full]). */
    private fun requireAnswer(feed: PublicationFeed, full: Boolean) {
        check(feed.channel == options.channel) {
            "The analytics catalog's feed is of another channel than '${options.channel}'."
        }
        check(!full || !feed.incremental) {
            "The analytics catalog's feed is incremental, where the node asked for every dataset."
        }
    }

    private fun applySnapshot(snapshot: LkgSnapshot) {
        snapshot.datasets.forEach { publication ->
            if (publication.status != STATUS_RETIRED) {
                if (datasetNameOrNull(publication.context, publication.dataset) == null) {
                    logger.warn { "An LKG snapshot publication names no valid dataset; it is left out." }
                } else {
                    applyPublication(publication)
                }
            }
        }
        cursor = maxOf(cursor, snapshot.cursor)
    }

    private fun applyFeed(feed: PublicationFeed, unread: List<UnreadPublication>, full: Boolean): Int {
        var changes = 0
        val seen = HashSet<DatasetName>()
        unread.forEach { publication ->
            seen += publication.name
            if (refuseUnread(publication)) changes++
        }
        for (publication in feed.datasets) {
            val name = publication.datasetName
            if (publication.status == STATUS_RETIRED) {
                if (removeCatalogDataset(name)) changes++
                continue
            }
            seen += name
            if (applyPublication(publication)) changes++
        }
        if (full) {
            val vanished = (applied.keys + unreadable + uncommitted).filter { it !in seen }
            vanished.forEach { name -> if (removeCatalogDataset(name)) changes++ }
            if (refusedByName.keys.retainAll(seen + applied.keys + datasets.failedCommits.keys)) publishRefused()
        }
        return changes
    }

    private fun applyPublication(publication: Publication): Boolean {
        val name = publication.datasetName
        if (name in fileDatasets) {
            when (options.precedence) {
                DatasetPrecedence.FILE_FIRST -> {
                    // Said once while it stands, not at every poll.
                    if (skipped.add(name)) {
                        logger.warn {
                            "Dataset [$name] is declared in dataset files (precedence=file-first); skipping catalog " +
                                "publication."
                        }
                    }
                    return false
                }
                DatasetPrecedence.REJECT_CONFLICT -> {
                    // A refusal is an outcome of the sync, listed among the refused: the rest of the feed and the
                    // sync's bookkeeping go on (#9804).
                    val message = "Dataset [$name] is declared both in dataset files and in the analytics catalog " +
                        "(wow.query.dataset.precedence=reject-conflict)."
                    if (refusedByName.put(name, message) != message) {
                        publishRefused()
                        logger.warn { "$message The catalog's publication is refused; the file's dataset is served." }
                    }
                    return false
                }
                DatasetPrecedence.CATALOG_FIRST -> Unit
            }
        }
        if (applied[name] == publication && name !in datasets.failedCommits) {
            val reason = withheld[name]
            if (reason != null) {
                // Refused still, whatever was refused under its name since.
                if (refusedByName.put(name, reason) != reason) publishRefused()
                return false
            }
            if (datasets[name] != null) {
                if (refusedByName.remove(name) != null) publishRefused()
                return false
            }
        }
        return serve(publication)
    }

    /** Serves [publication]'s dataset, or withholds/refuses it: whether what the node serves changed. */
    private fun serve(publication: Publication): Boolean =
        when (val decoded = PublicationCodec.decode(publication)) {
            is DecodedPublication.Servable -> put(publication, decoded.dataset)
            is DecodedPublication.Withheld -> {
                Fatals.fatalIn(decoded.cause)?.let { throw it }
                withhold(
                    publication,
                    decoded.cause as? RuntimeException ?: IllegalArgumentException(decoded.reason, decoded.cause),
                    protection = decoded.protection,
                )
            }
        }

    private fun put(publication: Publication, dataset: QueryDataset): Boolean {
        val name = publication.datasetName
        try {
            datasets.put(dataset)
        } catch (refused: IllegalArgumentException) {
            return refuse(name, refused)
        } catch (refused: IllegalStateException) {
            return refuse(name, refused)
        }
        datasets.failedCommits[name]?.let { commitFailure ->
            if (applied.remove(name) != null) unsaved = true
            withheld.remove(name)
            unreadable.remove(name)
            uncommitted.add(name)
            return refuseCommitFailure(name, commitFailure)
        }
        uncommitted.remove(name)
        applied[name] = publication
        withheld.remove(name)
        unreadable.remove(name)
        if (refusedByName.remove(name) != null) publishRefused()
        return true
    }

    /**
     * Refuses [publication], which this node could not read (#10158): it is listed, and its name is served unavailable,
     * as one whose protection the node cannot read is, since what was served under it may protect less than the
     * publication asks for. Nothing of it is applied, so a publication the node reads, the one before it included,
     * serves the name again. A file's dataset the catalog does not replace stays served.
     */
    private fun refuseUnread(publication: UnreadPublication): Boolean {
        val name = publication.name
        // Under file-first the file's dataset is served and the catalog's publication skipped, read or not.
        if (name in fileDatasets && options.precedence == DatasetPrecedence.FILE_FIRST) return false
        refuse(name, IllegalArgumentException("its publication does not read: ${publication.reason}"))
        if (name in fileDatasets && options.precedence != DatasetPrecedence.CATALOG_FIRST) return false
        if (applied.remove(name) != null) unsaved = true
        withheld.remove(name)
        val newlyUnreadable = unreadable.add(name)
        if (name !in datasets.failedCommits && datasets[name]?.unavailable == UNREADABLE_PUBLICATION) return false
        val dataset = datasets[name]?.withUnavailable(UNREADABLE_PUBLICATION)
            ?: PublicationCodec.unavailable(name, PublicationStorage(), UNREADABLE_PUBLICATION)
        return try {
            datasets.put(dataset)
            if (name in datasets.failedCommits) {
                unreadable.remove(name)
                uncommitted.add(name)
                return false
            }
            uncommitted.remove(name)
            true
        } catch (refused: IllegalArgumentException) {
            uncommitted.remove(name)
            drop(name, refused, newlyUnreadable)
        } catch (refused: IllegalStateException) {
            uncommitted.remove(name)
            drop(name, refused, newlyUnreadable)
        }
    }

    /**
     * Withholds [publication] because this node cannot decode it ([unreadable]): the node serves the newest publication
     * or withholds the dataset as unavailable until a readable publication arrives, reporting [UNREADABLE_PROTECTION]
     * when [protection] failed and [UNREADABLE_PUBLICATION] otherwise. The publication is applied as such so the LKG
     * snapshot persists the withheld state across restarts.
     */
    private fun withhold(publication: Publication, unreadable: RuntimeException, protection: Boolean): Boolean {
        val name = publication.datasetName
        val unavailableReason = if (protection) UNREADABLE_PROTECTION else UNREADABLE_PUBLICATION
        refuse(name, unreadable)
        val dataset = datasets[name]?.withUnavailable(unavailableReason)
            ?: PublicationCodec.unavailable(name, publication.storage, unavailableReason)
        val changed = try {
            datasets.put(dataset)
            if (name in datasets.failedCommits) {
                if (applied.remove(name) != null) unsaved = true
                withheld.remove(name)
                uncommitted.add(name)
                return false
            }
            uncommitted.remove(name)
            true
        } catch (refused: IllegalArgumentException) {
            drop(name, refused, logIfAbsent = true)
        } catch (refused: IllegalStateException) {
            drop(name, refused, logIfAbsent = true)
        }
        if (name in datasets.failedCommits) {
            if (applied.remove(name) != null) unsaved = true
            withheld.remove(name)
            uncommitted.remove(name)
            return false
        }
        // Applied once it is withheld: a sync that failed before tries it again.
        applied[name] = publication
        withheld[name] = refusedByName.getValue(name)
        unsaved = true
        return changed
    }

    /** Serves nothing under [name]: the node did not take the unavailable dataset either, for [refusal]. */
    private fun drop(name: DatasetName, refusal: RuntimeException, logIfAbsent: Boolean): Boolean {
        val removed = datasets.remove(name)
        if (removed || logIfAbsent) {
            logger.warn(refusal) { "Dataset [$name] cannot be served unavailable: it is not served." }
        }
        return removed
    }

    /**
     * Lists [name]'s publication among the refused, by [refusal] (decode failure or a dataset listener's refusal, such
     * as a dataset of an aggregate this node does not host): one publication does not stop the rest of the feed or the
     * sync's bookkeeping (#9804). Listener refusals on a decoded dataset leave the previously served version; decode
     * failures withhold the dataset via [withhold].
     */
    private fun refuse(name: DatasetName, refusal: RuntimeException): Boolean {
        val message = "Dataset [$name] of the analytics catalog is refused: ${refusal.message}"
        if (refusedByName.put(name, message) != message) {
            publishRefused()
            logger.warn(refusal) { message }
        }
        return false
    }

    private fun refuseCommitFailure(name: DatasetName, failureClass: String): Boolean {
        if (refusedByName.put(name, failureClass) != failureClass) {
            publishRefused()
            logger.warn { "Dataset [$name] failed during listener commit ($failureClass); retrying on next sync." }
        }
        return false
    }

    private fun removeCatalogDataset(name: DatasetName): Boolean {
        withheld.remove(name)
        val wasUnreadable = unreadable.remove(name)
        val wasUncommitted = uncommitted.remove(name)
        if (applied.remove(name) == null && !wasUnreadable && !wasUncommitted) {
            if (name !in datasets.failedCommits && refusedByName.remove(name) != null) publishRefused()
            return false
        }
        if (refusedByName.remove(name) != null) publishRefused()
        // The file's dataset of the same name, which the catalog's replaced (catalog-first), is served again (#9805).
        val file = fileDatasets[name]
        val changed = if (file == null) {
            datasets.remove(name)
        } else {
            datasets.put(file)
            true
        }
        datasets.failedCommits[name]?.let { commitFailure ->
            if (file != null) uncommitted.add(name)
            refuseCommitFailure(name, commitFailure)
            return false
        }
        return changed
    }

    @Suppress("TooGenericExceptionCaught") // LKG write failure must not break live serving.
    private suspend fun persistLkg(now: Long) {
        val store = lkg ?: return
        unsaved = true
        val snapshot = LkgSnapshot(
            channel = options.channel,
            cursor = cursor,
            savedAt = now,
            datasets = applied.values.toList(),
        )
        try {
            runInterruptible(VirtualThreads.dispatcher) { store.save(snapshot) }
            unsaved = false
            lkgPersistFailure = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Fatals.fatalIn(failure)?.let { throw it }
            currentCoroutineContext().ensureActive()
            lkgPersistFailure = failure.javaClass.name
            logger.warn(failure) { "Failed to write dataset catalog LKG snapshot to [${store.path}]." }
        }
    }

    private fun publishRefused() {
        refused = LinkedHashMap(refusedByName)
    }

    @Suppress("TooGenericExceptionCaught") // Poll retries on next interval without crashing host.
    private suspend fun pollOnce() {
        try {
            sync()
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            Fatals.fatalIn(failure)?.let { throw it }
            degraded = DEGRADED_CATALOG_UNREACHABLE
            logger.warn(failure) {
                "Analytics catalog publication sync failed; retrying in ${options.pollInterval}."
            }
        }
    }

    override fun start() {
        if (isRunning) return
        runBlocking { initialSync() }
        job = launch(WORKER) {
            delay(options.pollInterval.toMillis())
            withContext(Dispatchers.IO) { pollOnce() }
            true
        }
    }

    override fun stop() {
        val activeJob = job
        activeJob?.cancel()
        try {
            (client as? AutoCloseable)?.close()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            Fatals.fatalIn(failure)?.let { throw it }
        }
        if (activeJob != null) {
            runBlocking {
                withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS) {
                    activeJob.join()
                }
            }
        }
        job = null
    }

    override fun close() {
        stop()
    }

    override fun isRunning(): Boolean = job?.isActive == true

    companion object {
        /** Degraded reason surfaced in status/health when serving LKG or unable to reach the catalog. */
        const val DEGRADED_CATALOG_UNREACHABLE: String = "catalog-unreachable"

        /**
         * Degraded reason surfaced in status/health when an answer, full or incremental, holds a publication that names
         * no dataset: what it names is served, and nothing it leaves out is removed.
         */
        const val DEGRADED_FEED_INCOMPLETE: String = "catalog-feed-incomplete"

        /** Degraded reason surfaced in health when persisting the LKG snapshot to disk failed. */
        const val DEGRADED_LKG_PERSIST_FAILED: String = "lkg-persist-failed"

        /** Why a dataset whose publication this node cannot read the protection of is unavailable. */
        const val UNREADABLE_PROTECTION: String = "this node cannot read its protection"

        /** Why a dataset whose publication this node could not read is unavailable (#10158). */
        const val UNREADABLE_PUBLICATION: String = "this node cannot read its publication"

        const val WORKER: String = "dataset catalog"
        private const val STOP_JOIN_TIMEOUT_MS: Long = 1_000L

        private val logger = KotlinLogging.logger {}
    }
}
