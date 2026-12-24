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

package me.ahoo.wow.spring.boot.query

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.CatalogDatasetPublications
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import org.springframework.context.SmartLifecycle
import java.net.http.HttpClient
import java.time.Clock

/**
 * Host subscriber for the analytics catalog's incremental publication feed (`wow.query.dataset.catalog.*`):
 *
 * - Polls `GET /analytics-catalog/publications` with `ETag`/`If-None-Match` (`304 Not Modified`) and incremental
 *   `since` cursors, running a full reconciliation every `reconcileInterval`.
 * - Persists the active dataset set atomically to `lkgPath` when configured; on cold-start outage loads the LKG
 *   snapshot and surfaces `degraded = "catalog-unreachable"` so queries continue serving without interruption.
 * - Serves a dataset whose publication it cannot read the protection of as unavailable (not at all, when a
 *   dataset listener refuses that too), until one it can read arrives; any other publication it refuses leaves what it served under that name.
 * - Enforces [DatasetPrecedence] (`FILE_FIRST`, `CATALOG_FIRST`, `REJECT_CONFLICT`) against initial file datasets.
 */
@InternalWowApi
class HostDatasetCatalogSubscriber private constructor(
    private val datasets: QueryDatasets,
    private val options: HostDatasetCatalogOptions,
    private val client: CatalogFeedClient,
    private val clock: Clock,
    private val eventStream: CatalogEventStream?,
    private val ownedHttpClient: HttpClient?,
) : SmartLifecycle, AutoCloseable {
    private constructor(
        datasets: QueryDatasets,
        options: HostDatasetCatalogOptions,
        ownedHttpClient: HttpClient?,
        client: CatalogFeedClient?,
        clock: Clock,
        eventStream: CatalogEventStream?,
    ) : this(
        datasets = datasets,
        options = options,
        client = client ?: HttpCatalogFeedClient(options, requireNotNull(ownedHttpClient)),
        clock = clock,
        eventStream = eventStream ?: ownedHttpClient?.takeIf { options.sseEnabled }?.let {
            HttpCatalogEventStream(options, it)
        },
        ownedHttpClient = ownedHttpClient,
    )

    internal constructor(
        datasets: QueryDatasets,
        options: HostDatasetCatalogOptions,
        client: CatalogFeedClient? = null,
        clock: Clock = Clock.systemUTC(),
        eventStream: CatalogEventStream? = null,
    ) : this(
        datasets = datasets,
        options = options,
        ownedHttpClient = if (client == null || (options.sseEnabled && eventStream == null)) {
            HttpClient.newBuilder().connectTimeout(options.requestTimeout).build()
        } else {
            null
        },
        client = client,
        clock = clock,
        eventStream = eventStream,
    )
    private val lkg: DatasetCatalogLkgStore? =
        options.lkgPath?.let { DatasetCatalogLkgStore(DatasetCatalogLkgStore.pathFor(it, options)) }

    // The datasets the files declare, kept: one the catalog's replaced comes back when the catalog's leaves (#9805).
    private val fileDatasets: Map<AggregateType, QueryDataset> = datasets.all.associateBy { it.name }
    private val applied = linkedMapOf<AggregateType, CatalogDatasetPublications.Descriptor>()
    private val refusedByName = linkedMapOf<AggregateType, String>()
    private val skipped = HashSet<AggregateType>()

    // Why each of [applied] refused for its protection is: served unavailable, or not at all, as long as it is applied.
    private val withheld = HashMap<AggregateType, String>()

    // The names served unavailable for a publication this node could not read, none of them applied (#10158).
    private val unreadable = HashSet<AggregateType>()

    // Whether the LKG snapshot misses what was applied last: written again at the next sync.
    private var unsaved = false
    private val syncMutex = Mutex()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)
    private var cursor: Long = 0L
    private var lastEtag: String? = null
    private var lastFullSync: Long = 0L
    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private var sseJob: Job? = null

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

    @Volatile
    var lastSuccess: Long = 0L
        private set

    @Volatile
    var refused: Map<AggregateType, String> = emptyMap()
        private set

    val appliedCount: Int get() = applied.size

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
            handleColdStartOutage(failure)
        }
    }

    private fun handleColdStartOutage(failure: Exception) {
        degraded = DEGRADED_CATALOG_UNREACHABLE
        val store = lkg
        val snapshot = store?.load()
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

    /** Polls the catalog feed (full on first sync or every `reconcileInterval`, incremental otherwise); returns changes applied. */
    suspend fun sync(): Int = syncMutex.withLock {
        val now = clock.millis()
        val full = lastFullSync == 0L || now - lastFullSync >= options.reconcileInterval.toMillis()
        val since = if (full) null else cursor
        val result = client.fetch(since = since, ifNoneMatch = lastEtag)
        if (result is CatalogFeedResult.NotModified) {
            lastSuccess = now
            synced = true
            servingLkg = false
            lkgSavedAt = null
            degraded = null
            if (unsaved) persistLkg(now)
            return@withLock 0
        }
        val updated = result as CatalogFeedResult.Updated
        val changes = applyFeed(updated.feed, updated.unread, full = full)
        cursor = maxOf(cursor, updated.feed.cursor)
        lastEtag = updated.etag
        if (full) lastFullSync = now
        lastSuccess = now
        synced = true
        servingLkg = false
        lkgSavedAt = null
        degraded = null
        if (changes > 0 || full || unsaved) {
            persistLkg(now)
        }
        changes
    }

    private fun applySnapshot(snapshot: CatalogDatasetPublications.LkgSnapshot) {
        snapshot.datasets.forEach { descriptor ->
            if (descriptor.status != CatalogDatasetPublications.STATUS_RETIRED) {
                applyDescriptor(descriptor)
            }
        }
        cursor = maxOf(cursor, snapshot.cursor)
    }

    private fun applyFeed(
        feed: CatalogDatasetPublications.Feed,
        unread: List<UnreadPublication>,
        full: Boolean,
    ): Int {
        var changes = 0
        val seen = HashSet<AggregateType>()
        unread.forEach { publication ->
            seen += publication.name
            if (refuseUnread(publication)) changes++
        }
        for (descriptor in feed.datasets) {
            val name = descriptor.aggregateType
            if (descriptor.status == CatalogDatasetPublications.STATUS_RETIRED) {
                if (removeCatalogDataset(name)) changes++
                continue
            }
            seen += name
            if (applyDescriptor(descriptor)) changes++
        }
        if (full) {
            val vanished = (applied.keys + unreadable).filter { it !in seen }
            vanished.forEach { name -> if (removeCatalogDataset(name)) changes++ }
            if (refusedByName.keys.retainAll(seen + applied.keys)) publishRefused()
        }
        return changes
    }

    private fun applyDescriptor(descriptor: CatalogDatasetPublications.Descriptor): Boolean {
        val name = descriptor.aggregateType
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
        if (applied[name] == descriptor) {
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
        return serve(descriptor)
    }

    /** Serves [descriptor]'s dataset, or refuses it: whether what the node serves changed. */
    private fun serve(descriptor: CatalogDatasetPublications.Descriptor): Boolean {
        val name = descriptor.aggregateType
        try {
            datasets.put(CatalogDatasetPublications.toQueryDataset(descriptor))
        } catch (unreadable: CatalogDatasetPublications.UnreadableProtectionException) {
            return withhold(descriptor, unreadable)
        } catch (refused: IllegalArgumentException) {
            return refuse(name, refused)
        } catch (refused: IllegalStateException) {
            return refuse(name, refused)
        }
        applied[name] = descriptor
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
        applied.remove(name)
        withheld.remove(name)
        unreadable += name
        unsaved = true
        if (datasets[name]?.unavailable == UNREADABLE_PUBLICATION) return false
        val dataset = datasets[name]?.withUnavailable(UNREADABLE_PUBLICATION)
            ?: CatalogDatasetPublications.toUnavailableDataset(
                CatalogDatasetPublications.Descriptor("${name.context}.${name.name}", name.context, name.name),
                UNREADABLE_PUBLICATION,
            )
        return try {
            datasets.put(dataset)
            true
        } catch (refused: IllegalArgumentException) {
            drop(name, refused)
        } catch (refused: IllegalStateException) {
            drop(name, refused)
        }
    }

    /**
     * Refuses [descriptor] because this node cannot read its protection ([unreadable]): what the node served under its
     * name may protect less than the publication asks for, so the name is served unavailable until one it can read
     * arrives. The publication is applied as such, so the LKG snapshot holds it and a restart refuses it again.
     */
    private fun withhold(descriptor: CatalogDatasetPublications.Descriptor, unreadable: RuntimeException): Boolean {
        val name = descriptor.aggregateType
        refuse(name, unreadable)
        val dataset = datasets[name]?.withUnavailable(UNREADABLE_PROTECTION)
            ?: CatalogDatasetPublications.toUnavailableDataset(descriptor, UNREADABLE_PROTECTION)
        val changed = try {
            datasets.put(dataset)
            true
        } catch (refused: IllegalArgumentException) {
            drop(name, refused)
        } catch (refused: IllegalStateException) {
            drop(name, refused)
        }
        // Applied once it is withheld: a sync that failed before tries it again.
        applied[name] = descriptor
        withheld[name] = refusedByName.getValue(name)
        unsaved = true
        return changed
    }

    /** Serves nothing under [name]: the node did not take the unavailable dataset either, for [refusal]. */
    private fun drop(name: AggregateType, refusal: RuntimeException): Boolean {
        logger.warn(refusal) { "Dataset [$name] cannot be served unavailable: it is not served." }
        return datasets.remove(name)
    }

    /**
     * Lists [name]'s publication among the refused, by [refusal] (its conversion's, or a dataset listener's, such as a
     * dataset of an aggregate this node does not host): one publication does not stop the rest of the feed or the
     * sync's bookkeeping (#9804). What the node served under that name stays, but for [withhold].
     */
    private fun refuse(name: AggregateType, refusal: RuntimeException): Boolean {
        val message = "Dataset [$name] of the analytics catalog is refused: ${refusal.message}"
        if (refusedByName.put(name, message) != message) {
            publishRefused()
            logger.warn(refusal) { message }
        }
        return false
    }

    private fun removeCatalogDataset(name: AggregateType): Boolean {
        withheld.remove(name)
        val wasUnreadable = unreadable.remove(name)
        if (applied.remove(name) == null && !wasUnreadable) {
            if (refusedByName.remove(name) != null) publishRefused()
            return false
        }
        if (refusedByName.remove(name) != null) publishRefused()
        // The file's dataset of the same name, which the catalog's replaced (catalog-first), is served again (#9805).
        val file = fileDatasets[name] ?: return datasets.remove(name)
        datasets.put(file)
        return true
    }

    @Suppress("TooGenericExceptionCaught") // LKG write failure must not break live serving.
    private fun persistLkg(now: Long) {
        val store = lkg ?: return
        unsaved = true
        try {
            store.save(
                CatalogDatasetPublications.LkgSnapshot(
                    channel = options.channel,
                    cursor = cursor,
                    savedAt = now,
                    datasets = applied.values.toList(),
                ),
            )
            unsaved = false
        } catch (failure: Exception) {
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
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            degraded = DEGRADED_CATALOG_UNREACHABLE
            logger.warn(failure) {
                "Analytics catalog publication sync failed; retrying in ${options.pollInterval}."
            }
        }
    }

    override fun start() {
        runBlocking { initialSync() }
        val started = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = started
        job = started.launch {
            while (isActive) {
                withTimeoutOrNull(options.pollInterval.toMillis()) { wakeup.receive() }
                pollOnce()
            }
        }
        val stream = eventStream
        if (stream != null) {
            sseJob = started.launch { listenSse(stream) }
        }
    }

    @Suppress("TooGenericExceptionCaught") // SSE disconnect retries with backoff while poll fallback remains active.
    private suspend fun listenSse(stream: CatalogEventStream) {
        val baseDelayMs = options.sseReconnectDelay.toMillis().coerceAtLeast(MIN_BACKOFF_MS)
        val maxDelayMs = maxOf(baseDelayMs, MAX_SSE_RECONNECT_DELAY_MS)
        var backoffMs = baseDelayMs
        while (currentCoroutineContext().isActive) {
            try {
                stream.open().collect {
                    backoffMs = baseDelayMs
                    wakeup.trySend(Unit)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn(failure) {
                    "Analytics catalog SSE stream disconnected; reconnecting in ${backoffMs}ms."
                }
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(maxDelayMs)
        }
    }

    override fun stop() {
        val activeJob = job
        val activeSse = sseJob
        scope?.cancel()
        runCatching { (eventStream as? AutoCloseable)?.close() }
        runCatching { (client as? AutoCloseable)?.close() }
        ownedHttpClient?.let {
            runCatching { it.shutdownNow() }
            runCatching { it.close() }
        }
        if (activeJob != null || activeSse != null) {
            runBlocking {
                withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS) {
                    activeSse?.join()
                    activeJob?.join()
                }
            }
        }
        scope = null
        job = null
        sseJob = null
    }

    override fun close() {
        stop()
    }

    override fun isRunning(): Boolean = job?.isActive == true

    @InternalWowApi
    companion object {
        /** Degraded reason surfaced in status/health when serving LKG or unable to reach the catalog. */
        const val DEGRADED_CATALOG_UNREACHABLE: String = "catalog-unreachable"

        /** Why a dataset whose publication this node cannot read the protection of is unavailable. */
        const val UNREADABLE_PROTECTION: String = "this node cannot read its protection"

        /** Why a dataset whose publication this node could not read is unavailable (#10158). */
        const val UNREADABLE_PUBLICATION: String = "this node cannot read its publication"

        private const val MIN_BACKOFF_MS: Long = 10L
        private const val MAX_SSE_RECONNECT_DELAY_MS: Long = 30_000L
        private const val STOP_JOIN_TIMEOUT_MS: Long = 1_000L

        private val logger = KotlinLogging.logger {}
    }
}
