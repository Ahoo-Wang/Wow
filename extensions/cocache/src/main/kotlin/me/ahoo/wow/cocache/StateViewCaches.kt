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
import kotlinx.coroutines.flow.toList
import me.ahoo.cocache.api.SuspendingVersionedCache
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.core.CacheFailures
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.KeyEncoder
import me.ahoo.cocache.core.Locks
import me.ahoo.cocache.core.SuspendingCacheLoader
import me.ahoo.cocache.core.VersionedCacheSpec
import me.ahoo.cocache.core.policy.CachePolicy
import me.ahoo.cocache.core.policy.PolicyField
import me.ahoo.cocache.core.policy.RefreshWindow
import me.ahoo.cocache.core.policy.Ttl
import me.ahoo.cocache.core.suspendingVersionedLoader
import me.ahoo.cocache.core.versionedCacheSpec
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.naming.Escapes
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.cocache.api.StateViewCache
import me.ahoo.wow.cocache.api.StateViewUnavailableException
import me.ahoo.wow.spi.read.TenantQueryApi
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The state view caches of a service, one CoCache cache per aggregate type, each holding that type's states as the
 * view [StateView] marks, each at the aggregate's version: what a [StateViewCache] reads, and what the owner's
 * [StateViewWriter] writes after each commit.
 *
 * Everything about a cache follows from its view, the same on the owner and on every reader ([rawSpecOf], [specOf]):
 * - its name is `wow.<context>.<aggregate>` ([nameOf]), the aggregate the view's `@StateView` names;
 * - its key is the aggregate's [StateKey], stored as `<tenantId>/<id>`, each escaped as the aggregate's ref escapes
 *   them ([textOf]), so no two aggregates share one entry whatever their tenants and ids hold;
 * - its shared value is the owner's raw masked state JSON ([RawStateCodec]), at the aggregate's version: a versioned
 *   cache, so a state is written only over an older one, and a deleted aggregate is a tombstone at its version that no
 *   older state undoes. Each reader projects the cached JSON into its own local `<State>View` via [StateViewCodec] on
 *   read, so an older minor filling on a miss never strips additive fields added by a newer owner before writing back
 *   to Redis;
 * - a miss is read from the owner through [queries], pinned to the key's tenant, as untyped snapshot JSON
 *   (`queries.snapshots(type)`), the query API the host picks ([WowCoCacheAutoConfiguration]): on a default host the
 *   node's queries, in process when the node serves the aggregate, else over HTTP as this service; a batch read is one
 *   query per tenant, its ids in one `IN`. The fill holds CoCache's lease, which the owner's write takes over: a fill
 *   never puts back a state older than the owner's. An aggregate never created is cached as absent (CoCache's negative
 *   cache);
 * - what a miss fills lives for [FILL_TTL] at most, a state, a tombstone and an absence alike, and every local copy of
 *   it ends with it (#10448). Nothing tells a reader whether the owner writes the type's states: where it does not, no
 *   later commit replaces a fill, so its lifetime is the only bound on how old it gets. A longer `ttl`, `absent-ttl` or
 *   `tombstone-ttl` in the application's CoCache settings is cut down to it, with one WARN line ([fillLocks]). What the
 *   owner writes lives for the lifetime the owner passes ([writerOf]), which no reader's setting touches;
 * - beside the states it holds one mark for each partition of the log, the last commit the owner wrote there
 *   ([StateViewMarks]), by which the owner's node tells a cache that outlived a restore of its log (#10449);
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
 * - **Additive fields & masking**: additive optional state fields are naturally preserved across mixed-minor nodes
 *   because Redis holds the owner's raw masked JSON. Adding `@Sensitive` masking to an existing field changes the
 *   state's `schemaFingerprint`, causing an older owner's [StateViewSink] to evict rather than write unmasked values;
 *   clear stale pre-upgrade cache entries after rolling out the new mask.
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

    /** The one cache of [type], which holds its states under a [StateKey] and its marks under a [MarkKey]. */
    @Suppress("UNCHECKED_CAST") // A cache only encodes a key and hands it to the loader, and both take either.
    private fun <V : Any> created(viewType: Class<V>, type: AggregateType): Typed<V> {
        val cache = create(type)
        val admin = checkNotNull(factory.runtime.admin(cache.name)) { "The runtime knows the cache it created." }
        return Typed(
            viewType,
            cache as SuspendingVersionedCache<StateKey, JsonNode>,
            StateViewMarks(cache as SuspendingVersionedCache<MarkKey, JsonNode>, admin),
        )
    }

    private fun create(type: AggregateType): SuspendingVersionedCache<Any, JsonNode> {
        val cut = linkedMapOf<String, Any>()
        val cache = factory.create(rawSpecOf(type, queries), fillLocks(cut)).suspending()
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
         * [read], whose failure to serve or decode the states as [viewType] is a [StateViewUnavailableException],
         * [reported]: the owner's read the loader could not make, a failure CoCache calls transient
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
                unavailable
            } catch (failure: JacksonException) {
                StateViewUnavailableException(
                    keys,
                    "The states $keys in $name cannot be decoded as ${viewType.name}: ${failure.message}",
                    failure,
                )
            } catch (failure: RuntimeException) {
                if (!CacheFailures.isTransient(failure)) {
                    throw failure
                }
                StateViewUnavailableException(
                    keys,
                    "The states $keys in $name cannot be served now: ${failure.message}",
                    failure,
                )
            }
            throw reported(failure)
        }

        /** [failure], logged at WARN when it is the first since the cache last served a read, else at DEBUG. */
        private fun reported(failure: StateViewUnavailableException): StateViewUnavailableException {
            if (outage.compareAndSet(false, true)) {
                logger.warn(failure) {
                    "The cache $name cannot serve its states now: ${failure.message} Its readers that fall back do " +
                        "so until it serves again; further failures until then are logged at DEBUG."
                }
            } else {
                logger.debug(failure) { failure.message }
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
         * The longest a reader's fill lives, and so how far a cached state whose owner does not write it may lag: ten
         * seconds, as long as CoCache keeps a copy it could not share (`degraded-local-max-age`).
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
         * The typed spec of the cache of the states [viewType] views, misses read through [queries].
         *
         * It declares a fill's lifetimes ([FILL_TTL]), but holds no one to them: a factory that applies longer settings
         * of the application to it fills for as long as they say. The caches of [StateViewCaches] do not.
         *
         * [StateViewCaches] itself uses [rawSpecOf] so the shared cache holds raw masked JSON and never writes back a
         * truncated view from an older minor.
         */
        fun <V : Any> specOf(viewType: Class<V>, queries: () -> QueryApi): VersionedCacheSpec<StateKey, V> {
            val type = typeOf(viewType)
            val codec = StateViewCodec(viewType)
            val rawLoader = StateViewLoader(type, queries)
            return versionedCacheSpec(nameOf(type)) {
                keyEncoder = KeyEncoder(::textOf)
                this.codec = codec
                suspendingVersionedLoader(TypedStateViewLoader(rawLoader, codec))
                policy { fills() }
            }
        }

        /**
         * The spec of the shared raw JSON cache of [type]'s states, misses read through [queries], and of the marks
         * beside them ([StateViewMarks]): its keys are [StateKey]s and [MarkKey]s.
         */
        internal fun rawSpecOf(type: AggregateType, queries: () -> QueryApi): VersionedCacheSpec<Any, JsonNode> =
            versionedCacheSpec(nameOf(type)) {
                keyEncoder = KeyEncoder { key -> if (key is MarkKey) key.text else textOf(key as StateKey) }
                codec = RawStateCodec
                suspendingVersionedLoader(StatesLoader(StateViewLoader(type, queries)))
                policy { fills() }
            }
    }
}

