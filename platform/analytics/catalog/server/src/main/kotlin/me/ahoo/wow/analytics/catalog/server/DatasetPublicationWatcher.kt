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

@file:OptIn(ExperimentalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.client.PublicationApplier
import me.ahoo.wow.analytics.catalog.client.PublicationOutcome
import me.ahoo.wow.analytics.catalog.client.PublicationUpdate
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import org.springframework.context.SmartLifecycle
import java.time.Clock
import java.time.Duration
import java.util.IdentityHashMap

/**
 * The data plane's view of the datasets' publications (-2): every node of the
 * service runs one, and keeps its [datasets] (the datasets its queries serve) in step with the published versions,
 * read from the datasets' snapshots as trusted code, never on a query's path.
 *
 * - Every [interval] it reads the datasets whose snapshot changed since the newest change it saw (less a margin for
 *   the clocks of the nodes that commit them), and every [reconcileInterval] all of them, which also catches a
 *   dataset that is gone. A version published is queryable on every node within [interval] and one read.
 * - While the snapshots are known to be rebuilding or behind, a read of all of them could miss a dataset that is there.
 *   Before the first success it fails; after it, the node reads what changed instead, removes none for being absent,
 *   says so in [lastError], and reads all of them again at the next read.
 * - A dataset that serves a version on `stable` is put under its name, its version's view as its table; one retired is
 *   removed; one whose `stable` version is served no more ([DatasetState.serves]), as it needs revision, is put
 *   [unavailable][QueryDataset.unavailable], its queries answered `wow.query.dataset-unavailable`, and why is logged. A
 *   dataset of the same name from a dataset file takes precedence: it is left in place.
 * - A failed read is logged and tried again at the next one; the datasets keep the versions they have, so queries
 *   go on while the catalog's store is down. [synced] says whether one read ever succeeded (the node's readiness),
 *   [lastSuccess] when the last one did, [lastError] why none has since, [lag] how long the newest applied publication
 *   took to be applied.
 * - What it read it applies as the nodes that subscribe do ([PublicationApplier]). An unavailable publication, and one
 *   this node cannot decode, is served unavailable, or not at all where a listener of the datasets refuses that, never
 *   as an older version. Any per-dataset refusal (for example, a dataset named after one of the node's own aggregates)
 *   is logged and recorded in [refused] without stopping the pass: the other datasets are still applied,
 *   full-reconcile removals still run, and the watermark and [lastSuccess] advance.
 * - A change that a listener of the datasets has yet to follow ([QueryDatasets.failedCommits]) is no change applied:
 *   the dataset is recorded in [refused], and the change made again at every read, whether the read lists it or not,
 *   until every listener follows it or the datasets accept another in its place. None can keep a dataset from leaving.
 *
 * A node-local subscription of the datasets' state stream would do this without reading the snapshots: 10.x.
 */
@OptIn(InternalWowApi::class)
class DatasetPublicationWatcher(
    private val queries: () -> NodeQueryApi,
    private val datasets: QueryDatasets,
    private val interval: Duration,
    private val reconcileInterval: Duration,
    private val launch: (loop: String, round: suspend () -> Boolean) -> Job,
    private val clock: Clock = Clock.systemUTC(),
) : SmartLifecycle {
    private val applier = PublicationApplier(datasets)
    private val syncMutex = Mutex()
    private var watermark = 0L
    private var lastFull = 0L

    @Volatile
    private var job: Job? = null

    @Volatile
    var lastSuccess: Long = 0L
        private set

    /** The class of the failure that kept the last read from succeeding, never its message; null once one succeeds. */
    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var lag: Duration = Duration.ZERO
        private set

    /**
     * Datasets whose newest publication this node does not serve, by name with the reason, or whose last change a
     * listener has yet to follow, with the failure's class where there is no other; cleared once resolved.
     */
    val refused: Map<DatasetName, String> get() = applier.refused

    /** Datasets whose last change a listener did not follow, by name with the failure's class, never its message. */
    val failedCommits: Map<DatasetName, String> get() = datasets.failedCommits

    /** How many commits of a dataset's change by a listener have failed on this node. */
    val commitFailures: Long get() = datasets.commitFailures

    val synced: Boolean get() = lastSuccess > 0

    /** Seconds since the last read succeeded, NaN before the first. */
    fun syncAge(): Double = if (synced) (clock.millis() - lastSuccess) / MILLIS else Double.NaN

    /**
     * Reads the datasets changed since the last read, or all of them when a reconcile is due; the changes applied. A
     * failure is thrown, and recorded in [lastError] until a read succeeds; a due reconcile that could not be made
     * though the changes were read is recorded alone. One read is made at a time, until what came of it is recorded:
     * the last one to end says what [lastError] is.
     */
    suspend fun sync(): Int = syncMutex.withLock {
        try {
            syncLocked()
        } catch (
            @Suppress("TooGenericExceptionCaught") // Any failure of a read is health until one succeeds.
            failure: Exception,
        ) {
            rethrowIfFatal(failure)
            // The caller's own cancellation is no failure of the read; any other is one.
            currentCoroutineContext().ensureActive()
            lastError = failure.javaClass.name
            throw failure
        }
    }

    private suspend fun syncLocked(): Int {
        val now = clock.millis()
        val due = lastFull == 0L || now - lastFull >= reconcileInterval.toMillis()
        val all = if (due) readAll() else null
        val rows = all ?: DatasetSnapshots.read(queries(), since = watermark).rows
        // The row each update is of: a change made again is of none of this read.
        val read = IdentityHashMap<PublicationUpdate, Snapshot<DatasetState>>()
        val updates = rows.map { row -> updateOf(row.state).also { read[it] = row } }
        val changes = applier.pass(updates, complete = all != null) { update, outcome ->
            if (outcome == PublicationOutcome.SERVED) served(update, read[update], now, measured = all == null)
        }
        // Never past this node's clock, and taken back by a full read: a change dated ahead hides no later one.
        val newest = minOf(rows.maxOfOrNull { it.lastEventTime } ?: 0L, now)
        watermark = if (all != null) newest else maxOf(watermark, newest)
        // 0 keeps the reconcile due.
        if (due) lastFull = if (all != null) now else 0L
        lastSuccess = now
        lastError = if (due && all == null) StorageUnavailableException::class.java.name else null
        return changes
    }

    /** Every dataset; null while some may be missing ([DatasetSnapshots.complete]), once the node has read them all. */
    private suspend fun readAll(): List<Snapshot<DatasetState>>? {
        val read = DatasetSnapshots.read(queries(), since = null)
        if (!synced) read.requireComplete()
        return read.rows.takeIf { read.complete }
    }

    /**
     * What [state] says of its dataset: the publication of the version it serves, unavailable once that is served no
     * more, or that it is retired, where it serves none or this node is not to host it.
     */
    private fun updateOf(state: DatasetState): PublicationUpdate {
        val name = nameOf(state)
        if (!state.distribution.targets.catalogHosted) return PublicationUpdate.Retired(name)
        val serving = state.serving()
        // A dataset not retired whose `stable` version is served no more is served unavailable.
        val revision = serving == null && state.status != DatasetStatus.RETIRED
        val artifact = serving
            ?: state.resolvedVersion(DatasetDistribution.STABLE_CHANNEL)?.artifact?.takeIf { revision }
            ?: return PublicationUpdate.Retired(name)
        val unavailableReason = NEEDS_REVISION.takeIf { revision }
        return try {
            PublicationUpdate.Published(
                PublishedDatasetDescriptors.fromArtifact(
                    artifact = artifact,
                    unavailable = unavailableReason,
                    tags = state.distribution.targets.tags,
                ),
            )
        } catch (cancelled: CancellationException) {
            rethrowIfFatal(cancelled)
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // One artifact that makes no publication stops no other dataset.
            failure: Exception,
        ) {
            rethrowIfFatal(failure)
            PublicationUpdate.Unreadable(
                name = name,
                reason = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.name,
                unavailable = unavailableReason ?: UNREADABLE_PUBLICATION,
                cause = failure,
            )
        }
    }

    /**
     * Says what [update] has this node serve. One of a [row] that an incremental read brought is [measured]: [lag] is
     * how long after its commit it is served.
     */
    private fun served(update: PublicationUpdate, row: Snapshot<DatasetState>?, now: Long, measured: Boolean) {
        val publication = (update as? PublicationUpdate.Published)?.publication ?: return
        if (publication.unavailable != null) {
            val problems = row?.state?.problems.orEmpty()
            logger.warn { "${update.name} needs revision, its queries refused: $problems" }
            return
        }
        if (measured && row != null) lag = Duration.ofMillis((now - row.lastEventTime).coerceAtLeast(0))
        logger.info {
            "${update.name} serves version ${publication.catalogVersion} from ${publication.storage.table}."
        }
    }

    private fun rethrowIfFatal(failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
    }

    @Synchronized
    override fun start() {
        if (isRunning) return
        job = launch(WORKER) {
            withContext(Dispatchers.IO) {
                try {
                    sync()
                } catch (
                    @Suppress("TooGenericExceptionCaught") // Any failure of a read is tried again at the next.
                    failure: Exception,
                ) {
                    rethrowIfFatal(failure)
                    currentCoroutineContext().ensureActive()
                    // The sync recorded it in `lastError`, in its turn: a later one may have succeeded since.
                    logger.warn(failure) { "The datasets' publications could not be read; tried again in $interval." }
                }
            }
            delay(interval.toMillis())
            true
        }
    }

    @Synchronized
    override fun stop() {
        val activeJob = job
        job = null
        activeJob?.cancel()
        if (activeJob != null) {
            runBlocking { withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS) { activeJob.join() } }
        }
    }

    override fun isRunning(): Boolean = job?.isActive == true

    companion object {
        const val WORKER: String = "dataset publications"

        /** Why a dataset that needs revision is unavailable, as its queries are answered: fixed words. */
        const val NEEDS_REVISION: String = "needs revision"

        /** Why a dataset whose latest publication's protection this node cannot read is unavailable: fixed words. */
        const val UNREADABLE_PROTECTION: String = PublicationApplier.UNREADABLE_PROTECTION

        /** Why a dataset whose latest publication this node cannot read is unavailable: fixed words. */
        const val UNREADABLE_PUBLICATION: String = PublicationApplier.UNREADABLE_PUBLICATION

        /**
         * How far before the newest change seen a read starts, the watcher's and the publication feed's: the clocks of
         * the committing nodes may differ, and an earlier change may become readable later.
         */
        @JvmField
        val CLOCK_MARGIN: Duration = Duration.ofSeconds(30)

        private const val MILLIS = 1000.0
        private const val STOP_JOIN_TIMEOUT_MS: Long = 1_000L

        private val logger = KotlinLogging.logger {}

        private fun nameOf(state: DatasetState): DatasetName = DatasetName.of(state.context, state.name)

        /**
         * The dataset a query node serves for [artifact]: its version's view, its scope, its fields' protection, which
         * the catalog compiled from its sources' (`QueryDatasetLineage.DECLARED`), read from its publication.
         */
        fun datasetOf(artifact: DatasetArtifact, tags: Set<String> = emptySet()): QueryDataset =
            PublishedDatasetDescriptors.toQueryDataset(
                PublishedDatasetDescriptors.fromArtifact(artifact, tags = tags),
            )
    }
}
