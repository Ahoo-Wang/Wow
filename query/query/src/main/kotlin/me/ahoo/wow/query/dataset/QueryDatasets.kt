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

package me.ahoo.wow.query.dataset

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelProfile
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaSource
import me.ahoo.wow.query.schema.QuerySchemaSourcePriority
import me.ahoo.wow.spi.Fatals
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One change to the [QueryDatasets]: a dataset joined, was replaced by a new declaration, or left.
 *
 * A dataset joins, is replaced or leaves: a change to a set of named entries is one of the three. No case is added
 * within 10.x, so a `when` over it may name every case.
 */
@ExperimentalWowApi
sealed interface QueryDatasetChange {
    /** The dataset the change leaves in place, or the one it removed. */
    val dataset: QueryDataset

    @Poko
    class Added @InternalWowApi constructor(override val dataset: QueryDataset) : QueryDatasetChange {
        companion object {
            /** A [Added] of the given values. */
            @JvmStatic
            fun of(dataset: QueryDataset): Added = Added(dataset)
        }
    }

    @Poko
    class Replaced @InternalWowApi constructor(
        val previous: QueryDataset,
        override val dataset: QueryDataset,
    ) : QueryDatasetChange {
        companion object {
            /** A [Replaced] of the given values. */
            @JvmStatic
            fun of(previous: QueryDataset, dataset: QueryDataset): Replaced = Replaced(previous, dataset)
        }
    }

    @Poko
    class Removed @InternalWowApi constructor(override val dataset: QueryDataset) : QueryDatasetChange {
        companion object {
            /** A [Removed] of the given values. */
            @JvmStatic
            fun of(dataset: QueryDataset): Removed = Removed(dataset)
        }
    }
}

/**
 * Follows the changes of [QueryDatasets]: every listener prepares a change before any commits it, so a listener that
 * cannot follow a dataset that joins or is replaced (a gateway that cannot be built, a name an aggregate takes) refuses
 * it for all of them. None can refuse a [QueryDatasetChange.Removed]: the dataset leaves, and the others follow.
 */
@ExperimentalWowApi
interface QueryDatasetListener {
    /**
     * Refuses [change] by throwing; nothing has changed yet. A refusal of a [QueryDatasetChange.Removed] keeps no
     * dataset: it counts as a failure to commit the removal, which is made again when the name is removed again. A
     * cancellation and a fatal error refuse nothing: they end the change, a removal too, before anything changed.
     */
    fun validate(change: QueryDatasetChange) = Unit

    /**
     * Follows [change], which the datasets already show. Whatever it throws but a fatal error, a cancellation too, is a
     * failure to commit: the change stands, and the other listeners follow it.
     *
     * A [QueryDatasetChange.Removed] may come again: a removal a listener refused or failed to commit is made again for
     * every listener when the name is removed again. So a [QueryDatasetChange.Added] may come for a name whose removal
     * this listener did not follow, and still holds.
     */
    fun apply(change: QueryDatasetChange)

    /**
     * Two-phase Prepare-Commit hook: validates [change] and prepares any fallible state before [QueryDatasets] commits
     * the swap, returning an infallible commit action invoked right after the swap. Defaults to calling [validate]
     * and returning `{ apply(change) }`. What it throws means what it does of [validate].
     */
    fun prepare(change: QueryDatasetChange): () -> Unit {
        validate(change)
        return { apply(change) }
    }
}

/**
 * The runtime catalog of the datasets this node serves: declared in code, read from files
 * ([QueryDatasetFiles]) or registered while the node runs. The schema Catalog, the dataset gateways and the storages
 * follow it through [listen].
 *
 * The engine serving them gives each dataset its source's protection ([QueryDatasetLineage], one-shot
 * [resolveLineage]): lineage resolution runs outside the lock, and mutations commit via two-phase Prepare-Commit. A
 * listener may refuse a dataset that joins or is replaced, and never one that leaves ([remove]).
 */
@ExperimentalWowApi
class QueryDatasets(datasets: Collection<QueryDataset> = emptyList()) {
    /** Each dataset as it is declared. */
    @Volatile
    private var declared: Map<DatasetName, QueryDataset> = datasets.associateBy { it.name }

    /** Each dataset as it is served. */
    @Volatile
    private var byName: Map<DatasetName, QueryDataset> = datasets.associateBy { it.name }
    private val listeners = CopyOnWriteArrayList<QueryDatasetListener>()

    /** Gives a declared dataset its source's protection: identity until [resolveLineage]. */
    @Volatile
    private var lineage: (QueryDataset) -> QueryDataset = IDENTITY

    private val lineageResolved = AtomicBoolean(false)
    private val commitFailuresTotal = AtomicLong(0)
    private val failedCommitsByDataset = ConcurrentHashMap<DatasetName, String>()

    /** The removed datasets whose removal a listener has yet to follow, for [remove] to make again; under the lock. */
    private val unfollowedRemovals = HashMap<DatasetName, QueryDataset>()

