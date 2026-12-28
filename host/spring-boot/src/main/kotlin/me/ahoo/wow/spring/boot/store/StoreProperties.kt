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

package me.ahoo.wow.spring.boot.store

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.query.events.UnpinnedEvents
import me.ahoo.wow.runtime.access.AccessStampOptions
import me.ahoo.wow.runtime.log.HandoffOptions
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.TailPolling
import me.ahoo.wow.spring.boot.WowProperties.Companion.DEFAULT_PARTITIONS
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import java.time.Duration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

@InternalWowApi
class LogProperties {
    /**
     * The partitions of each context's log, a power of two that divides 4096. When unset, an existing log keeps the count
     * it was created with, and a new one is created with 64. The count is fixed once the log is created: one set to
     * another count, or to one that is not valid, is refused at start.
     */
    var partitions: Int? = null
        get() {
            // Checked on every read, not where it is bound: a refusal names the key, no read takes a refused value.
            val value = field ?: return null
            configCheck(
                Partitioner.isValidPartitions(value),
                "wow.log.partitions",
                value,
                "Set a power of two that divides ${Partitioner.SLOTS}, such as $DEFAULT_PARTITIONS.",
            ) { "A partition is a hash slot modulo the count, which is fixed once the log is created." }
            return value
        }

    /** How often the tail of a PostgreSQL or MongoDB log polls while it finds entries. */
    var pollInterval: Duration = TailPolling.DEFAULT.interval.toJavaDuration()

    /**
     * How late an idle tail may see an entry another node appended through a block or reservation the node has not seen:
     * the node probes all its tails' partitions at once every half of it, one call of the log, and a tail named reads
     * the store once idle half of it. An entry appended into a block already seen, by a node that went on writing after
     * the partition moved, is read within the backstop's exact read of the heads, every 10 s (or this interval when
     * longer). This node's own commits reach its tails at once, whatever it is.
     */
    var maxPollInterval: Duration = TailPolling.DEFAULT.maxInterval.toJavaDuration()

    /** The tails' polling these settings give. */
    internal fun tailPolling(): TailPolling =
        TailPolling(pollInterval.toKotlinDuration(), maxPollInterval.toKotlinDuration())

    /**
     * The hand-over of the node's own commits to its tails in memory, always on: the node probes its tails every half
     * [maxPollInterval] for other nodes' entries.
     */
    internal fun handoffOptions(): HandoffOptions =
        HandoffOptions(probeInterval = maxPollInterval.toKotlinDuration())

    /**
     * How long an event log read waits: below `wow.wait.default-timeout`, so a slow or hung log store fails within the
     * caller's wait. For a command's load of a state (its tail, the rest of a long one, a replay, all together) and for
     * a `/state` or trace read, it bounds the total wait: a load whose log answered before the time ran out fails with
     * `wow.command.decide-timeout` (504), and a log that gave no answer with `wow.storage.unavailable` (503). When a
     * subscription rebuilds a state, it bounds the wait for each answer: a long replay finishes within the handler's
     * `retry.timeout`, while a hung log still fails and pauses the partition. When unset, defaults to 5 seconds or half
     * of `wow.wait.default-timeout`, whichever is shorter.
     */
    var readTimeout: Duration? = null

    /** The log read timeout, defaulting below [defaultWaitTimeout] when unset and refused otherwise. */
    internal fun readTimeout(
        defaultWaitTimeout: Duration = WaitPlan.DEFAULT_TIMEOUT.toJavaDuration(),
    ): kotlin.time.Duration {
        val explicit = readTimeout
            ?: return minOf(KernelOptions.DEFAULT_LOG_READ_TIMEOUT, defaultWaitTimeout.toKotlinDuration() / 2)
        configCheck(
            explicit > Duration.ZERO && explicit < defaultWaitTimeout,
            "wow.log.read-timeout",
            explicit,
            "Set it above zero and below wow.wait.default-timeout ($defaultWaitTimeout), so a slow log read fails " +
                "within the command's wait.",
        ) {
            "A log read's timeout of $explicit is not between zero and a command's default wait of " +
                "$defaultWaitTimeout."
        }
        return explicit.toKotlinDuration()
    }

