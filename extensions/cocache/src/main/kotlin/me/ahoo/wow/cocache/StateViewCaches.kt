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

package me.ahoo.wow.cocache

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import me.ahoo.cocache.api.SuspendingVersionedCache
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.core.CacheFailures
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.KeyEncoder
import me.ahoo.cocache.core.Locks
import me.ahoo.cocache.core.SourceLoadTimeoutException
import me.ahoo.cocache.core.SuspendingCacheLoader
import me.ahoo.cocache.core.VersionedCacheSpec
import me.ahoo.cocache.core.policy.CachePolicy
import me.ahoo.cocache.core.policy.LoadPolicy
import me.ahoo.cocache.core.policy.PolicyField
import me.ahoo.cocache.core.policy.RefreshWindow
import me.ahoo.cocache.core.policy.Ttl
import me.ahoo.cocache.core.suspendingVersionedLoader
import me.ahoo.cocache.core.versionedCacheSpec
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.naming.Escapes
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.cocache.api.StateViewCache
import me.ahoo.wow.cocache.api.StateViewUnavailableException
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.read.TenantQueryApi
import me.ahoo.wow.spi.redacted
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.toKotlinDuration

/**
 * The state view caches of a service, one CoCache cache per aggregate type, each holding that type's states as the
 * view [StateView] marks, each at the aggregate's version: what a [StateViewCache] reads, and what the owner's
 * [StateViewWriter] writes after each commit.
 *
 * Everything about a cache follows from its view, the same on the owner and on every reader ([rawSpecOf]):
 * - its name is `wow.<context>.<aggregate>` ([nameOf]), the aggregate the view's `@StateView` names;
 * - its key is the aggregate's [StateKey], stored as `<tenantId>/<id>`, each escaped as the aggregate's ref escapes
 *   them ([textOf]), so no two aggregates share one entry whatever their tenants and ids hold;
 * - its shared value is the owner's raw masked state JSON ([RawStateCodec]), at the aggregate's version: a versioned
 *   cache, so a state is written only over an older one, and a deleted aggregate is a tombstone at its version that no
 *   older state undoes. Each reader projects that JSON into its own `<State>View` on read ([StateViewCodec]);
 * - a miss is read from the owner through [queries], pinned to the key's tenant, as untyped snapshot JSON
 *   (`queries.snapshots(type)`), the query API the host picks ([WowCoCacheAutoConfiguration]): on a default host the
 *   node's queries, in process when the node serves the aggregate, else over HTTP as this service, a batch's misses by
 *   list queries first ([StateViewLoader]). The fill holds CoCache's lease, which the owner's write takes over: a fill
 *   never puts back an older state. An aggregate never created is cached as absent (CoCache's negative cache);
 * - what a miss fills lives for [FILL_TTL] at most, a state, a tombstone and an absence alike, and every local copy of
 *   it ends with it (#10448). Nothing tells a reader whether the owner writes the type's states: where it does not, no
 *   later commit replaces a fill, and only its lifetime ends it. A longer `ttl`, `absent-ttl` or `tombstone-ttl` in the
 *   application's CoCache settings is cut down to it, with one WARN line ([fillLocks]). What the owner writes lives for
 *   the lifetime the owner passes ([writerOf]), which no reader's setting touches;
 * - beside the states it holds one mark for each partition of the log, the last commit the owner wrote there
 *   ([StateViewMarks]), by which the owner's node tells a cache that outlived a restore of its log (#10449), and one
 *   entry of what the owners that write it declare sensitive ([StateViewSensitivities]);
 * - no early refresh (`refreshWindow = off()`): the owner writes every fresh commit's version after it commits, so a
 *   refresh would only read the owner again, over HTTP on a reader. The declaration keeps CoCache's global
 *   `cocache.defaults.cache.refresh-window` off these caches; `cocache.caches.[wow.<context>.<aggregate>].refresh-window`
 *   still turns it on for one, when it is shorter than [FILL_TTL].
 *
 * ## Cross-minor shared cache contract
 * - **Namespace & format**: `wow.<context>.<aggregate>` is permanently bound to Format 1 (percent-escaped
 *   `<tenantId>/<id>` keys, raw masked UTF-8 `WowJson` state JSON values, CoCache 8.x versioned wire protocol). Any
 *   future incompatible value encoding or CoCache major version must move to a new namespace (e.g.,
 *   `wow.v2.<context>.<aggregate>`) rather than sharing `wow.<context>.<aggregate>`. `META-INF/wow/state-views.txt`
 *   remains at `#format 1` within 10.x.
 * - **Additive fields & masking**: additive optional state fields survive the fills of an older minor, because
 *   Redis holds the owner's raw masked JSON. Adding, removing or changing `@Sensitive` on an existing field
 *   changes the state's `sensitivityFingerprint` and never its `schemaFingerprint`. A [StateViewSink] evicts a state
 *   whose record tells another one than its node's Manifest gives, and every state while an owner of another release
 *   writes the cache too ([StateViewSensitivities], under the key `sensitivity`), rather than mask it by the rules of
 *   one of them. What an owner of the earlier release cached before a newer one started stays until it expires or its
 *   aggregate commits, so clear the cache's entries once the last of them stopped.
 * - **Domain enums & polymorphism**: domain enums with `@JsonEnumDefaultValue` degrade to their default constant on
 *   unknown values; adding a constant to a domain enum without `@JsonEnumDefaultValue` or a subtype to `@JsonSubTypes`
 *   requires upgrading readers first. If an older reader still encounters an undecodable cached state, the valid JSON
 *   stays cached (no origin fallback storm) and the decode failure is reported as [StateViewUnavailableException].
 *
 * Each cache is created once, by [factory]: CoCache's starter's (its `CoCacheFactory` bean), which applies the
 * application's CoCache settings to it (`cocache.defaults.cache.*`, `cocache.overrides.cache.*`,
 * `cocache.caches.[wow.<context>.<aggregate>].*`), else one on the runtime alone, which applies none.
 */
