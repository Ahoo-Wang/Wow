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

package me.ahoo.wow.query.store

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StorePool

/**
 * The query side of a [Store]: a facet of the store ([Store.facet]) whose backend serves queries, giving the snapshot
 * queries over the snapshots it holds and the `events` queries over the logs it holds, each aggregate type's routed to
 * the store its snapshots or log are on. A store without it, or whose facet gives null, is not queried: its snapshot
 * and `events` routes are not served.
 *
 * How many of the store's queries run at once, when its configuration names no limit, follows from its pool
 * ([StoreQueryBounds], [me.ahoo.wow.spi.store.StorePool]).
 */
@WowSpi
interface StoreQueries {
    /** The snapshot queries of the store, opened with [options], or null when its snapshots are not queried. */
    fun snapshots(options: StoreQueryOptions): SnapshotStoreQueries? = null

    /**
     * The `events` queries of the store's logs, opened with [options], or null when they are not queried; the host
     * manages the indexes of the logs' access attributes when they do ([EventStoreQueries.managesIndexes]).
     */
    fun events(options: StoreQueryOptions): EventStoreQueries? = null
}

/**
 * How many queries of a store run at once when its configuration names no limit (`wow.stores.<name>.query.
 * max-concurrent`, `wow.query.max-concurrent`), and how high the adaptive limit may rise when it names no ceiling
 * (`wow.stores.<name>.query.adaptive.ceiling`, `wow.query.adaptive.ceiling`), from the store's [StorePool]: the
 * snapshot and `events` queries of every aggregate type on it share the bound, and one beyond it is `wow.query.busy`.
 *
 * - A pool of the queries' own: all of it, for both.
 * - A pool the appends share: a quarter of it, at least [MIN_SHARED], so the queries never hold most of the
 *   connections the commands wait for; the ceiling half of it, never below the bound.
 * - A store whose pool does not say its size: [DEFAULT_MAX_CONCURRENT], for both, so the limit only falls below its
 *   start and climbs back.
 */
@InternalWowApi
object StoreQueryBounds {
    /** The bound of a store's concurrent queries when neither its configuration nor its pool gives one. */
    const val DEFAULT_MAX_CONCURRENT: Int = 16

    /** The fewest queries a store whose queries share the appends' pool runs at once. */
    const val MIN_SHARED: Int = 2

    /** The share of the appends' pool the queries take: one connection in four. */
    const val SHARED_FRACTION: Int = 4

    /** The share of the appends' pool the adaptive limit rises to at most: one connection in two. */
    const val SHARED_CEILING_FRACTION: Int = 2

    /** The bound of the queries of a store whose pool is [pool]. */
    @JvmStatic
    fun maxConcurrent(pool: StorePool?): Int {
        val size = pool?.queryConnections ?: return DEFAULT_MAX_CONCURRENT
        return if (pool.sharedWithAppends) maxOf(MIN_SHARED, size / SHARED_FRACTION) else size
    }

    /** The ceiling of the adaptive limit of the queries of a store whose pool is [pool]. */
    @JvmStatic
    fun ceiling(pool: StorePool?): Int {
        val size = pool?.queryConnections ?: return maxConcurrent(pool)
        return if (pool.sharedWithAppends) maxOf(maxConcurrent(pool), size / SHARED_CEILING_FRACTION) else size
    }
}