    /**
     * The store of every aggregate's log that `wow.aggregates.[<context>.<aggregate>].log.store` does not name:
     * one of `wow.stores`, the only one when not set. Choose it before the first commit. A later change is not
     * supported: the start is refused while another store of `wow.stores` holds commits of such an aggregate's type. A
     * store taken out of `wow.stores` in the same change is not asked: the aggregates then load as absent from the
     * new, empty log, and new commits begin a second history.
     */
    var store: String? = null
}

/**
 * A named store instance (`wow.stores.<name>`): its [type], `memory`, `postgres`, `mongo` or a community backend's
 * (the type of its store provider), how it manages the framework's schema ([ddl]) and how its queries run
 * ([query]). Every other key of the store is a setting its provider declares, at the same level
 * (`wow.stores.<name>.data-source`, `wow.stores.<name>.client`): the host reserves [RESERVED] alone, and a key no
 * provider of the store's type declares fails the start, naming the ones it does. Two stores of one type may serve
 * different databases; two log stores may not share one.
 */
@InternalWowApi
class StoreProperties {
    /** The store's type: `memory`, `postgres`, `mongo`, `elasticsearch` or a community backend's. */
    var type: String? = null

    /** How this store manages the framework's schema, over `wow.ddl`. */
    var ddl: Ddl? = null

    /** How the store's snapshot and `events` queries run. */
    var query: StoreQueryProperties = StoreQueryProperties()

    internal companion object {
        /** The keys of a store the host reads itself: no provider declares an option of these names. */
        val RESERVED: Set<String> = setOf("type", "ddl", "query")

        /** Whether [key], under a store, is one of [RESERVED] or under one, in any form Spring binds. */
        fun isReserved(key: String): Boolean =
            ConfigurationPropertyName.adapt(key, '.').getElement(0, ConfigurationPropertyName.Form.UNIFORM) in RESERVED
    }
}

/**
 * How one store's queries run (`wow.stores.<name>.query.*`): [maxConcurrent], how many run at once, over
 * `wow.query.max-concurrent` (beyond it a query is `wow.query.busy`, 429; `0` for no bound); [maxWait] and
 * [maxQueued], how long and how many queries beyond it wait for a permit, over `wow.query.max-wait` and
 * `wow.query.max-queued`; [events], its `events` queries; [adaptive], how its bound adapts to its write pressure,
 * over `wow.query.adaptive.*`.
 */
@InternalWowApi
class StoreQueryProperties {
    /** How many of the store's queries run at once, over `wow.query.max-concurrent`; `0` for no bound. */
    var maxConcurrent: Int? = null

    /** How long a query beyond the bound waits for a permit, over `wow.query.max-wait`. */
    var maxWait: Duration? = null

    /** How many queries beyond the bound wait for a permit, over `wow.query.max-queued`. */
    var maxQueued: Int? = null
    var events: QueryEventsProperties = QueryEventsProperties()
    var adaptive: StoreAdaptiveProperties = StoreAdaptiveProperties()
}

/**
 * How one store's query bound adapts to its write pressure (`wow.stores.<name>.query.adaptive.*`): [floor] and
 * [ceiling] over `wow.query.adaptive.*`.
 */
@InternalWowApi
class StoreAdaptiveProperties {
    /**
     * The least the store's adaptive query bound goes down to, over `wow.query.adaptive.floor`; above the store's
     * ceiling it refuses the start.
     */
    var floor: Int? = null

    /** The most the store's adaptive query bound goes up to, over `wow.query.adaptive.ceiling`. */
    var ceiling: Int? = null
}

/**
 * The `events` queries of a store or an aggregate type: [unpinned], whether one that names no
 * aggregate runs, over the store's and `wow.query.events.unpinned`.
 */
@InternalWowApi
class QueryEventsProperties {
    /** Whether an `events` query that names no aggregate runs, over `wow.query.events.unpinned`. */
    var unpinned: UnpinnedEvents? = null
}

/**
 * Where the snapshots are, and how the snapshot maintenance runs. Each aggregate type keeps its snapshots on one store;
 * a store that replaces it is filled from the log, its snapshot queries answering `rebuilding` meanwhile.
 */
@InternalWowApi
class SnapshotProperties {
    /**
     * The store of `wow.stores` every aggregate's snapshots are kept on, unless its
     * `wow.aggregates.[<context>.<aggregate>].snapshot.store` names another; `wow.log.store` when not set. Its
     * built-in subscription is `wow.snapshot`. The write side, the state reads and the snapshot queries read it, unless
     * an aggregate's `query.snapshot.store` names another, which then keeps a copy for its queries.
     */
    var store: String? = null

