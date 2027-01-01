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
 * - Where the catalog refuses the full feed (its snapshots are rebuilding, say), polls what changed instead, so that
 *   withdrawals still arrive: nothing is removed for being absent, `degraded` stays set and the full feed stays due.
 * - Persists the active dataset set atomically to `lkgPath` when configured; on cold-start outage loads the LKG
 *   snapshot and surfaces `degraded = "catalog-unreachable"` so queries continue serving without interruption.
 * - Serves a dataset whose newest publication cannot be decoded as unavailable (withdrawn if a listener refuses that
 *   too) until a readable publication arrives; a listener refusal on a decoded dataset leaves what was served before.
 *   A withdrawal a listener refuses, or fails to commit, is made again at every sync and is not saved as served.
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

    // Names to stop serving, or to give back to their file, that a listener refused or failed to commit: made again at
    // every sync, which needs no full feed, unless published again; never in LKG snapshots.
    private val withdrawing = LinkedHashSet<DatasetName>()

    // Whether the LKG snapshot misses what was applied last: written again at the next sync.
    private var unsaved = false

    // Whether an answer left out what it did not name, and no full one named all since: such a set is not one to save.
    private var partial = false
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
     * its datasets, and incrementally otherwise, also where the full feed is due and refused ([fetchAll]). Returns the
     * changes applied.
     */
    suspend fun sync(): Int = syncMutex.withLock {
        val now = clock.millis()
        val due = fullSyncDue(now)
        val all = if (due) fetchAll() else null
        val read = all ?: client.fetch(since = cursor)
        requireAnswer(read.feed, full = all != null)
        // Only an answer that names each of its datasets says which are gone, and is one to save: what another leaves
        // out may be saved and, on a node that just started, not applied, so the copy saved stays.
        val incomplete = read.unnamed > 0
        val reconciled = all != null && !incomplete
        partial = !reconciled && (partial || incomplete)
        val changes = applyFeed(read.feed, read.unread, full = reconciled)
        // A full answer's cursor is the newest change there is: one ahead of it, left by a skewed clock, is taken back.
        cursor = if (reconciled) read.feed.cursor else maxOf(cursor, read.feed.cursor)
        // 0 makes the next poll a full one, also after a poll in between that failed.
        if (due || incomplete) lastFullSync = if (reconciled) now else 0L
        lastSuccess = now
        synced = true
        servingLkg = false
        lkgSavedAt = null
        // The full feed is due still when the catalog refused it.
        degraded = if (incomplete) DEGRADED_FEED_INCOMPLETE else DEGRADED_CATALOG_UNREACHABLE.takeIf { lastFullSync == 0L }
        if (changes > 0 || reconciled || unsaved) persistLkg(now)
        changes
    }

    private fun fullSyncDue(now: Long): Boolean = lastFullSync == 0L ||
        now - lastFullSync >= options.reconcileInterval.toMillis() ||
        uncommitted.isNotEmpty()

    /** Every dataset of the feed, or null when the catalog refuses them and the node can go on from its [cursor]. */
    @Suppress("TooGenericExceptionCaught") // Thrown again unless the catalog refused the full feed alone.
    private suspend fun fetchAll(): CatalogFeedReading.Read? = try {
        client.fetch(since = null)
    } catch (failure: Exception) {
        val resumable = synced || cursor > 0L
        if (!resumable || !failure.refusesFeed()) throw failure
        degraded = DEGRADED_CATALOG_UNREACHABLE
        logger.warn { "The analytics catalog refuses its full feed ($failure); asking it for what changed alone." }
        null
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
        val (retired, published) = feed.datasets.partition { it.status == STATUS_RETIRED }
        val seen = HashSet<DatasetName>()
        unread.mapTo(seen) { it.name }
        published.mapTo(seen) { it.datasetName }
        withdrawing.filter { it in seen }.forEach(::publishedAgain)
        unread.forEach { publication -> if (refuseUnread(publication)) changes++ }
        published.forEach { publication -> if (applyPublication(publication)) changes++ }
        val withdrawn = LinkedHashSet(withdrawing)
        retired.mapTo(withdrawn) { it.datasetName }
        if (full) withdrawn += applied.keys + unreadable + uncommitted
        withdrawn.filter { it !in seen }.forEach { name -> if (removeCatalogDataset(name)) changes++ }
        if (full && refusedByName.keys.retainAll(seen + applied.keys + withdrawing + datasets.failedCommits.keys)) {
            publishRefused()
        }
        return changes
    }

    /** Withdraws [name] no more; a removal a listener has yet to follow is its publication's to commit. */
    private fun publishedAgain(name: DatasetName) {
        withdrawing.remove(name)
        unsaved = true
        if (name in datasets.failedCommits) uncommitted.add(name)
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
        changing({ datasets.put(dataset) }) { return refuse(name, it) }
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
        val unread = IllegalArgumentException("its publication does not read: ${publication.reason}")
        if (name in fileDatasets && options.precedence != DatasetPrecedence.CATALOG_FIRST) return refuse(name, unread)
        if (applied.remove(name) != null) unsaved = true
        withheld.remove(name)
        val newlyUnreadable = unreadable.add(name)
        if (name !in datasets.failedCommits && datasets[name]?.unavailable == UNREADABLE_PUBLICATION) {
            return refuse(name, unread)
        }
        val dataset = datasets[name]?.withUnavailable(UNREADABLE_PUBLICATION)
            ?: PublicationCodec.unavailable(name, PublicationStorage(), UNREADABLE_PUBLICATION)
        return holdBack(name, dataset, unread, logIfAbsent = newlyUnreadable) ?: false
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
        val dataset = datasets[name]?.withUnavailable(unavailableReason)
            ?: PublicationCodec.unavailable(name, publication.storage, unavailableReason)
        val changed = holdBack(name, dataset, unreadable, logIfAbsent = true) ?: return false
        // Applied once it is withheld: a sync that failed before tries it again.
        applied[name] = publication
        withheld[name] = refusedByName.getValue(name)
        unsaved = true
        return changed
    }

    /**
     * Serves [dataset], an unavailable one, under [name], or nothing when a listener refuses that too, and lists [why]:
     * whether what the node serves changed. Null when what was served before could not be taken away, or a listener has
     * yet to follow: nothing is applied under [name] then, and the next sync tries it again.
     */
    private fun holdBack(
        name: DatasetName,
        dataset: QueryDataset,
        why: RuntimeException,
        logIfAbsent: Boolean,
    ): Boolean? {
        val changed = changing<Boolean?>({
            datasets.put(dataset)
            true
        }) { drop(name, it, logIfAbsent) }
        val commitFailure = datasets.failedCommits[name]
        if (commitFailure == null) refuse(name, why) else refuseCommitFailure(name, commitFailure)
        if (changed != null && commitFailure == null) {
            uncommitted.remove(name)
            return changed
        }
        if (applied.remove(name) != null) unsaved = true
        withheld.remove(name)
        unreadable.remove(name)
        uncommitted.add(name)
        return null
    }

    /** Serves nothing under [name], whose unavailable dataset is refused for [refusal]; null when that is refused too. */
    private fun drop(name: DatasetName, refusal: RuntimeException, logIfAbsent: Boolean): Boolean? {
        val removed = changing({ datasets.remove(name) }) { refused ->
            logger.warn { "Dataset [$name] can be neither served unavailable nor removed ($refused); retrying next sync." }
            return null
        }
        if (removed || logIfAbsent) {
            logger.warn(refusal) { "Dataset [$name] cannot be served unavailable: it is not served." }
        }
        return removed
    }

    /** What [change] of [datasets] answers, or what [refused] makes of a listener's refusal of it. */
    private inline fun <T> changing(change: () -> T, refused: (RuntimeException) -> T): T = try {
        change()
    } catch (refusal: IllegalArgumentException) {
        refused(refusal)
    } catch (refusal: IllegalStateException) {
        refused(refusal)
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

    /**
     * Withdraws the catalog's dataset of [name]; the file's one it replaced (catalog-first) is served again (#9805).
     * What a listener refuses leaves the dataset as it was. That, and what a listener fails to commit, is made again at
     * the next sync ([withdrawing]), and neither stops the rest of the feed.
     */
    private fun removeCatalogDataset(name: DatasetName): Boolean {
        if (listOf(applied.keys, unreadable, uncommitted, withdrawing).none { name in it }) {
            if (name !in datasets.failedCommits && refusedByName.remove(name) != null) publishRefused()
            return false
        }
        val file = fileDatasets[name]
        val changed = changing({
            if (file == null) {
                datasets.remove(name)
            } else {
                datasets.put(file)
                true
            }
        }) { refused ->
            if (withdrawing.add(name)) unsaved = true
            return refuse(name, refused)
        }
        if (applied.remove(name) != null) unsaved = true
        withheld.remove(name)
        unreadable.remove(name)
        uncommitted.remove(name)
        datasets.failedCommits[name]?.let { commitFailure ->
            withdrawing.add(name)
            return refuseCommitFailure(name, commitFailure)
        }
        withdrawing.remove(name)
        if (refusedByName.remove(name) != null) publishRefused()
        return changed
    }

    @Suppress("TooGenericExceptionCaught") // LKG write failure must not break live serving.
    private suspend fun persistLkg(now: Long) {
        val store = lkg?.takeUnless { partial } ?: return
        unsaved = true
        val snapshot = LkgSnapshot(
            channel = options.channel,
            cursor = cursor,
            savedAt = now,
            datasets = applied.filterKeys { it !in withdrawing }.values.toList(),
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
        const val UNREADABLE_PROTECTION: String = "this node cannot read its protection"

        /** Why a dataset whose publication this node could not read is unavailable (#10158). */
        const val UNREADABLE_PUBLICATION: String = "this node cannot read its publication"

        const val WORKER: String = "dataset catalog"
        private const val STOP_JOIN_TIMEOUT_MS: Long = 1_000L

        private val logger = KotlinLogging.logger {}
    }
}