/**
 * The queries of one store's snapshots or event logs: the [binding] of each aggregate type's backend and storage
 * facts, and the index contract a backend that manages indexes ([managesIndexes]) keeps at startup and on operator
 * calls.
 *
 * **Its indexes.** The five index members hold one contract for each table or collection of the store, as
 * [StoreQueryOptions.indexDdl] says (`none`: nothing is built, dropped or answered), which the query TCK
 * (`QueryIndexManagementSpec`) holds for every store that builds indexes:
 *
 * - **Names.** Each planned index is a managed index ([QueryIndexNames]): its name carries its definition's
 *   fingerprint, so a changed definition is another index, and a valid index under a planned name is the planned one.
 *   Where a store holds one index of one specification, an index exactly as planned is the planned one whatever its
 *   name: it is not built again, never unplanned nor dropped, and a report names it as it stands.
 * - **`manageIndexes`.** Under `auto`, builds each planned index that is missing or invalid (dropping the invalid one
 *   first), one at a time, holding the reads and writes of the table or collection back for no longer than a short
 *   bound of the store's, or, where the store may not see its own step wait, for no longer than the transaction it
 *   waits behind, which only an operator opens: what it built is
 *   [created][QueryIndexReport.created], what it found [missing][QueryIndexReport.missing] or
 *   [invalid][QueryIndexReport.invalid]. A valid one is never built again; one another session builds (another node's,
 *   or a session's that outlived its node), or keeps this call from building, is not waited for where the store sees
 *   it: it is answered [building][QueryIndexReport.building], and the caller asks again. It never drops an index that
 *   stands. Under `validate`, builds nothing and answers as `inspectIndexes`.
 * - **`inspectIndexes`.** What stands, changing nothing and cheaply: each planned index missing, invalid or building
 *   (with the store's progress), and each managed index the plan does not name,
 *   [unplanned][QueryIndexReport.unplanned].
 * - **`dropUnplannedIndexes`.** Under `auto`, once every planned index is valid, drops each unplanned one, holding
 *   the reads and writes back for no longer than that bound, and answers their names; nothing while a planned index
 *   is not valid or a build runs on the table or collection, and nothing under `validate`. An index whose name is not
 *   managed (an operator's own, a store's structure) is never dropped. Whether a running node still plans what it
 *   drops is its caller's to know.
 *
 * A store that does not manage indexes ([managesIndexes] false) inherits the no-index defaults and answers nothing.
 */
@WowSpi
interface IndexedStoreQueries : QueryBindings<AggregateType> {
    /** Whether it manages the indexes ([manageIndexes]). */
    val managesIndexes: Boolean get() = false

    /**
     * Makes sure [type]'s storage exists, so that its facts are the storage's own or an index has a table or
     * collection to be on.
     */
    fun prepare(type: AggregateType) = Unit