    /** How often the snapshot maintenance runs: state revision claims, in-place rebuilds and backfill checks. */
    var maintenanceInterval: Duration = SnapshotOptions.DEFAULT_MAINTENANCE_INTERVAL.toJavaDuration()

    /** How an in-place rebuild rewrites the snapshots. */
    var rebuild: SnapshotRebuildProperties = SnapshotRebuildProperties()

    /** How snapshot backfills throttle their writes to target stores. */
    var backfill: SnapshotBackfillProperties = SnapshotBackfillProperties()

    /** How many snapshots of a partition the snapshot subscriptions write together at most. */
    var writeBatch: Int = SnapshotOptions.DEFAULT_WRITE_BATCH

    /**
     * How long a command's cache miss waits for its snapshot before it takes the load as failed and replays the
     * log, counted in `wow.store.fallbacks` as `timed-out`: a snapshot is only a cache, so a store that stops answering
     * costs a replay, not the command's wait. Below `wow.wait.default-timeout`, so such a command still answers at its
     * commit.
     */
    var loadTimeout: Duration = KernelOptions.DEFAULT_SNAPSHOT_LOAD_TIMEOUT.toJavaDuration()

    /** The node's snapshot maintenance, write and load options; a load waits less than [defaultWaitTimeout]. */
    fun options(defaultWaitTimeout: Duration = WaitPlan.DEFAULT_TIMEOUT.toJavaDuration()): SnapshotOptions {
        configCheck(
            loadTimeout > Duration.ZERO && loadTimeout < defaultWaitTimeout,
            "wow.snapshot.load-timeout",
            loadTimeout,
            "Set it above zero and below wow.wait.default-timeout ($defaultWaitTimeout), so a command whose snapshot " +
                "store does not answer replays its log within its wait.",
        ) {
            "A snapshot load's timeout of $loadTimeout is not between zero and a command's default wait of " +
                "$defaultWaitTimeout."
        }
        configCheck(
            backfill.maxConcurrentWrites >= 0,
            "wow.snapshot.backfill.max-concurrent-writes",
            backfill.maxConcurrentWrites,
            "Set 0 for no bound, or 1 or more.",
        ) {
            "The concurrent backfill writes are never negative; 0 bounds none."
        }
        configCheck(
            backfill.writeRate >= 0,
            "wow.snapshot.backfill.write-rate",
            backfill.writeRate,
            "Set 0 for no bound, or 1 or more.",
        ) {
            "The backfill write rate is never negative; 0 bounds none."
        }
        configCheck(
            SnapshotOptions.isValidBackfillWriteShare(backfill.writeShare),
            "wow.snapshot.backfill.write-share",
            backfill.writeShare,
            "Set a value between ${SnapshotOptions.MIN_BACKFILL_WRITE_SHARE} and 1 (1.0 for unthrottled).",
        ) {
            "A backfill takes a share of the time between ${SnapshotOptions.MIN_BACKFILL_WRITE_SHARE} and 1."
        }
        val every = maintenanceInterval.toKotlinDuration()
        val ttl = maxOf(SnapshotOptions.DEFAULT_TTL, every * TTL_INTERVALS)
        return SnapshotOptions(
            every,
            rebuild.pageSize,
            rebuild.maxPages,
            ttl,
            ttl,
            writeBatch,
            loadTimeout.toKotlinDuration(),
            backfillMaxConcurrentWrites = backfill.maxConcurrentWrites,
            backfillWriteRate = backfill.writeRate,
            backfillWriteShare = backfill.writeShare,
        )
    }

    private companion object {
        /** A lease or membership outlives this many runs. */
        const val TTL_INTERVALS = 3
    }
}

/** How an in-place rebuild of the snapshots rewrites them (`wow.snapshot.rebuild.*`). */
@InternalWowApi
class SnapshotRebuildProperties {
    /** How many snapshots a rebuild rewrites per page. */
    var pageSize: Int = SnapshotOptions.DEFAULT_REBUILD_PAGE_SIZE

    /** The most pages a rebuild rewrites in one maintenance run. */
    var maxPages: Int = SnapshotOptions.DEFAULT_REBUILD_MAX_PAGES
}

