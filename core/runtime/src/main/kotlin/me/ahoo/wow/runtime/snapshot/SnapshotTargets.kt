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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.spi.snapshot.SnapshotStore

/**
 * Where an aggregate type's snapshots are written: its [store], the one the write side reads as its cache and
 * its state reads read, and, when its queries read another, that store's [copy], written by a subscription of its own.
 */
@InternalWowApi
@Poko
class SnapshotPlacement(
    val store: String,
    val copy: String? = null,
    /** The generation of the type's own table in [store] (`.snapshot.generation`). */
    val generation: Int = 1,
    /** The generation of its copy's table in [copy] (`.query.snapshot.generation`). */
    val copyGeneration: Int = 1,
) {
    init {
        require(store.isNotBlank()) { "A snapshot placement names its store." }
        require(copy == null || copy.isNotBlank() && copy != store) {
            "A snapshot copy names a store other than the type's own, $store."
        }
        require(generation >= 1 && copyGeneration >= 1) { "A snapshot table's generation starts at 1." }
    }

    /** The configured generation of the type's table in [target], its own store or its copy. */
    fun generationOf(target: String): Int = if (target == copy) copyGeneration else generation

    /** Whether [target] is the type's copy, read by its queries, rather than its own store. */
    fun isCopy(target: String): Boolean = target == copy

    /** The stores that keep the type's snapshots: its own, then its copy. */
    val targets: List<String> get() = listOfNotNull(store, copy)

    /** The store the type's snapshot queries read: its copy when it has one, else its own. */
    val query: String get() = copy ?: store
}

/**
 * The snapshot targets of one bounded context: its snapshot [stores] by name, and the [placement] of
 * each aggregate type, [fallback] for a type that has none: by default the [default] store alone.
 *
 * Each store has a built-in subscription, with its own checkpoints, which writes the snapshots of every type it is
 * a target of, as the type's own store or as its copy ([subscriptionOf]): `wow.snapshot` for the [default] store, and
 * `wow.snapshot:<store>` for each other one. A store keeps its subscription, and its checkpoints, whatever role it
 * plays for which type. The `snapshot` hop of a wait is the subscription of the type's own store; no caller spells a
 * store's subscription in a wait.
 *
 * A cache miss loads each type's snapshot from its own store as [loading] holds it ([loads]): the store as it is, or
 * behind a gate that skips its loads while it does not answer ([withLoads]).
 *
 * [apart] tells the types whose own store is on another database than their log ([isApart]), and [placed] whether a
 * store, own or copy, is, where the host's configuration tells the databases; null where it does not ([placedBy]).
 */
