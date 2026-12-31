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

package me.ahoo.wow.query.cache

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.filter.carriedValueCount
import me.ahoo.wow.query.filter.walkFilterNodes
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The snapshot write checkpoint of an aggregate type: a value that does not change while no snapshot
 * of the type is written, so a count taken at one value is still the count while the value holds. The host gives the
 * snapshot subscription's progress over the type's partitions; it may move without a write of the type (a write of
 * another type in the same partitions), which only costs a recount.
 */
@WowSpi
fun interface SnapshotWriteCheckpoint {
    /** The checkpoint of [type] now, or `null` when it cannot be told: its counts are then not cached. */
    suspend fun of(type: AggregateType): Long?
}

/**
 * The bounds of a [QueryCountCache]: at most [capacity] counts, the least recently used evicted first, each served
 * for at most [ttl] after it was counted, however long its checkpoint holds. The [ttl] bounds what the checkpoint
 * cannot see: a snapshot written but not yet checkpointed (on another node, up to the checkpoint interval), or
 * written outside the snapshot subscription. [pagedTotals] lets it serve the totals of paged queries too, off by
 * default: a total served from this node's cache while another node's write is already in the
 * page's rows would not agree with them, so by default a total is counted with its page.
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
@Poko
class QueryCountCacheOptions @InternalWowApi constructor(
    val capacity: Int = DEFAULT_CAPACITY,
    val ttl: Duration = DEFAULT_TTL,
    val pagedTotals: Boolean = false,
) {
    init {
        require(capacity > 0) { "capacity must be positive." }
        require(ttl.isPositive()) { "ttl must be positive." }
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 10_000

        val DEFAULT_TTL: Duration = 30.seconds
    }
}

/**
 * The count cache of snapshot queries: the counts of [count][QueryGateway.count]
 * queries, and the totals of [paged][QueryGateway.paged] ones when [QueryCountCacheOptions.pagedTotals] says so,
 * shared by the gateways of a node. A cached count may lag the rows by up to [QueryCountCacheOptions.ttl] after
 * another node's write.
 *
 * - **Key**: the aggregate type, the admitted filter (the query as admission rewrote it, with every value and the
 *   scope and tenant conditions the policies appended: the full query fingerprint, not its value-free shape)
 *   and the bound (`null` for an exact count), with the caller's tenant (or cross-tenant reach), owner, space and
 *   stated scope besides. A count is never served to another scope or tenant, and a count and a paged total of one
 *   filter and bound share an entry.
 * - **Validity**: the [checkpoint] of the type, read before counting: an entry is served while the checkpoint still
 *   reads the value it was counted at, and for at most [QueryCountCacheOptions.ttl]. A write that lands while the
 *   count runs moves the checkpoint past the value the entry carries, so the next query counts again.
 * - **Size**: a query whose filter carries more than 100 values counts without the cache, since an entry's key keeps
 *   all of them in memory.
 * - **Failure**: when the checkpoint cannot be read, the query counts without the cache.
 *
 * The constructor is internal to Wow; [of] builds the cache an application gives. [ticker] reads nanoseconds,
 * monotonic: the time an entry ages by.
 */
class QueryCountCache @InternalWowApi constructor(
    private val checkpoint: SnapshotWriteCheckpoint,
    val options: QueryCountCacheOptions = QueryCountCacheOptions(),
    private val ticker: () -> Long = System::nanoTime,
) {
    private val entries = object : LinkedHashMap<Key, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>): Boolean = size > options.capacity
    }
    private val ttlNanos = options.ttl.inWholeNanoseconds

    /** How many counts are cached now. */
    val size: Int
        get() = synchronized(entries) { entries.size }

    /**
     * The count of [filter] bounded by [bound] for [caller] on [type]: the cached one while it is valid, otherwise
     * [count]'s, then cached unless the filter is too large to keep. [cached] is told whether the count came from the
     * cache.
     */
    internal suspend fun count(
        type: AggregateType,
        filter: FilterExpression,
        bound: Int?,
        caller: QueryCaller,
        cached: () -> Unit,
        count: suspend () -> CountResult,
    ): CountResult {
        if (filter.isTooLargeToCache()) return count()
        val validator = validator(type) ?: return count()
        val key = Key(type, filter, bound, caller.tenantId, caller.crossTenant, caller.principal, caller.scope)
        val now = ticker()
        val entry = synchronized(entries) { entries[key] }
        if (entry != null && entry.validator == validator && now - entry.countedAt < ttlNanos) {
            cached()
            return entry.result
        }
        return count().also { result ->
            synchronized(entries) { entries[key] = Entry(validator, result, now) }
        }
    }

    @Suppress("TooGenericExceptionCaught") // A checkpoint that cannot be read only turns the cache off for the query.
    private suspend fun validator(type: AggregateType): Long? = try {
        checkpoint.of(type)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logger.warn(failure) { "Failed to read the snapshot write checkpoint of $type; counting without the cache." }
        null
    }

    /** Whether this filter carries more than [MAX_CACHED_VALUES] values; the walk stops at the node that passes it. */
    private fun FilterExpression.isTooLargeToCache(): Boolean {
        var values = 0L
        return listOf(this).walkFilterNodes().any { node ->
            values += node.carriedValueCount()
            values > MAX_CACHED_VALUES
        }
    }

    /** Drops every cached count. */
    fun clear(): Unit = synchronized(entries) { entries.clear() }

    private data class Key(
        val type: AggregateType,
        val filter: FilterExpression,
        val bound: Int?,
        val tenantId: String?,
        val crossTenant: CrossTenant?,
        val principal: Scope,
        val scope: FilterExpression,
    )

    private class Entry(val validator: Long, val result: CountResult, val countedAt: Long)

    companion object {
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f

        /** The most values a filter may carry for its count to be cached. */
        private const val MAX_CACHED_VALUES = 100
        private val logger = KotlinLogging.logger {}

        /** A cache within [options] of the counts taken while [checkpoint] keeps its value. */
        @WowSpi
        @JvmStatic
        @JvmOverloads
        fun of(
            checkpoint: SnapshotWriteCheckpoint,
            options: QueryCountCacheOptions = QueryCountCacheOptions(),
        ): QueryCountCache = QueryCountCache(checkpoint, options)
    }
}