class StateViewCaches(private val factory: CoCacheFactory, private val queries: () -> QueryApi) {
    private val caches = ConcurrentHashMap<AggregateType, Typed<*>>()

    /** The cache of the states [viewType] views, created on first use. */
    fun <V : Any> of(viewType: Class<V>): StateViewCache<V> = typed(viewType).reads

    /** The cache of the states [V] views, created on first use. */
    inline fun <reified V : Any> of(): StateViewCache<V> = of(V::class.java)

    /**
     * The writer of the states [viewType] views, each written for [ttl], else for `wow.cocache.ttl`'s default of one
     * hour: never for the cache's own lifetime, which is that of a reader's fill.
     */
    fun <V : Any> writerOf(viewType: Class<V>, ttl: Duration? = null): StateViewWriter<V> = typed(viewType).let {
        StateViewWriter(it.cache, it.codec, ttl ?: WowCoCacheProperties().ttl, it.marks)
    }

    /** Creates the caches of [viewTypes] now: CoCache's starter checks its settings against the caches it knows. */
    fun declare(viewTypes: Collection<Class<*>>) {
        viewTypes.forEach { typed(it) }
    }

    private fun <V : Any> typed(viewType: Class<V>): Typed<V> {
        val type = typeOf(viewType)
        val typed = caches.computeIfAbsent(type) { created(viewType, type) }
        check(typed.viewType == viewType) {
            "The state views ${typed.viewType.name} and ${viewType.name} both view $type: a view is of one aggregate."
        }
        @Suppress("UNCHECKED_CAST")
        return typed as Typed<V>
    }

    /** The one cache of [type], which holds its states under a [StateKey] and what is beside them under a [MetadataKey]. */
    @Suppress("UNCHECKED_CAST") // A cache only encodes a key and hands it to the loader, and both take either.
    private fun <V : Any> created(viewType: Class<V>, type: AggregateType): Typed<V> {
        val cache = create(type)
        val admin = checkNotNull(factory.runtime.admin(cache.name)) { "The runtime knows the cache it created." }
        return Typed(
            viewType,
            cache as SuspendingVersionedCache<StateKey, JsonNode>,
            StateViewMarks(cache as SuspendingVersionedCache<MetadataKey, JsonNode>, admin),
        )
    }

