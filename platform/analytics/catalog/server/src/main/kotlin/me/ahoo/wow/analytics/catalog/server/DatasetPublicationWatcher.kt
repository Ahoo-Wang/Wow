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
import kotlinx.coroutines.withContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.client.DecodedPublication
import me.ahoo.wow.analytics.catalog.client.Publication
import me.ahoo.wow.analytics.catalog.client.PublicationCodec
import me.ahoo.wow.analytics.catalog.client.PublicationStorage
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
 *   go on while the catalog's store is down. A publication this node cannot decode is withheld as unavailable (or
 *   removed if putting unavailable also fails) rather than leaving an older version active, and any per-dataset
 *   refusal (for example, a dataset named after one of the node's own aggregates) is logged and recorded in [refused]
 *   without stopping the pass: the other datasets are still applied, full-reconcile removals still run, and the
 *   watermark and [lastSuccess] advance. [synced] says whether one read ever succeeded (the node's readiness),
 *   [lastSuccess] when the last one did, [lastError] why none has since, [lag] how long the newest applied publication
 *   took to be applied.
 * - A change that a listener of [datasets] failed to commit ([QueryDatasets.failedCommits]) is no change applied: the
 *   dataset is recorded in [refused], and put again at every read, whether the read lists it or not, until every
 *   listener follows it. A removal that a listener refused or failed to commit is made again in the same way, unless
 *   the name is served anew first.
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
    /** What this node put: never equal to a publication's target while a listener has not [committed] it, so put again. */
    private data class AppliedPublication(
        val version: Int,
        val tags: Set<String>,
        val withheld: Boolean = false,
        val committed: Boolean = true,
    )

    private val applied = HashMap<DatasetName, AppliedPublication>()
    private val refusedVersions = HashMap<DatasetName, Pair<Int, String>>()

    /** The datasets a listener has yet to commit the put of, each as last read: followed again at every read. */
    private val pendingRows = LinkedHashMap<DatasetName, Snapshot<DatasetState>>()

    /**
     * The datasets to take off this node that a listener refused to, or failed to commit: removed again at every read,
     * unless served anew. Each has what [refusedVersions] lists of it once it left: why it is withheld, or null.
     */
    private val withdrawing = LinkedHashMap<DatasetName, Pair<Int, String>?>()
    private val files: Set<DatasetName> = datasets.all.map { it.name }.toSet()

    /** The [files] whose publication gives way to them, each said once while it does, not at every read. */
    private val shadowing = HashSet<DatasetName>()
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

    /** Datasets whose publication or removal this node refused, by name with the reason, cleared once resolved. */
    @Volatile
    var refused: Map<DatasetName, String> = emptyMap()
        private set

    /** Datasets whose last change a listener failed to commit, by name with the failure's class, never its message. */
    val failedCommits: Map<DatasetName, String> get() = datasets.failedCommits

    /** How many commits of a dataset's change by a listener have failed on this node. */
    val commitFailures: Long get() = datasets.commitFailures

    val synced: Boolean get() = lastSuccess > 0

    /** Seconds since the last read succeeded, NaN before the first. */
    fun syncAge(): Double = if (synced) (clock.millis() - lastSuccess) / MILLIS else Double.NaN

    /**
     * Reads the datasets changed since the last read, or all of them when a reconcile is due; the changes applied. A
     * failure is thrown, and recorded in [lastError] until a read succeeds; a due reconcile that could not be made
     * though the changes were read is recorded alone.
     */
    suspend fun sync(): Int = try {
        syncChanges()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Any failure of a read is health until one succeeds.
        failure: Exception,
    ) {
        rethrowIfFatal(failure)
        lastError = failure.javaClass.name
        throw failure
    }

    private suspend fun syncChanges(): Int {
        val now = clock.millis()
        val due = lastFull == 0L || now - lastFull >= reconcileInterval.toMillis()
        val all = if (due) readAll() else null
        val rows = all ?: DatasetSnapshots.read(queries(), since = watermark).rows
        val attempted = HashSet<DatasetName>()
        var changes = 0
        rows.forEach { row ->
            attempted += nameOf(row.state)
            if (follow(row, now, measured = all == null)) changes++
        }
        changes += retryPending(all, attempted, now)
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
     * Makes the changes again that a listener kept this node from, of the datasets not [attempted] in this pass, and
     * removes what this node put and [all], every dataset there is when it is given, leave out; how many changed.
     */
    private fun retryPending(all: List<Snapshot<DatasetState>>?, attempted: MutableSet<DatasetName>, now: Long): Int {
        val listed = all?.mapTo(HashSet()) { nameOf(it.state) }
        // One that is gone is not put again, but removed below.
        if (listed != null) pendingRows.keys.retainAll(listed)
        var changes = 0
        pendingRows.toList().forEach { (name, row) ->
            if (attempted.add(name) && follow(row, now, measured = false)) changes++
        }
        val gone = LinkedHashMap(withdrawing)
        if (listed != null) applied.keys.filter { it !in listed }.forEach { gone[it] = null }
        gone.forEach { (name, withheld) -> if (name !in attempted && remove(name, withheld)) changes++ }
        // Keep any refused removal of a still-applied dataset, and one a listener did not follow; clear refused
        // entries no longer listed or applied.
        if (listed != null) {
            val kept = listed + applied.keys + withdrawing.keys + datasets.failedCommits.keys
            if (refusedVersions.keys.retainAll(kept)) publishRefused()
        }
        return changes
    }

    /**
     * Follows [row] ([apply]) in place of what its dataset awaited before, and keeps it for the next read while a
     * listener has yet to commit what it put; whether that changed what this node serves.
     */
    private fun follow(row: Snapshot<DatasetState>, now: Long, measured: Boolean): Boolean {
        val name = nameOf(row.state)
        withdrawing.remove(name)
        val changed = apply(row, now, measured)
        if (applied[name]?.committed == false && name !in withdrawing) {
            pendingRows[name] = row
        } else {
            pendingRows.remove(name)
        }
        return changed
    }

    /**
     * Follows [row]: puts the version it serves, or removes it; whether that changed what this node serves. A change
     * an incremental read applies is [measured]: [lag] is how long after its commit it is served. A refusal by this
     * node is logged and recorded in [refused] so the rest of the pass goes on.
     */
    private fun apply(row: Snapshot<DatasetState>, now: Long, measured: Boolean): Boolean {
        val state = row.state
        val name = nameOf(state)
        if (name in files) {
            if (resolveTarget(state) == null) {
                shadowing -= name
            } else if (shadowing.add(name)) {
                logger.warn { "$name comes from a dataset file, which takes precedence over its publication." }
            }
            return false
        }
        if (!state.distribution.targets.catalogHosted) {
            return if (name in applied) {
                remove(name)
            } else {
                clearRefused(name)
                false
            }
        }
        val resolved = resolveTarget(state) ?: return clearOrRemove(name)
        if (applied[name] == resolved.target) {
            clearRefused(name)
            return false
        }
        if (applied[name] == resolved.target.copy(withheld = true)) return false
        return put(
            name = name,
            serving = resolved.artifact,
            target = resolved.target,
            revision = resolved.revision,
            problems = state.problems,
            eventTime = row.lastEventTime,
            now = now,
            measured = measured,
        )
    }

    private data class ResolvedTarget(
        val artifact: DatasetArtifact,
        val target: AppliedPublication,
        val revision: Boolean,
    )

    private fun resolveTarget(state: DatasetState): ResolvedTarget? {
        // A dataset not retired whose `stable` version is served no more is served unavailable.
        val revision = state.status != DatasetStatus.RETIRED && state.serving() == null
        val artifact = state.serving()
            ?: state.resolvedVersion(DatasetDistribution.STABLE_CHANNEL)?.artifact?.takeIf { revision }
            ?: return null
        // Served unavailable as a version of its own, never one a publication has.
        val version = if (revision) -artifact.version else artifact.version
        return ResolvedTarget(artifact, AppliedPublication(version, state.distribution.targets.tags), revision)
    }

    private fun clearOrRemove(name: DatasetName): Boolean = if (name in applied) {
        remove(name)
    } else {
        clearRefused(name)
        false
    }

    private fun put(
        name: DatasetName,
        serving: DatasetArtifact,
        target: AppliedPublication,
        revision: Boolean,
        problems: List<String>,
        eventTime: Long,
        now: Long,
        measured: Boolean,
    ): Boolean {
        var publication: Publication? = null
        val dataset = try {
            val built = PublishedDatasetDescriptors.fromArtifact(
                artifact = serving,
                unavailable = NEEDS_REVISION.takeIf { revision },
                tags = target.tags,
            )
            publication = built
            when (val decoded = PublicationCodec.decode(built)) {
                is DecodedPublication.Servable -> decoded.dataset
                is DecodedPublication.Withheld -> {
                    rethrowIfFatal(decoded.cause)
                    recordRefused(name, target.version, decoded.reason, decoded.cause)
                    return withhold(name, built, target, revision, decoded.protection)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Isolate any build/decode failure so later datasets still sync.
            failure: Exception,
        ) {
            rethrowIfFatal(failure)
            recordRefused(name, target.version, failure)
            return withhold(name, publication, target, revision, protection = false)
        }
        return try {
            datasets.put(dataset)
            datasets.failedCommits[name]?.let { commitFailure ->
                applied[name] = target.copy(committed = false)
                recordRefused(name, target.version, commitFailure, null)
                return false
            }
            applied[name] = target
            clearRefused(name)
            if (revision) {
                logger.warn { "$name needs revision, its queries refused: $problems" }
            } else {
                if (measured) lag = Duration.ofMillis((now - eventTime).coerceAtLeast(0))
                logger.info { "$name serves version ${serving.version} from ${serving.database}.${serving.view}." }
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // One dataset's refusal must not stop the others from syncing.
            failure: Exception,
        ) {
            rethrowIfFatal(failure)
            recordRefused(name, target.version, failure)
            false
        }
    }

    /**
     * Replaces any active dataset under [name] with an unavailable placeholder so the node serves the newest
     * publication or withholds the dataset, falling back to removal if putting the unavailable dataset also fails.
     * If removal itself fails, [applied] keeps the entry and the next read removes it again ([withdrawing]).
     */
    private fun withhold(
        name: DatasetName,
        publication: Publication?,
        target: AppliedPublication,
        revision: Boolean,
        protection: Boolean,
    ): Boolean {
        val unavailableReason = when {
            revision -> NEEDS_REVISION
            protection -> UNREADABLE_PROTECTION
            else -> UNREADABLE_PUBLICATION
        }
        val placeholder = datasets[name]?.withUnavailable(unavailableReason)
            ?: PublicationCodec.unavailable(name, publication?.storage ?: PublicationStorage(), unavailableReason)
        return try {
            datasets.put(placeholder)
            // Refused already, for what cannot be read of it: a listener's failure to follow only has it put again.
            val committed = name !in datasets.failedCommits
            applied[name] = target.copy(withheld = true, committed = committed)
            committed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Fallback to removal when putting the unavailable dataset fails.
            failure: Exception,
        ) {
            rethrowIfFatal(failure)
            val removed = try {
                withdraw(name, withheld = refusedVersions[name])
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // The next read removes what withdrawing keeps.
                removeFailure: Exception,
            ) {
                rethrowIfFatal(removeFailure)
                logger.warn(removeFailure) { "Dataset $name could not be withdrawn after unavailable put failed." }
                false
            }
            logger.warn(failure) { "Dataset $name cannot be served unavailable and has been withdrawn." }
            removed
        }
    }

    /**
     * Takes [name] off this node's datasets; whether it was there and every listener followed. Until every one does,
     * [applied] keeps the entry, and [withdrawing] has the next read remove it again, for the reason it is [withheld].
     */
    private fun withdraw(name: DatasetName, withheld: Pair<Int, String>? = null): Boolean {
        withdrawing[name] = withheld
        val removed = datasets.remove(name)
        if (name in datasets.failedCommits) {
            applied[name] = (applied[name] ?: AppliedPublication(0, emptySet())).copy(committed = false)
            return false
        }
        withdrawing.remove(name)
        applied.remove(name)
        return removed
    }

    /** Removes [name] ([withdraw]). Once it left, it is refused for the reason it is [withheld], or no more. */
    private fun remove(name: DatasetName, withheld: Pair<Int, String>? = null): Boolean = try {
        val removed = withdraw(name, withheld)
        val commitFailure = datasets.failedCommits[name]
        when {
            commitFailure != null -> recordRefused(name, 0, commitFailure, null)
            withheld != null -> recordRefused(name, withheld.first, withheld.second, null)
            else -> clearRefused(name)
        }
        removed
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // One dataset's refusal must not stop the others from syncing.
        failure: Exception,
    ) {
        rethrowIfFatal(failure)
        recordRefused(name, 0, failure)
        false
    }

    private fun recordRefused(name: DatasetName, version: Int, failure: Exception) {
        val reason = failure.message?.takeIf { it.isNotBlank() } ?: failure::class.simpleName.orEmpty()
        recordRefused(name, version, reason, failure)
    }

    private fun recordRefused(name: DatasetName, version: Int, reason: String, cause: Throwable?) {
        val entry = version to reason
        if (refusedVersions[name] != entry) {
            refusedVersions[name] = entry
            publishRefused()
            val detail = when {
                version == 0 -> "removal"
                version < 0 -> "needs-revision version ${-version}"
                else -> "version $version"
            }
            logger.warn(cause) { "Dataset $name ($detail) was refused by this node and skipped: $reason" }
        }
    }

    /** Forgets why [name] was refused, unless a listener has yet to follow its last change. */
    private fun clearRefused(name: DatasetName) {
        if (name !in datasets.failedCommits && refusedVersions.remove(name) != null) {
            publishRefused()
        }
    }

    private fun publishRefused() {
        refused = refusedVersions.mapValues { (_, entry) -> entry.second }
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
                    currentCoroutineContext().ensureActive()
                    rethrowIfFatal(failure)
                    // A cancellation that is not this loop's own too, which sync() lets through unrecorded.
                    lastError = failure.javaClass.name
                    logger.warn(failure) { "The datasets' publications could not be read; tried again in $interval." }
                }
            }
            delay(interval.toMillis())
            true
        }
    }

    @Synchronized
    override fun stop() {
        job?.cancel()
        job = null
    }

    override fun isRunning(): Boolean = job?.isActive == true

    companion object {
        const val WORKER: String = "dataset publications"

        /** Why a dataset that needs revision is unavailable, as its queries are answered: fixed words. */
        const val NEEDS_REVISION: String = "needs revision"

        /** Why a dataset whose latest publication's protection this node cannot read is unavailable: fixed words. */
        const val UNREADABLE_PROTECTION: String = "this node cannot read its protection"

        /** Why a dataset whose latest publication this node cannot read is unavailable: fixed words. */
        const val UNREADABLE_PUBLICATION: String = "this node cannot read its publication"

        /**
         * How far before the newest change seen a read starts, the watcher's and the publication feed's: the clocks of
         * the committing nodes may differ, and an earlier change may become readable later.
         */
        @JvmField
        val CLOCK_MARGIN: Duration = Duration.ofSeconds(30)

        private const val MILLIS = 1000.0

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