    init {
        require(byName.size == datasets.size) { "Datasets must have unique names: ${datasets.map { it.name }}." }
    }

    val all: Collection<QueryDataset>
        get() = byName.values

    /**
     * Total number of non-fatal [QueryDatasetListener] commit-phase failures observed on this registry, a cancellation
     * and a removal refused in the prepare phase included. Commit failures are isolated so remaining listeners still
     * commit, and recorded here and in [failedCommits] so health checks and metrics can inspect them rather than
     * relying on logs alone.
     */
    @InternalWowApi
    val commitFailures: Long
        get() = commitFailuresTotal.get()

    /**
     * Datasets whose most recent mutation suffered a [QueryDatasetListener] commit-phase failure (including a fatal
     * interruption after the swap), or whose removal one refused in the prepare phase, mapped to the value-free
     * failure class name. Cleared for a dataset once a subsequent mutation of it commits cleanly.
     */
    @InternalWowApi
    val failedCommits: Map<DatasetName, String>
        get() = failedCommitsByDataset.toMap()

    operator fun get(name: DatasetName): QueryDataset? = byName[name]

    /** The dataset of [name] as it was put, before its lineage gave it its source's protection. */
    @InternalWowApi
    fun declaredOf(name: DatasetName): QueryDataset? = synchronized(this) { declared[name] }

    /**
     * The dataset of [name] as it was put together with any unfollowed listener failure class, read under the monitor
     * that commits changes so callers never observe a swapped registry before commit failures are recorded.
     */
    @InternalWowApi
    fun stateOf(name: DatasetName): Pair<QueryDataset?, String?> =
        synchronized(this) { declared[name] to failedCommitsByDataset[name] }