    private fun create(type: AggregateType): SuspendingVersionedCache<Any, JsonNode> {
        val cut = linkedMapOf<String, Any>()
        // Asked at each load: only the created cache knows its timeout, once every layer of its settings is applied.
        val loadTimeout = { factory.runtime.policy(nameOf(type))?.load?.timeout ?: LoadPolicy.DEFAULT_TIMEOUT }
        val cache = factory.create(rawSpecOf(type, loadTimeout, queries), fillLocks(cut)).suspending()
        if (cut.isNotEmpty()) {
            log.warn {
                "The state view cache ${cache.name} does not take its settings $cut as they are: what a reader fills " +
                    "lives for $FILL_TTL at most and without a jitter, and is refreshed ahead only within a shorter " +
                    "window. The owner's writes live for wow.cocache.ttl on the owner."
            }
        }
        return cache
    }

    private class Typed<V : Any>(
        val viewType: Class<V>,
        val cache: SuspendingVersionedCache<StateKey, JsonNode>,
        val marks: StateViewMarks,
    ) {
        val codec: StateViewCodec<V> = StateViewCodec(viewType)
        val reads: StateViewCache<V> = Reads(viewType, cache, codec)
    }

    /**
     * The reads of one cache. It says once, at WARN, when it cannot serve ([reported]), and again only after it served
     * a read since: a reader that falls back on [StateViewUnavailableException] need not log it, and an outage does not
     * flood the log. Each further unavailable read is logged at DEBUG.
     */
    private class Reads<V : Any>(
        private val viewType: Class<V>,
        private val cache: SuspendingVersionedCache<StateKey, JsonNode>,
        private val codec: StateViewCodec<V>,
    ) : StateViewCache<V> {
        override val name: String get() = cache.name

        /** Whether the last read the cache could not serve was reported, and none served since. */
        private val outage = AtomicBoolean()

        override suspend fun get(key: StateKey): V? = served(listOf(key)) { cache.get(key)?.let(codec::viewOf) }

        override suspend fun getAll(keys: Collection<StateKey>): Map<StateKey, V> = served(keys) {
            cache.getAll(keys).mapValues { (_, state) -> codec.viewOf(state) }
        }

        /**
         * [read], whose failure to serve or decode the states as [viewType] is a [StateViewUnavailableException] of all
         * the [keys] asked for, [reported]: the owner's read the loader could not make (when it named only the keys the
         * cache missed, its own failure is the cause), a failure CoCache calls transient
         * ([CacheFailures.isTransient]), its load of the owner that timed out, was refused or cancelled, its backend's
         * read that failed, or a cached JSON payload this minor's [viewType] cannot decode (such as an unknown domain
         * enumeration constant without `@JsonEnumDefaultValue` or an unknown polymorphic subtype). Any other error
         * (such as an owner's non-retryable refusal or a defect in the reading code) is thrown as it is.
         */
        @Suppress("TooGenericExceptionCaught") // CoCache classifies its failures; any other is rethrown as it is.
        private inline fun <T> served(keys: Collection<StateKey>, read: () -> T): T {
            val failure = try {
                return read().also {
                    if (outage.get()) {
                        outage.set(false)
                    }
                }
            } catch (unavailable: StateViewUnavailableException) {
                if (unavailable.keys == keys) {
                    unavailable
                } else {
                    StateViewUnavailableException(
                        keys,
                        "The states $keys in $name cannot be served now: ${unavailable.message}",
                        unavailable,
                    )
                }
            } catch (failure: JacksonException) {
                // By its reason: a codec's own message quotes the state's value it could not read.
                StateViewUnavailableException(
                    keys,
                    "The states $keys in $name cannot be decoded as ${viewType.name}: " +
                        "${FailureReasons.DEFAULT.reasonOf(failure)}.",
                    failure,
                )
            } catch (failure: RuntimeException) {
                if (!CacheFailures.isTransient(failure)) {
                    throw failure
                }
                StateViewUnavailableException(
                    keys,
                    "The states $keys in $name cannot be served now: ${reasonOf(failure)}.",
                    failure,
                )
            }
            throw reported(failure)
        }

        /**
         * The reason of CoCache's [failure], for a message that is logged: its class name alone when the reason would
         * quote a message written for a caller, such as the detail of a problem the owner answered.
         */
        private fun reasonOf(failure: RuntimeException): String {
            val named = generateSequence<Throwable>(failure) { it.cause }.take(1 + FailureReasons.MAX_CAUSES)
            if (named.any { FailureReasons.isForCallers(it) }) return failure.javaClass.name
            return FailureReasons.DEFAULT.reasonOf(failure)
        }

        /**
         * [failure] as it is, logged at WARN when it is the first since the cache last served a read, else at DEBUG. The
         * log takes a copy of it, its causes without their messages whatever they are ([redacted]): one may quote a
         * cached value, or the detail of a problem the owner answered.
         */
        private fun reported(failure: StateViewUnavailableException): StateViewUnavailableException {
            val logged = failure.run { StateViewUnavailableException(keys, message.orEmpty(), cause?.redacted()) }
            logged.stackTrace = failure.stackTrace
            failure.suppressed.forEach { logged.addSuppressed(it.redacted()) }
            if (outage.compareAndSet(false, true)) {
                logger.warn(logged) {
                    "The cache $name cannot serve its states now: ${failure.message} Its readers that fall back do " +
                        "so until it serves again; further failures until then are logged at DEBUG."
                }
            } else {
                logger.debug(logged) { failure.message }
            }
            return failure
        }

        override fun toString(): String = "StateViewCache($name)"

        private companion object {
            val logger = KotlinLogging.logger {}
        }
    }