@InternalWowApi
class SnapshotTargets(
    val default: String,
    val stores: Map<String, SnapshotStore>,
    placements: Map<AggregateType, SnapshotPlacement> = emptyMap(),
    val fallback: SnapshotPlacement = SnapshotPlacement(default),
    private val loading: Map<String, SnapshotStore> = stores,
    private val apart: (AggregateType) -> Boolean = { false },
    private val placed: (String, AggregateType) -> Boolean? = { _, _ -> null },
) {
    private val placements: Map<AggregateType, SnapshotPlacement> = placements.toMap()

    init {
        require(default in stores) { "The default snapshot store $default is not one of ${stores.keys}." }
        val missing = (this.placements.values + fallback).flatMap { it.targets }.filter { it !in stores }.distinct()
        require(missing.isEmpty()) { "The snapshot targets $missing name no snapshot store of ${stores.keys}." }
        require(loading.keys == stores.keys) { "The loads ${loading.keys} are of the stores ${stores.keys}." }
    }

    /** Where [type]'s snapshots are written. */
    fun placementOf(type: AggregateType): SnapshotPlacement = placements[type] ?: fallback

    /** The configured generation of [type]'s table in [store] ([SnapshotPlacement.generationOf]). */
    fun generationOf(store: String, type: AggregateType): Int = placementOf(type).generationOf(store)

    /**
     * Whether [type]'s own store is on another database than its log, so that one can be restored to another point in
     * time than the other: a state read then proves the snapshot against the log before it answers it.
     */
    fun isApart(type: AggregateType): Boolean = apart(type)

    /**
     * Whether the snapshots of [type] that [store] keeps may be of another point in time than its log: when the two are
     * on different databases, as [placedBy] tells. Where nothing tells, [isApart] for the type's own store, and always
     * for its copy, a store of another name: one taken for apart that is not costs a rebuild a read of the log for each
     * snapshot, and a node on standby an answer that its freshness is unknown, never a wrong one.
     */
    fun isApart(store: String, type: AggregateType): Boolean =
        placed(store, type) ?: (placementOf(type).isCopy(store) || isApart(type))

    /** These targets, each store of which is apart from a type's log as [placed] tells, own and copy alike ([isApart]). */
    internal fun placedBy(placed: (String, AggregateType) -> Boolean?): SnapshotTargets =
        SnapshotTargets(default, stores, placements, fallback, loading, apart, placed)

    /** The store [type]'s snapshots are read from by its commands and its state reads: its own. */
    fun primaryOf(type: AggregateType): SnapshotStore = stores.getValue(placementOf(type).store)

    /** The snapshots each type's own store keeps: what the state reads and the write side read. */
    val primary: SnapshotStore = SnapshotStoreRouter.of(
        stores.getValue(fallback.store),
        this.placements.mapValues { (_, placement) -> stores.getValue(placement.store) },
    )

    /**
     * [primary] as a cache miss loads it, the kernel's and the shared states' reads that replay the log for a load that
     * fails: each type's own store as [loading] holds it.
     */
    val loads: SnapshotStore = SnapshotStoreRouter.of(
        loading.getValue(fallback.store),
        this.placements.mapValues { (_, placement) -> loading.getValue(placement.store) },
    )

    /** These targets, each store's cache-miss loads through what [gate] makes of it, by the store's name. */
    fun withLoads(gate: (String, SnapshotStore) -> SnapshotStore): SnapshotTargets {
        val gated = stores.mapValues { (name, store) -> gate(name, store) }
        return SnapshotTargets(default, stores, placements, fallback, gated, apart, placed)
    }

    /**
     * The subscription that writes the snapshots [store] keeps, own or copied: `wow.snapshot` for the [default] store,
     * `wow.snapshot:<store>` for another.
     */
    fun subscriptionOf(store: String): String = subscriptionOf(store, store == default)

    /** The subscription of [type]'s own store: the one whose handling ends a wait's `snapshot` hop. */
    fun primarySubscriptionOf(type: AggregateType): String = subscriptionOf(placementOf(type).store)

    /** The subscription that writes the store [type]'s queries read: its copy's when it has one, else its own's. */
    fun querySubscriptionOf(type: AggregateType): String = subscriptionOf(placementOf(type).query)

    /**
     * The name of the subscription that backfills [type]'s target [store] at its record's [generation],
     * `wow.snapshot:<store>#<aggregate>`: the store's own, the default one's too, since another store may be the
     * default one next, and its backfill then would go on from this one's checkpoints. One name per generation, `@<n>`
     * above 1, so that a renewed table is read from the log's beginning; a node configured at another generation runs
     * the record's, never two beside each other.
     */
    fun backfillNameOf(store: String, type: AggregateType, generation: Int): String =
        "${subscriptionOf(store, default = false)}#${type.name}" + if (generation > 1) "@$generation" else ""

    /**
     * The stores that are a target of one of [types], each with the types it keeps, own or copied, in the order of
     * [stores]: what the maintenance claims and rebuilds.
     */
    fun storesOf(types: Collection<AggregateType>): Map<String, Set<AggregateType>> {
        val byStore = LinkedHashMap<String, MutableSet<AggregateType>>()
        stores.keys.forEach { store ->
            types.filter { store in placementOf(it).targets }.takeIf { it.isNotEmpty() }?.let {
                byStore[store] = it.toCollection(LinkedHashSet())
            }
        }
        return byStore
    }

    @InternalWowApi
    companion object {
        /** The one snapshot [store] of a context, named [name]: every type's only target. */
        @JvmStatic
        fun single(store: SnapshotStore, name: String = DEFAULT_STORE): SnapshotTargets =
            SnapshotTargets(name, mapOf(name to store))

        /** The subscription that writes [store] while it is a context's [default] one, or while it is another. */
        internal fun subscriptionOf(store: String, default: Boolean): String =
            if (default) SystemSubscriptions.SNAPSHOT else "${SystemSubscriptions.SNAPSHOT}:$store"

        /** The name of the default store when the host names none. */
        const val DEFAULT_STORE: String = "default"
    }
}
