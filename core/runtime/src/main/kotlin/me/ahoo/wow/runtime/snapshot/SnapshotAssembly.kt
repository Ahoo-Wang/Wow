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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap

/**
 * The snapshot parts of one bounded [context] on a node, as the node assembles them: the [snapshotted]
 * models written to the [targets], a [SnapshotSubscription] per target store, the [readers] they are of the context's
 * shared states, and the context's [SnapshotMaintenance], each over the context's [kernel], [log] and [codec]. Nothing
 * when the context has no targets.
 */
internal class SnapshotAssembly(
    private val context: String,
    private val targets: SnapshotTargets?,
    val snapshotted: List<AggregateModel<*>>,
    private val kernel: Kernel,
    private val log: EventLog,
    private val codec: EventCodec,
    /** How the backfills' rebuilds and the [refreshes] replay the log ([SnapshotMaintenance]). */
    private val gate: ReplayGate = ReplayGate.OPEN,
    /** The aggregates [kernel] offers, whose snapshots the maintenance writes again. */
    private val refreshes: SnapshotRefreshes = SnapshotRefreshes(context),
    /** Shared claim epochs per `(store, type)` for snapshot saves. */
    private val epochs: ClaimEpochs<Pair<String, AggregateType>> = ClaimEpochs(),
    /** Whether this node's model membership is held; gates snapshot saves. */
    private val membershipHeld: () -> Boolean = { true },
    /** Counts the snapshots the subscriptions and the audit reject, each by the store that holds it ([SnapshotRejected]). */
    private val observer: Observer = Observer.NONE,
) {
    /** The aggregate types each target store keeps, own or copied. */
    private val stores: Map<String, Set<AggregateType>> = targets?.storesOf(snapshotted.map { it.type }).orEmpty()

    /** The shared state readers of the snapshot subscriptions: each target store's, of the types it keeps. */
    val readers: Map<String, Set<AggregateType>> =
        stores.entries.associate { (store, types) -> targets!!.subscriptionOf(store) to types }

    /** `(store, type)` tables currently backfilling via their store's own subscription (`SnapshotFill.SUBSCRIPTION`). */
    private val subscriptionBackfilling: MutableSet<Pair<String, AggregateType>> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var sharedThrottle: BackfillThrottle? = null

    private fun throttleOf(options: SnapshotOptions): BackfillThrottle? =
        sharedThrottle ?: BackfillThrottle.of(options)?.also { sharedThrottle = it }

    /**
     * The subscription of each target store, reading [views], writing at most [options]' write batch of snapshots at a
     * time and its writes in flight at once over the store's own count when given, and remembering what it wrote of at
     * most [capacity] aggregates, the shared states' own capacity. It answers the `snapshot` hop of the types it is the
     * own store of, and the `queryable` hop of those whose queries read it.
     */
    fun subscriptions(views: SharedStates, options: SnapshotOptions, capacity: Int): List<SnapshotSubscription> {
        val throttle = throttleOf(options)
        return stores.map { (store, types) ->
            val raw = targets!!.stores.getValue(store)
            val backfilling: (AggregateType) -> Boolean = { type -> (store to type) in subscriptionBackfilling }
            val storeTarget = throttle?.let {
                ThrottledBackfillStore(raw, it, capInFlight = false, active = backfilling, membershipHeld = membershipHeld)
            } ?: raw
            SnapshotSubscription(
                context,
                snapshotted.filter { it.type in types },
                storeTarget,
                kernel,
                log,
                codec,
                views,
                capacity,
                name = targets.subscriptionOf(store),
                answers = { type ->
                    targets.placementOf(type).let { SnapshotSubscription.hopsOf(it.store == store, it.query == store) }
                },
                writeBatch = options.writeBatch,
                writesInFlight = options.writesInFlight,
                epochOf = { type -> epochs.get(store to type) },
                membershipHeld = membershipHeld,
                admission = throttle?.admission(backfilling),
                rejected = rejectedIn(store),
            )
        }
    }

    /**
     * What a subscription of [store], its own or a backfill's, tells of each snapshot there that it gives up: one rejected
     * for a reason is counted as [store]'s, own or copied. It is offered to the [refreshes] where [store] is its type's
     * own alone: they look at that one, and a copy says nothing of it.
     */
    private fun rejectedIn(store: String): (AggregateRef, SnapshotRejected.Reason?) -> Unit = { ref, reason ->
        if (reason != null) {
            observer.observed(SnapshotRejected(ref.type, store, reason))
        }
        if (targets?.placementOf(ref.type)?.store == store) {
            refreshes.offer(ref)
        }
    }

    /**
     * The context's maintenance, in the lease [group] of the context, when it keeps snapshots; each target store's
     * rebuilds park the snapshots they cannot rewrite under a skip ledger of their own (`skipsFor`).
     */
    fun maintenance(
        group: LeaseGroup,
        node: String,
        leases: LeaseStore,
        progress: List<LogProgress>,
        options: SnapshotOptions,
        address: () -> String,
        skipsFor: (subscriptionName: String) -> MaintenanceSkips,
        membership: ModelMembership,
    ): SnapshotMaintenance? = targets?.takeIf { snapshotted.isNotEmpty() }?.let {
        val skips = stores.keys.associateWith { store ->
            skipsFor(MaintenanceSkips.snapshotRewriteOf(store, it.default))
        }
        SnapshotMaintenance(
            context, group, node, snapshotted, it, kernel, codec, log, leases, progress, options, address,
            gate, skips, refreshes = refreshes, membership = membership, epochs = epochs, ownsMembership = false,
            backfillThrottle = throttleOf(options), subscriptionBackfilling = subscriptionBackfilling,
            rejectedIn = ::rejectedIn, observer = observer,
        )
    }
}