    companion object {
        private val log = KotlinLogging.logger(StateViewCaches::class.java.name)

        /**
         * The longest a reader's fill lives: ten seconds, as long as CoCache keeps a copy it could not share
         * (`degraded-local-max-age`). It bounds the entry, not its age: the next miss may fill the same version again.
         */
        internal val FILL_TTL: Duration = Duration.ofSeconds(10)

        /** The lifetimes of a fill, exact: a jitter would lengthen half of them. */
        private fun CachePolicy.Builder.fills() {
            ttl = FILL_TTL
            absentTtl = FILL_TTL
            tombstoneTtl = FILL_TTL
            ttlJitter = Duration.ZERO
            refreshWindow = off()
        }

        /**
         * What the application's settings cannot lift: a fill's lifetimes are [FILL_TTL] at most, exact, and a refresh
         * window that is no shorter than them is off, which CoCache would refuse to start with. Each setting cut down
         * is put into [cut], its key to the value that was set.
         */
        private fun fillLocks(cut: MutableMap<String, Any>): Locks {
            fun <T : Any> Locks.Builder.bound(field: PolicyField<T>, bounded: (T) -> T) = constrain(field) { set ->
                bounded(set).also { if (it != set) cut[field.key] = set }
            }
            val longest = Ttl.of(FILL_TTL)
            return Locks.builder("wow-cocache")
                .bound(PolicyField.TTL) { it.min(longest) }
                .bound(PolicyField.ABSENT_TTL) { minOf(it, FILL_TTL) }
                .bound(PolicyField.TOMBSTONE_TTL) { it.min(longest) }
                .bound(PolicyField.TTL_JITTER) { Duration.ZERO }
                .bound(PolicyField.REFRESH_WINDOW) { window ->
                    window.takeIf { (it.toDuration() ?: Duration.ZERO) < FILL_TTL } ?: RefreshWindow.Off
                }
                .build()
        }

        /** The cache of the states of [type]: `wow.<context>.<aggregate>`. */
        fun nameOf(type: AggregateType): String = "wow.$type"

        /** The aggregate type [viewType] views, by its `@StateView`. */
        fun typeOf(viewType: Class<*>): AggregateType = requireNotNull(StateView.typeOf(viewType)) {
            "${viewType.name} is no state view: a StateViewCache reads a generated <State>View, marked @StateView."
        }

        /**
         * The text [key] is stored under: its tenant and its id, each with `%` and `/` percent-escaped ([Escapes]) as
         * the aggregate's ref escapes them, joined by `/`, which is the part of the ref's text after its type. A tenant
         * or an id that holds neither reads as it is. Tenant `a/b` with id `c` is `a%2Fb/c`, tenant `a` with id `b/c`
         * is `a/b%2Fc`.
         */
        internal fun textOf(key: StateKey): String =
            "${Escapes.escaped(key.tenantId, RESERVED)}/${Escapes.escaped(key.id, RESERVED)}"

        /** The characters an aggregate ref's text escapes in a tenant and an id. */
        private const val RESERVED = "%/"

        /**
         * The spec of the shared raw JSON cache of [type]'s states, misses read through [queries] within [loadTimeout],
         * and of the marks beside them ([StateViewMarks]): its keys are [StateKey]s and [MetadataKey]s.
         */
        internal fun rawSpecOf(
            type: AggregateType,
            loadTimeout: () -> Duration = { LoadPolicy.DEFAULT_TIMEOUT },
            queries: () -> QueryApi,
        ): VersionedCacheSpec<Any, JsonNode> =
            versionedCacheSpec(nameOf(type)) {
                keyEncoder = KeyEncoder { key -> if (key is MetadataKey) key.text else textOf(key as StateKey) }
                codec = RawStateCodec
                suspendingVersionedLoader(StatesLoader(StateViewLoader(type, loadTimeout, queries)))
                policy { fills() }
            }
    }
}

