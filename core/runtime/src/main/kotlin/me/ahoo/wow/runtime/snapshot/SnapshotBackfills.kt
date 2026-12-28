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

package me.ahoo.wow.runtime.snapshot

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

/**
 * Who fills each target table of a [SnapshotMaintenance] from the log's beginning, and the backfills of this node
 * (the class's **Backfill**, **The first claim's reading** and **Nothing to backfill**): the subscription the table's
 * record names ([SnapshotTable.fill]), checked for being caught up the same on every node, and the backfill
 * subscriptions that write while their table is not marked backfilled, whichever node marks it.
 */
internal class SnapshotBackfills(
    private val context: String,
    private val models: Map<AggregateType, AggregateModel<*>>,
    private val targets: SnapshotTargets,
    private val kernel: Kernel,
    private val codec: EventCodec,
    private val log: EventLog,
    private val progress: List<LogProgress>,
    private val options: SnapshotOptions,
    /** How a backfill's rebuilds replay the log, as the subscriptions' do. */
    private val gate: ReplayGate,
    /** Claim epochs per `(store, type)` for backfill writes. */
    private val epochOf: (String, AggregateType) -> Int = { _, _ -> 0 },
    /** Whether this node's model membership is held. */
    private val membershipHeld: () -> Boolean = { true },
    /** Clock used by backfill pacing; defaults to the monotonic clock. */
    private val time: TimeSource = TimeSource.Monotonic,
    /** Shared backfill throttle (also used by `SnapshotAssembly` for initial `SUBSCRIPTION` fills); null when off. */
    private val throttle: BackfillThrottle? = BackfillThrottle.of(options, time),
    /** `(store, type)` pairs currently backfilling through their store's own subscription (`SnapshotFill.SUBSCRIPTION`). */
    private val subscriptionBackfilling: MutableSet<Pair<String, AggregateType>> = ConcurrentHashMap.newKeySet(),
    /** What a backfill of a store tells of a snapshot there that it gives up; null, the kernel's `discarded`. */
    private val rejectedIn: (String) -> ((AggregateRef, SnapshotRejected.Reason?) -> Unit)? = { null },
) {
    /** The subscription that fills each table not caught up when this node met it. */
    private val tracked = ConcurrentHashMap<Pair<String, AggregateType>, String>()

    /** The tables this node read as marked backfilled: their backfill here writes no more. */
    private val caughtUp: MutableSet<Pair<String, AggregateType>> = ConcurrentHashMap.newKeySet()

    /** The tables a check found caught up but for aggregates their backfill parked, told once. */
    private val heldBack: MutableSet<Pair<String, AggregateType>> = ConcurrentHashMap.newKeySet()

    /**
     * Who fills [store]'s table, as its first claim records it, read before that claim: the store's subscription when
     * that one has no checkpoint in any partition, so it starts at the beginning; else a backfill. A subscription past
     * the beginning has not written the store from it, whatever its name: a store first claimed for the type, or one
     * that replaced the type's store, is filled from the log.
     */
    suspend fun firstFill(store: String): SnapshotFill =
        if (started(targets.subscriptionOf(store))) SnapshotFill.BACKFILL else SnapshotFill.SUBSCRIPTION

    /** Whether [subscription] has a checkpoint in a partition of a log group: without any it starts at the beginning. */
    suspend fun started(subscription: String): Boolean = progress.any { group ->
        (0 until group.log.partitions).any {
            group.checkpoints.loadCheckpoint(group.checkpointGroup, subscription, it) != null
        }
    }

    /** Whether [subscription] has an aggregate parked in a log group's ledger. */
    suspend fun holdsParked(subscription: String): Boolean {
        val id = SubscriptionId(context, subscription)
        return progress.distinctBy { it.ledger }.any { it.ledger.count(id, 1) > 0 }
    }

    /**
     * The first generation of [type]'s table in [store], from [from] on, whose backfill never ran: one that did would go
     * on from its checkpoints, and write nothing before them. A store that was removed with its records, and is made
     * again, left such checkpoints.
     */
    suspend fun freeGeneration(store: String, type: AggregateType, from: Int): Int {
        var generation = from
        while (started(nameOf(store, type, generation))) {
            generation = Math.addExact(generation, 1)
        }
        return generation
    }

    /**
     * [type]'s [table] in [store], met not backfilled as the node prepares: its backfill subscription to register when
     * the record says a backfill fills it; else none, the table marked backfilled at once ([mark], which answers null
     * when it may not be) when the log holds nothing ([empty]), the store's subscription then starting at a beginning
     * that holds nothing.
     */
    suspend fun prepared(
        store: String,
        type: AggregateType,
        table: SnapshotTable,
        empty: suspend () -> Boolean,
        mark: suspend () -> SnapshotTable?,
    ): SnapshotSubscription? {
        val subscription = targets.subscriptionOf(store)
        val key = store to type
        // A node activated from standby or returning to a store may have met the table backfilled before it refilled.
        caughtUp -= key
        heldBack -= key
        if (table.fill == SnapshotFill.BACKFILL) {
            subscriptionBackfilling -= key
            val backfill = backfillOf(store, type, table.generation)
            tracked[key] = backfill.name
            logger.info {
                "Backfilling the snapshots of $type in $store with ${backfill.name}: the table does not hold yet all " +
                    "that $subscription passed."
            }
            return backfill
        }
        tracked[key] = subscription
        // Read before this node's runtime starts (the node prepares first): whatever commits afterwards, the
        // subscription the record names writes it from the beginning.
        if (empty() && mark() != null) {
            caughtUp += key
            subscriptionBackfilling -= key
            logger.info {
                "The snapshots of $type in $store need no backfill: $subscription writes them from the log's " +
                    "beginning, which holds nothing yet."
            }
        } else {
            subscriptionBackfilling += key
        }
        return null
    }

    /**
     * Marks [type]'s [table] in [store] backfilled ([mark]) once the subscription its record names — and, for a
     * backfill, [store]'s own snapshot subscription too, so marking never turns off the backfill while the store's own
     * subscription still trails the log — reached, in every partition of every log group, the [heads] that group's log
     * had at the previous run, by its [LogProgress]: the groups share one [LogProgress.group]. And, for a backfill,
     * once it holds no aggregate parked in any group's ledger. A parked aggregate's entries count as done for the
     * checkpoint, its snapshot never written, and the mark ends the backfill ([backfillOf]'s `active`): its retry
     * would then resolve the entry and write nothing. So the table stays rebuilding until each is retried, and written,
     * or skipped.
     */
    suspend fun check(
        store: String,
        type: AggregateType,
        table: SnapshotTable,
        heads: Map<Pair<LogProgress, Int>, Long>,
        mark: suspend () -> SnapshotTable?,
    ) {
        val subscription = fillerOf(store, type, table)
        val own = targets.subscriptionOf(store)
        val required = if (subscription == own) listOf(subscription) else listOf(subscription, own)
        val reached = required.all { name ->
            progress.all { group ->
                (0 until group.log.partitions).all { partition ->
                    val head = heads[group to partition] ?: return@all true
                    val saved = group.checkpoints.loadCheckpoint(group.checkpointGroup, name, partition)
                    (saved?.position ?: 0L) >= head
                }
            }
        }
        if (reached && table.fill == SnapshotFill.BACKFILL && parkedBy(store, type, subscription)) {
            return
        }
        if (!reached) return
        if (mark() != null) {
            val key = store to type
            caughtUp += key
            subscriptionBackfilling -= key
            logger.info { "The snapshots of $type in $store caught up with the log." }
        }
    }

    /**
     * Whether [subscription], the backfill of [type]'s table in [store], has an aggregate parked in a log group's ledger:
     * told once a table, as the first check that finds it caught up but for them.
     */
    private suspend fun parkedBy(store: String, type: AggregateType, subscription: String): Boolean {
        val parked = holdsParked(subscription)
        if (parked && heldBack.add(store to type)) {
            logger.warn {
                "The snapshots of $type in $store caught up with the log but for the aggregates $subscription parked: " +
                    "the table stays rebuilding until each is retried or skipped."
            }
        }
        return parked
    }

    /** [type]'s table in [store] is read marked backfilled, by this node or another: its backfill here, if any, stops. */
    fun marked(store: String, type: AggregateType) {
        val key = store to type
        subscriptionBackfilling -= key
        if (!caughtUp.add(key)) {
            return
        }
        val backfill = tracked[key]?.takeIf { it != targets.subscriptionOf(store) } ?: return
        logger.info { "The backfill $backfill of $type in $store stops: its table is marked backfilled." }
    }

    /** The subscription that fills [type]'s [table] in [store]: the one its record names. */
    private fun fillerOf(store: String, type: AggregateType, table: SnapshotTable): String = when (table.fill) {
        SnapshotFill.SUBSCRIPTION -> targets.subscriptionOf(store)
        SnapshotFill.BACKFILL -> nameOf(store, type, table.generation)
    }

    /** The name of the subscription that backfills [type]'s target [store] at [generation] ([SnapshotTargets.backfillNameOf]). */
    fun nameOf(store: String, type: AggregateType, generation: Int): String =
        targets.backfillNameOf(store, type, generation)

    /** The subscription that backfills [type]'s target [store] alone, until it caught up. */
    private fun backfillOf(store: String, type: AggregateType, generation: Int): SnapshotSubscription {
        val backfillName = nameOf(store, type, generation)
        val isActive: (AggregateType) -> Boolean = {
            tracked[store to it] == backfillName && (store to it) !in caughtUp
        }
        return SnapshotSubscription(
            context,
            listOf(models.getValue(type)),
            backfillStore(store, isActive),
            kernel,
            log,
            codec,
            name = backfillName,
            answers = { emptySet() },
            active = isActive,
            writeBatch = options.writeBatch,
            writesInFlight = backfillWritesInFlight(),
            gate = gate,
            epochOf = { targetType -> epochOf(store, targetType) },
            membershipHeld = membershipHeld,
            admission = throttle?.admission(isActive),
            rejected = rejectedIn(store),
        )
    }

    private fun backfillStore(
        store: String,
        active: (AggregateType) -> Boolean,
    ): SnapshotStore {
        val target = targets.stores.getValue(store)
        val limiter = throttle ?: return target
        return ThrottledBackfillStore(
            target,
            limiter,
            capInFlight = true,
            active = active,
            membershipHeld = membershipHeld,
        )
    }

    private fun backfillWritesInFlight(): Int? {
        val configured = options.writesInFlight
        val limit = throttle?.slotLimit
        return when {
            configured == null -> null
            limit == null -> configured
            else -> minOf(configured, limit)
        }
    }

    private companion object {
        /** The maintenance's own: these lines moved from it, and an operator's filter names it. */
        val logger = KotlinLogging.logger(SnapshotMaintenance::class.java.name)
    }
}