/** Loads the [states] of a cache that holds marks beside them: a mark has no owner to read it from. */
private class StatesLoader(private val states: StateViewLoader) : SuspendingCacheLoader<Any, Versioned<JsonNode?>> {
    override suspend fun load(key: Any): Versioned<JsonNode?>? = if (key is StateKey) states.load(key) else null

    override suspend fun loadAll(keys: Collection<Any>): Map<Any, Versioned<JsonNode?>> =
        LinkedHashMap<Any, Versioned<JsonNode?>>(states.loadAll(keys.filterIsInstance<StateKey>()))
}

/** Projects [raw]'s loaded JSON trees through [codec] for callers using [StateViewCaches.specOf] directly. */
private class TypedStateViewLoader<V : Any>(
    private val raw: StateViewLoader,
    private val codec: StateViewCodec<V>,
) : SuspendingCacheLoader<StateKey, Versioned<V?>> {
    override suspend fun load(key: StateKey): Versioned<V?>? = raw.load(key)?.let {
        Versioned(it.value?.let(codec::viewOf), it.version)
    }

    override suspend fun loadAll(keys: Collection<StateKey>): Map<StateKey, Versioned<V?>> =
        raw.loadAll(keys).mapValues { (_, versioned) ->
            Versioned(versioned.value?.let(codec::viewOf), versioned.version)
        }
}