    /** Manages [plan], [type]'s indexes as the core planned them on its query model, as the contract above says. */
    fun manageIndexes(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport {
        if (!managesIndexes) return QueryIndexReport.NONE
        throw UnsupportedOperationException(
            "${javaClass.name} declares managesIndexes = true and must implement manageIndexes.",
        )
    }

    /** [type]'s indexes against [plan] as they stand, changing nothing, as the contract above says. */
    fun inspectIndexes(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport {
        if (!managesIndexes) return QueryIndexReport.NONE
        throw UnsupportedOperationException(
            "${javaClass.name} declares managesIndexes = true and must implement inspectIndexes.",
        )
    }

    /** Drops [type]'s managed indexes [plan] does not name, once it is valid, as the contract above says. */
    fun dropUnplannedIndexes(type: AggregateType, plan: QueryIndexPlan): List<String> {
        if (!managesIndexes) return emptyList()
        throw UnsupportedOperationException(
            "${javaClass.name} declares managesIndexes = true and must implement dropUnplannedIndexes.",
        )
    }
}

/**
 * The snapshot queries of one store ([StoreQueries.snapshots]): the [binding] of each aggregate type's backend and
 * storage facts and, for a backend that manages the indexes an aggregate's `x-wow-index` declares, its
 * [IndexedStoreQueries] members.
 *
 * **A table that is missing.** A query of a table removed under its record
 * ([me.ahoo.wow.spi.snapshot.SnapshotRebuildStore]) is refused with
 * [me.ahoo.wow.query.error.QueryDatasetUnavailableException], never answered as of an empty one, under every `ddl`;
 * under `none` nothing is written to the record. Where no statement of the store misses a table, what manages its
 * tables may find it instead, and a query looks only where nothing else does (`none`). One with no record was never
 * made: it is answered as empty. The query TCK (`RemovedSnapshotTableSpec`) holds it.
 */
@WowSpi
interface SnapshotStoreQueries : IndexedStoreQueries

/**
 * The `events` queries of one store's logs ([StoreQueries.events]): the [binding] of each aggregate type's backend
 * over its log and, for a backend that manages the indexes of the log's access attributes — each attribute the
 * aggregate declares and the built-in owner and space ([me.ahoo.wow.query.index.QueryIndexDeclaration.BUILT_IN_ACCESS]),
 * so a query under an access policy is served by an index rather than a scan of the log — its [IndexedStoreQueries]
 * members.
 */
@WowSpi
interface EventStoreQueries : IndexedStoreQueries

/**
 * What managing or inspecting one aggregate's indexes found, by index name: the planned indexes it [created] (built by
 * this call), those it found [missing] or [invalid] (a build that ended before it finished), the planned ones another
 * session builds or keeps this call from building ([building], never waited for), and the managed indexes the plan does
 * not name ([unplanned]; a build of one of those is another plan's, and only unplanned).
 * A planned index in none of them is valid. Each list is the store's to state: no field has a default.
 */
@WowSpi
class QueryIndexReport(
    val created: List<String>,
    val missing: List<String>,
    val invalid: List<String>,
    val building: List<QueryIndexBuild>,
    val unplanned: List<String>,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            other is QueryIndexReport && created == other.created && missing == other.missing &&
            invalid == other.invalid && building == other.building && unplanned == other.unplanned

    override fun hashCode(): Int = listOf(created, missing, invalid, building, unplanned).hashCode()

    override fun toString(): String =
        "QueryIndexReport(created=$created, missing=$missing, invalid=$invalid, building=$building, " +
            "unplanned=$unplanned)"

    companion object {
        /** Nothing managed, nothing found. */
        @JvmField
        val NONE: QueryIndexReport =
            QueryIndexReport(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
    }
}

/**
 * A build of the index [name] that runs, as the store sees it: who builds it ([builder], the store's own word for the
 * session, such as PostgreSQL's backend pid), the step it is in ([phase], the store's own word), and how far it has
 * come ([done] of [total], in the store's unit of work), each null when the store does not say. Whether an attempt
 * failed is not a store's: its caller keeps that.
 */
@WowSpi
class QueryIndexBuild(
    val name: String,
    val builder: String?,
    val phase: String?,
    val done: Long?,
    val total: Long?,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            other is QueryIndexBuild && name == other.name && builder == other.builder && phase == other.phase &&
            done == other.done && total == other.total

    override fun hashCode(): Int = listOf(name, builder, phase, done, total).hashCode()

    override fun toString(): String =
        "QueryIndexBuild(name=$name, builder=$builder, phase=$phase, done=$done, total=$total)"
}

/**
 * The query settings a store's queries are opened with: [indexDdl], how the indexes the Manifest declares are managed,
 * the `ddl` of the store (`wow.stores.<name>.ddl`, else `wow.ddl`). A backend's own query settings, such as MongoDB's
 * read preference, are options of its store ([me.ahoo.wow.spi.store.StoreProvider.options]).
 *
 * Fields may be added: the host builds it, so the constructor is internal to Wow; a provider's test
 * builds one with [of].
 */
@WowSpi
class StoreQueryOptions @InternalWowApi constructor(val indexDdl: Ddl = Ddl.AUTO) {
    override fun equals(
        other: Any?
    ): Boolean = this === other || other is StoreQueryOptions && indexDdl == other.indexDdl

    override fun hashCode(): Int = indexDdl.hashCode()

    override fun toString(): String = "StoreQueryOptions(indexDdl=$indexDdl)"

    companion object {
        /** The defaults: indexes `auto`. */
        @JvmField
        val DEFAULT: StoreQueryOptions = StoreQueryOptions()

        /** Options of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(indexDdl: Ddl = Ddl.AUTO): StoreQueryOptions = StoreQueryOptions(indexDdl)
    }
}