/** How snapshot backfills throttle their writes to target stores (`wow.snapshot.backfill.*`). */
@InternalWowApi
class SnapshotBackfillProperties {
    /**
     * The most backfill snapshot write requests run at once on each node, per bounded context, across all backfilling
     * aggregate types and target stores (including initial backfills of new stores or query copies); 0 bounds none,
     * leaving each backfill to its store's own concurrency. Divide your shared database target by the node count.
     * Enabling any backfill throttle bounds in-flight backfill entries to slots times wow.snapshot.write-batch (2 slots
     * when only write-rate is set, 1 when only write-share is set).
     */
    var maxConcurrentWrites: Int = SnapshotOptions.DEFAULT_BACKFILL_MAX_CONCURRENT_WRITES

    /**
     * The average snapshots a second written by backfills on each node, per bounded context, across all backfilling
     * aggregate types and target stores (including initial backfills of new stores or query copies), with bursts up to
     * slots times wow.snapshot.write-batch (2 slots when only write-rate is set, 1 when only write-share is set);
     * 0 bounds none. Divide your shared database target by the node count and keep it above the live commit rate of
     * backfilling types so the backfill can catch up.
     */
    var writeRate: Int = SnapshotOptions.DEFAULT_BACKFILL_WRITE_RATE

    /**
     * The wall-time share each active backfill write slot spends writing to its target store on each node, per bounded
     * context, between 0.001 and 1: after each write it rests so writes take at most this share on average, backing
     * off as the store slows under live traffic. 1.0 adds no rest. Below 1.0 without max-concurrent-writes, backfills
     * share one slot per node and context.
     */
    var writeShare: Double = SnapshotOptions.DEFAULT_BACKFILL_WRITE_SHARE
}

/** The in-memory provider's settings, `wow.memory.*`, as each provider has its group (`wow.kafka.*`, `wow.mongo.*`). */
@InternalWowApi
class MemoryProperties {
    /**
     * The messages each partition of the topics in the JVM keeps (`wow.transport` `memory`, or `auto` in
     * development without a transport), at least one: past it, a partition drops its oldest, as a broker's
     * retention does, and a subscription behind them reads on from the oldest kept, an offset gap. The topics stay
     * bounded however long the node runs.
     */
    var topicRetention: Int = InMemoryTopics.DEFAULT_RETENTION
        get() {
            // Checked on every read, as the log's partitions are.
            configCheck(field >= 1, "wow.memory.topic-retention", field, "Set 1 or more.") {
                "A partition of the topics in the JVM keeps at least one message."
            }
            return field
        }
}

/**
 * How the access attributes are stamped over the histories: by the built-in subscription `wow.access`, in stamps of a
 * bounded number of streams, remembering the last attributes of a bounded number of aggregates; and by the access
 * walk of each aggregate type, a page of aggregates at a time, at a bounded rate and a bounded share of the time.
 */
@InternalWowApi
class AccessProperties {
    /** The most streams one stamp writes: a long history is stamped in statements of at most this many. */
    var stampBatch: Int = AccessStampOptions.DEFAULT_STAMP_BATCH

    /** The aggregates whose last stamped attributes the subscription remembers, sparing it a read of the stream before. */
    var capacity: Int = AccessStampOptions.DEFAULT_CAPACITY

    /**
     * The most aggregates a page of an access walk stamps; the walk records how far it is after each page, about every
     * five seconds at its pace.
     */
    var walkBatch: Int = AccessStampOptions.DEFAULT_WALK_BATCH

    /**
     * The most aggregates an access walk stamps a second, each one's whole history and its snapshot, however large
     * its share.
     */
    var walkRate: Int = AccessStampOptions.DEFAULT_WALK_RATE

    /**
     * The most of the time an access walk takes, as a share of one connection of the log store's, above 0 and at
     * most 1: after each aggregate it waits so its stamping took at most this share. While the store's writes press it
     * gives way, down to an eighth of it. Raise it in a maintenance window to walk faster.
     */
    var walkShare: Double = AccessStampOptions.DEFAULT_WALK_SHARE

    /** The node's stamping options. */
    fun options(): AccessStampOptions = AccessStampOptions(stampBatch, capacity, walkBatch, walkRate, walkShare)
}