/** Loads the [states] of a cache that holds [MetadataKey]s' entries beside them, which have no owner to be read from. */
private class StatesLoader(private val states: StateViewLoader) : SuspendingCacheLoader<Any, Versioned<JsonNode?>> {
    override suspend fun load(key: Any): Versioned<JsonNode?>? = if (key is StateKey) states.load(key) else null

    override suspend fun loadAll(keys: Collection<Any>): Map<Any, Versioned<JsonNode?>> =
        LinkedHashMap<Any, Versioned<JsonNode?>>(states.loadAll(keys.filterIsInstance<StateKey>()))
}

/**
 * Reads the raw masked JSON states of a cache's misses from the aggregate's owner, each at its version: [load] by its
 * untyped state read (`queries.snapshots(type)`), the owner's committed state; [loadAll] by one list query per tenant
 * and [MAX_BATCH] ids, its ids in one `IN`, deleted aggregates included (a snapshot query reads active ones alone
 * unless asked), and by committed states for what the list leaves open. A deleted aggregate is no state at its version
 * (a tombstone no replayed older version undoes), one never created `null` (a negative cache).
 *
 * A list's rows count only when the owner reports that very answer [ReadFreshness.CURRENT]: rows of a read model that
 * is behind, being rebuilt, on a replica or of unknown freshness may be older than the committed state, or not there
 * yet. Each id a current list does not return exactly once, and each id of a list that is not current or that the owner
 * refuses for good, is read as [load] reads it; so an aggregate is never cached as absent only because a list has not
 * seen it. The cache's committed reads share one cap of [COMMITTED_READS] at a time, a batch's and a [load]'s alike.
 * The first of a batch's reads that fails or is cancelled ends the batch: the others in flight are cancelled, and those
 * not begun never start. So does [loadTimeout], the cache's own, for a batch and a [load], its wait for the cap
 * included, from when it starts here. CoCache fails its caller after as long, but lets the load run, or yet start.
 *
 * A list refused for good (such as with a 400, 403, 404 or 409) says nothing of the states: the owner authorizes each
 * state read by itself (`STATE`), under its visibility rules. A state read refused for good is thrown as it is.
 * A snapshot counts only for the aggregate its own ref names, whichever read answers it: one of another type, tenant
 * or id, such as what an owner that fixes the type's tenant answers a reader of another tenant, is never cached under
 * the key asked for. A list's row of that kind leaves its id open, and a state read's is no state.
 *
 * An owner it cannot read is a [StateViewUnavailableException]: the node has no route to it (it neither serves the
 * aggregate nor has a peer's contract of it, or the peer has no address, a [Misuse.State] of the read itself), the
 * owner is unreachable (an I/O failure), its store is unavailable or busy (a [StorageUnavailableException]), or it
 * answers a problem a retry may get past (one it calls retryable, and any 5xx or 429). A list that fails so fails its
 * batch at once: an owner down or without room is not asked again for each id. Any other error is thrown as it is.
 */