/**
 * Reads the raw masked JSON states of a cache's misses from the aggregate's owner, each at its version: [load] its
 * untyped state read (`queries.snapshots(type)`), [loadAll] one list query per tenant and [MAX_BATCH] ids, its ids in
 * one `IN`, deleted aggregates included (a snapshot query reads active ones alone unless asked). Reading as
 * [ObjectNode] preserves every additive field a newer owner writes so an older minor's fill never truncates the shared
 * cache. A deleted aggregate is no state at its version (a tombstone, which no older version a writer replays
 * resurrects), one never created `null` (a negative cache).
 *
 * An owner it cannot read is a [StateViewUnavailableException]: the node has no route to it (it neither serves the
 * aggregate nor reaches it as a peer), the owner is unreachable (an I/O failure), or it answers a problem a retry may
 * get past (a 5xx, a 429). Any other failure, a refusal or an error, is thrown as it is.
 */
internal class StateViewLoader(
    private val type: AggregateType,
    private val queries: () -> QueryApi,
) : SuspendingCacheLoader<StateKey, Versioned<JsonNode?>> {
    override suspend fun load(key: StateKey): Versioned<JsonNode?>? = owned(listOf(key)) {
        snapshots(key.tenantId, listOf(key)).state(key.id)?.let { versionedOf(it.state, it.version, it.deleted) }
    }

    override suspend fun loadAll(keys: Collection<StateKey>): Map<StateKey, Versioned<JsonNode?>> = owned(keys) {
        keys.groupBy { it.tenantId }.flatMap { (tenantId, ofTenant) ->
            ofTenant.map { it.id }.distinct().chunked(MAX_BATCH).flatMap { ids ->
                val query = listQuery {
                    filter {
                        ids(ids)
                        deletion(DeletionState.ALL)
                    }
                    limit(ids.size)
                }
                snapshots(tenantId, ofTenant).list(query).toList().map { row ->
                    StateKey(tenantId, row.ref.id) to versionedOf(row.state, row.version, row.deleted)
                }
            }
        }.toMap()
    }

    /** [read] of the owner, a failure to reach it a [StateViewUnavailableException] naming [keys]. */
    private inline fun <T> owned(keys: Collection<StateKey>, read: () -> T): T = try {
        read()
    } catch (unreachable: IOException) {
        throw unavailable(keys, "its owner is unreachable", unreachable)
    } catch (problem: WowProblemException) {
        if (!problem.retryable && problem.status < SERVER_ERROR) throw problem
        throw unavailable(keys, "its owner answered ${problem.status} ${problem.code}", problem)
    }

    private fun versionedOf(state: JsonNode, version: Int, deleted: Boolean): Versioned<JsonNode?> =
        Versioned(state.takeUnless { deleted }, version.toLong())

    /**
     * The untyped snapshots of [type], as this service reads them for a commit of [tenantId]: a
     * [StateViewUnavailableException] naming [keys] when the node has no route to their owner, whose type no model of
     * the node nor any peer it reaches has.
     */
    private fun snapshots(tenantId: String, keys: Collection<StateKey>): TenantSnapshotQueries<ObjectNode> = try {
        queriesOf(tenantId).snapshots(type)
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
        /**
         * The most ids of one list query: 1000, the default query budget's bound on the values of an `IN` and on the
         * rows of a list. An owner whose budget is configured lower refuses a larger batch as `wow.query.invalid`.
         */
        const val MAX_BATCH: Int = 1000

        /** The first status of a server's error, which a retry may get past. */
        private const val SERVER_ERROR = 500
    }
}