    /**
     * Follows every later change; the datasets already here are [all]. Returns an [AutoCloseable] handle whose
     * [AutoCloseable.close] unregisters this listener idempotently.
     */
    fun listen(listener: QueryDatasetListener): AutoCloseable {
        check(this !== NONE) { "QueryDatasets.NONE never changes." }
        listeners += listener
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                listeners.remove(listener)
            }
        }
    }

    /** Adds [dataset]; refused when a dataset of that name is already here, or a listener refuses it. */
    fun add(dataset: QueryDataset) = mutate(dataset) { resolved ->
        require(dataset.name !in byName) { "Dataset [${dataset.name}] is already served." }
        QueryDatasetChange.Added(resolved)
    }

    /** Replaces the dataset of [dataset]'s name with this declaration; refused when there is none. */
    fun replace(dataset: QueryDataset) = mutate(dataset) { resolved ->
        val previous = requireNotNull(byName[dataset.name]) { "Dataset [${dataset.name}] is not served." }
        QueryDatasetChange.Replaced(previous, resolved)
    }

    /** Adds [dataset], or replaces the one of its name. */
    fun put(dataset: QueryDataset) = mutate(dataset) { resolved ->
        byName[dataset.name]?.let { QueryDatasetChange.Replaced(it, resolved) } ?: QueryDatasetChange.Added(resolved)
    }

    /**
     * Removes the dataset of [name], whatever a listener says of it; `false` when there is none. A removal a listener
     * refused or failed to commit ([failedCommits]) is made again, `true` too, until every listener follows it or the
     * name is served anew. A cancellation or a fatal error a listener prepares it with is thrown, and nothing changed.
     */
    fun remove(name: DatasetName): Boolean {
        check(this !== NONE) { "QueryDatasets.NONE never changes." }
        return synchronized(this) {
            val dataset = byName[name] ?: unfollowedRemovals[name] ?: return@synchronized false
            val change = QueryDatasetChange.Removed(dataset)
            commitPrepared(change, prepareRemoval(change), declared - name, byName - name)
            true
        }
    }

    /**
     * One-shot lineage resolver: resolves every currently declared dataset outside the lock and installs [resolve] for
     * every dataset joining afterward. A second call on the same instance is refused.
     */
    @InternalWowApi
    fun resolveLineage(resolve: (QueryDataset) -> QueryDataset) {
        if (this === NONE) return
        check(lineageResolved.compareAndSet(false, true)) {
            "QueryDatasets lineage has already been resolved once."
        }
        var succeeded = false
        try {
            val resolvedCache = HashMap<DatasetName, Pair<QueryDataset, QueryDataset>>()
            while (true) {
                val snapshot = declared
                val resolved = snapshot.mapValues { (name, ds) ->
                    val cached = resolvedCache[name]
                    if (cached != null && cached.first === ds) {
                        cached.second
                    } else {
                        resolve(ds).also { resolvedCache[name] = ds to it }
                    }
                }
                val committed = synchronized(this) {
                    if (declared === snapshot) {
                        byName = resolved
                        lineage = resolve
                        true
                    } else {
                        false
                    }
                }
                if (committed) {
                    succeeded = true
                    return
                }
            }
        } finally {
            if (!succeeded) lineageResolved.set(false)
        }
    }

    /**
     * Resolves [dataset]'s lineage outside the lock, then validates and commits under lock via Prepare-Commit.
     * If [lineage] changes concurrently between resolution and lock acquisition, re-resolves outside the lock.
     */
    private inline fun mutate(dataset: QueryDataset, buildChange: (QueryDataset) -> QueryDatasetChange) {
        check(this !== NONE) { "QueryDatasets.NONE never changes." }
        while (true) {
            val resolver = lineage
            val resolved = resolver(dataset)
            val committed = synchronized(this) {
                if (lineage !== resolver) {
                    false
                } else {
                    val change = buildChange(resolved)
                    val name = dataset.name
                    // Every listener prepares before anything changes: one that refuses it leaves all as it was.
                    val commits = prepareChange(change)
                    commitPrepared(change, commits, declared + (name to dataset), byName + (name to resolved))
                    true
                }
            }
            if (committed) return
        }
    }

    @Suppress("TooGenericExceptionCaught") // Unwrap fatal errors suppressed on a cancellation before rethrowing.
    private fun prepareChange(change: QueryDatasetChange): List<() -> Unit> =
        listeners.toList().map { listener ->
            try {
                listener.prepare(change)
            } catch (failure: Throwable) {
                Fatals.fatalIn(failure)?.let { throw it }
                throw failure
            }
        }

    /**
     * What each listener does of [change], a removal, once it is made. None keeps the dataset: one that refuses it
     * commits by failing with its refusal. A cancellation and a fatal error are no refusal, and pass: the fatal error
     * first, where a cancellation holds one.
     */
    @Suppress("TooGenericExceptionCaught") // A listener may refuse with anything; no refusal keeps a dataset served.
    private fun prepareRemoval(change: QueryDatasetChange.Removed): List<() -> Unit> =
        listeners.toList().map { listener ->
            try {
                listener.prepare(change)
            } catch (cancelled: CancellationException) {
                Fatals.fatalIn(cancelled)?.let { throw it }
                throw cancelled
            } catch (refusal: Throwable) {
                Fatals.fatalIn(refusal)?.let { throw it }
                failingWith(refusal)
            }
        }

    private fun failingWith(refusal: Throwable): () -> Unit = { throw refusal }

    /** The commit of a [change] every listener prepared: swaps the maps, then has each run its part of [commits]. */
    @Suppress("TooGenericExceptionCaught") // Commit phase is infallible; one listener must not block others.
    private fun commitPrepared(
        change: QueryDatasetChange,
        commits: List<() -> Unit>,
        nextDeclared: Map<DatasetName, QueryDataset>,
        nextByName: Map<DatasetName, QueryDataset>,
    ) {
        val name = change.dataset.name
        byName = nextByName
        declared = nextDeclared
        unfollowedRemovals.remove(name)
        var failed: String? = null
        var completed = false
        try {
            for (commit in commits) {
                try {
                    commit()
                } catch (failure: Throwable) {
                    Fatals.fatalIn(failure)?.let { fatal ->
                        if (failed == null) failed = fatal.javaClass.name
                        throw fatal
                    }
                    // A cancellation too: no commit suspends, so it is not the caller's, and the change is made already.
                    commitFailuresTotal.incrementAndGet()
                    if (failed == null) failed = failure.javaClass.name
                    logger.error(failure) { "A QueryDatasetListener failed during commit for $name." }
                }
            }
            completed = true
        } finally {
            if (failed != null) {
                failedCommitsByDataset[name] = failed
                if (change is QueryDatasetChange.Removed && name !in byName) {
                    unfollowedRemovals[name] = change.dataset
                }
            } else if (completed) {
                failedCommitsByDataset.remove(name)
                unfollowedRemovals.remove(name)
            }
        }
    }

    /** The profile of [context]'s model: the dataset's own for [QueryModel.DATASET], the built-in one otherwise. */
    @InternalWowApi
    fun profile(context: QuerySchemaContext): QueryModelProfile? =
        context.ref.dataset?.let { get(it)?.profile } ?: QueryModelProfile.of(context.model)

    /**
     * The schema source of the datasets' fields: a dataset's declaration is the base of its model, as the Manifest is
     * for an aggregate's, and other sources (a bean) may enrich it at a higher priority.
     */
    @InternalWowApi
    val schemaSource: QuerySchemaSource = object : QuerySchemaSource {
        override val priority: Int = QuerySchemaSourcePriority.MANIFEST

        override suspend fun load(context: QuerySchemaContext): List<QuerySchemaDeclaration> =
            listOfNotNull(context.ref.dataset?.let { get(it)?.declaration })
    }

    companion object {
        private val logger = KotlinLogging.logger {}
        private val IDENTITY: (QueryDataset) -> QueryDataset = { it }

        /** No dataset, ever: it refuses every change. */
        @JvmField
        val NONE: QueryDatasets = QueryDatasets(emptyList())
    }
}