internal class StateViewLoader(
    private val type: AggregateType,
    private val loadTimeout: () -> Duration = { LoadPolicy.DEFAULT_TIMEOUT },
    private val queries: () -> QueryApi,
) : SuspendingCacheLoader<StateKey, Versioned<JsonNode?>> {
    /** One is held by each committed read of the cache, a [load]'s and a batch's alike, which may overlap. */
    private val permits = Semaphore(COMMITTED_READS)

    override suspend fun load(key: StateKey): Versioned<JsonNode?>? = timed {
        owned(listOf(key)) {
            snapshots(key.tenantId, listOf(key)).permitted(key.id)
                ?.takeIf { it.matches(key.tenantId, key.id) }
                ?.let { versionedOf(it.state, it.version, it.deleted) }
        }
    }

    override suspend fun loadAll(keys: Collection<StateKey>): Map<StateKey, Versioned<JsonNode?>> =
        if (keys.isEmpty()) emptyMap() else timed { owned(keys) { batch(keys) } }

    private suspend fun <T> timed(read: suspend () -> T): T {
        val limit = loadTimeout()
        return try {
            withTimeout(limit.toKotlinDuration()) { read() }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw SourceLoadTimeoutException(StateViewCaches.nameOf(type), limit)
        }
    }

    private suspend fun batch(keys: Collection<StateKey>): Map<StateKey, Versioned<JsonNode?>> =
        keys.groupBy { it.tenantId }.flatMap { (tenantId, ofTenant) ->
            ofTenant.map { it.id }.distinct().chunked(MAX_BATCH).flatMap { ids ->
                currentCoroutineContext().ensureActive()
                val listed = listed(tenantId, keys, ids)
                val missing = ids.filterNot { it in listed }
                (listed + committed(tenantId, keys, missing)).map { (id, row) ->
                    StateKey(tenantId, id) to versionedOf(row.state, row.version, row.deleted)
                }
            }
        }.toMap()

    /**
     * The snapshots of [ids] one list query answers, by id: none unless the owner reports the answer
     * [ReadFreshness.CURRENT], none when it refuses the query for good, and none of an id it answers more than once, so
     * [committed] reads them. An owner that cannot be reached fails all [keys] of the batch.
     */
    private suspend fun listed(
        tenantId: String,
        keys: Collection<StateKey>,
        ids: List<String>,
    ): Map<String, Snapshot<ObjectNode>> {
        val query = listQuery {
            filter {
                ids(ids)
                deletion(DeletionState.ALL)
            }
            limit(ids.size)
        }
        var freshness: ReadFreshness? = null
        currentCoroutineContext().ensureActive()
        val rows = try {
            snapshots(tenantId, keys, FreshnessListener { freshness = it }).list(query).toList()
        } catch (problem: WowProblemException) {
            if (problem.mayPass) throw problem
            emptyList()
        }
        if (freshness != ReadFreshness.CURRENT) return emptyMap()
        val requested = ids.toSet()
        return rows
            .filter { it.ref.type == type && it.ref.tenantId == tenantId && it.ref.id in requested }
            .groupBy { it.ref.id }
            .filterValues { it.size == 1 }
            .mapValues { (_, answered) -> answered.single() }
    }

    /**
     * The committed snapshots of the [ids] that exist, by id, read as [load] reads them ([permitted]). The workers are
     * awaited, not only joined: a read that cancels itself then fails the batch, where a scope alone would take its id
     * for absent. Its worker cancels the scope first, so no other takes a new id, even before the batch learns of it.
     */
    private suspend fun committed(
        tenantId: String,
        keys: Collection<StateKey>,
        ids: List<String>,
    ): Map<String, Snapshot<ObjectNode>> {
        if (ids.isEmpty()) return emptyMap()
        val states = snapshots(tenantId, keys)
        if (ids.size == 1) {
            val id = ids.single()
            return states.permitted(id)?.takeIf { it.matches(tenantId, id) }?.let { mapOf(id to it) } ?: emptyMap()
        }
        val cursor = AtomicInteger(0)
        val results = ConcurrentHashMap<String, Snapshot<ObjectNode>>()
        coroutineScope {
            val scope = this
            List(minOf(COMMITTED_READS, ids.size)) {
                async {
                    while (true) {
                        ensureActive()
                        val index = cursor.getAndIncrement()
                        if (index >= ids.size) break
                        val id = ids[index]
                        val state = try {
                            states.permitted(id)
                        } catch (cancelled: CancellationException) {
                            scope.cancel(cancelled)
                            throw cancelled
                        }
                        state?.takeIf { it.matches(tenantId, id) }?.let { results[id] = it }
                    }
                }
            }.awaitAll()
        }
        return results
    }

    /** The committed state of [id], read under one of [permits], unless the load was cancelled while it waited. */
    private suspend fun TenantSnapshotQueries<ObjectNode>.permitted(id: String): Snapshot<ObjectNode>? =
        permits.withPermit {
            currentCoroutineContext().ensureActive()
            state(id)
        }

    /** [read] of the owner, a failure to reach it or its store a [StateViewUnavailableException] naming [keys]. */
    private inline fun <T> owned(keys: Collection<StateKey>, read: () -> T): T = try {
        read()
    } catch (unreachable: IOException) {
        throw unavailable(keys, "its owner is unreachable", unreachable)
    } catch (store: StorageUnavailableException) {
        throw unavailable(keys, "its owner's store is unavailable", store)
    } catch (noRoute: Misuse.State) {
        throw unavailable(keys, "the node has no route to their owner", noRoute)
    } catch (problem: WowProblemException) {
        if (!problem.mayPass) throw problem
        throw unavailable(keys, "its owner answered ${problem.status} ${problem.code}", problem)
    }

    /** Whether a retry may get past this problem: one the owner calls retryable, and any 429 or 5xx it answers. */
    private val WowProblemException.mayPass: Boolean
        get() = retryable || status == TOO_MANY_REQUESTS || status >= SERVER_ERROR

    /** Whether this is the snapshot of the aggregate [id] of [tenantId], of the type this loader reads. */
    private fun Snapshot<ObjectNode>.matches(tenantId: String, id: String): Boolean =
        ref.type == type && ref.tenantId == tenantId && ref.id == id

    private fun versionedOf(state: JsonNode, version: Int, deleted: Boolean): Versioned<JsonNode?> =
        Versioned(state.takeUnless { deleted }, version.toLong())

    /**
     * The untyped snapshots of [type] in [tenantId], each query's freshness reported to [listener] when there is one: a
     * [StateViewUnavailableException] naming [keys] when no model of the node nor peer contract it has knows the type.
     */
    private fun snapshots(
        tenantId: String,
        keys: Collection<StateKey>,
        listener: FreshnessListener? = null,
    ): TenantSnapshotQueries<ObjectNode> = try {
        val ofTenant = queriesOf(tenantId)
        (if (listener == null) ofTenant else ofTenant.observing(listener)).snapshots(type)
    } catch (noRoute: IllegalArgumentException) {
        throw unavailable(keys, "the node has no route to their owner", noRoute)
    }

    private fun unavailable(keys: Collection<StateKey>, reason: String, cause: Throwable) =
        StateViewUnavailableException(keys, "The states $keys of $type cannot be read: $reason.", cause)

    /** The queries of the whole tenant [tenantId], which an API that pins no tenant answers a tenant-level caller. */
    private fun queriesOf(tenantId: String): Queries = when (val api = queries()) {
        is TenantQueryApi -> api.tenant(tenantId)
        else -> api.of(Caller.of(tenantId = tenantId, tenantLevel = true))
    }

    override fun toString(): String = "StateViewLoader($type)"

    companion object {
        /** Most ids of one list query (1000, default budget); a lower budget refuses with `wow.query.invalid`. */
        const val MAX_BATCH: Int = 1000

        /** Most committed states one cache reads at a time, single misses and batches together, of the owner. */
        const val COMMITTED_READS: Int = 8

        private const val TOO_MANY_REQUESTS = 429
        private const val SERVER_ERROR = 500
    }
}
