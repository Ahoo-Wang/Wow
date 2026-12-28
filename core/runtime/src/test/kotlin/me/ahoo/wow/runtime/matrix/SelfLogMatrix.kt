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

package me.ahoo.wow.runtime.matrix

import me.ahoo.wow.test.matrix.MatrixKey

/**
 * A row of the self-log family (#7611): the change between version N and N+1 of a service's own aggregate, whose log
 * and snapshot store are shared across both versions during an upgrade.
 */
enum class SelfLogRow(override val key: String, val alias: String? = null) : MatrixKey {
    /** Event renamed `ItemPut`, with `@Alias("ItemAdded")`. */
    RENAME_SIMPLE("rename-simple", "ItemAdded"),

    /** Event renamed `ItemPut`, with `@Alias("shop.cart.ItemAdded")`. */
    RENAME_FULL("rename-full", SelfLogVersions.ITEM_ADDED),

    /** Event raised to revision 2, with an `@Upgrade` from revision 1. */
    REVISION("revision"),

    /** Event renamed `ItemPut` and raised to revision 2, with an `@Upgrade` from revision 1. */
    RENAME_AND_REVISION("rename-and-revision", "ItemAdded"),

    /** An optional property added to the event at the same revision. */
    OPTIONAL_PROPERTY("optional-property"),

    /** An optional property added to the event at the same revision, which N+1 evolves its state from. */
    OPTIONAL_PROPERTY_SOURCED("optional-property-sourced"),

    /** A `@Sensitive` value added to the event at revision 2, with an `@Upgrade` from revision 1. */
    SENSITIVE_ADDED("sensitive-added"),

    /** Event retired: N+1 lists `shop.cart.ItemAdded` in `retiredEvents` and produces it no more. */
    RETIRED("retired"),

    /** A new event type (`CouponApplied`) added in N+1 that N has no model type for. */
    EVENT_ADDED("event-added"),

    /** The aggregate state gains a property at the same state revision (different schema fingerprint). */
    STATE_SCHEMA("state-schema"),

    /** The aggregate state gains a property with a raised state revision (revision 2). */
    STATE_SCHEMA_REVISION("state-schema-revision"),
    ;

    /** Whether a node of N cannot decode N+1's commit from the log. */
    val unreadByN: Boolean
        get() = when (this) {
            RENAME_SIMPLE, RENAME_FULL, REVISION, RENAME_AND_REVISION, SENSITIVE_ADDED, EVENT_ADDED -> true
            OPTIONAL_PROPERTY, OPTIONAL_PROPERTY_SOURCED, RETIRED, STATE_SCHEMA, STATE_SCHEMA_REVISION -> false
        }

    /** Whether N+1's state has a different schema or state revision from N's, so cross-version snapshots do not fit. */
    val changesStateSchema: Boolean
        get() = this == STATE_SCHEMA || this == STATE_SCHEMA_REVISION

    /** Whether N leaves out a property of N+1's event, so N+1 does not go on from the snapshot N writes of it. */
    val leftOutByN: Boolean
        get() = this == OPTIONAL_PROPERTY || this == OPTIONAL_PROPERTY_SOURCED
}

/**
 * A column of the self-log family (#7611): one node running against its own context's log and snapshot store holding
 * commits of the adjacent version.
 */
enum class SelfLogColumn(override val key: String) : MatrixKey {
    /** A command on a node of N (cold cache), the aggregate's log holding N+1's commit. */
    N_DECIDES_ON_N1("n-decides-on-n1"),

    /**
     * A node of N holding a cached state from before a partition moved (N -> N+1 -> N) reloads it before deciding
     * both a mutating command and an unchanged command.
     */
    N_CACHED_ON_N1("n-cached-on-n1"),

    /** A command on a node of N+1 over N's history. */
    N1_DECIDES_ON_N("n1-decides-on-n"),

    /** A subscription of the producer's own context on a node of N over N+1's commit. */
    N_HANDLES_N1("n-handles-n1"),

    /** A subscription of the producer's own context on a node of N+1 over N's commit. */
    N1_HANDLES_N("n1-handles-n"),

    /** The aggregate's snapshot written by one version and loaded by the other (both N -> N+1 and N+1 -> N). */
    SNAPSHOTS("snapshots"),

    /**
     * N+1 commits, a node of N takes the partition over and writes the aggregate's snapshot, and a node of N+1 loads it
     * (#10399).
     */
    SNAPSHOT_BY_N_OF_N1("snapshot-by-n-of-n1"),
}

/** What a cell of the self-log family made of the cross-version history. */
sealed interface SelfLogAnswer {
    /**
     * Every committed event reached the deciding node or own-context subscription with the exact state, class and
     * values promised by its contract, and incompatible snapshots were skipped in favour of replaying the log.
     */
    data object Delivered : SelfLogAnswer

    /**
     * The node succeeded while skipping [detail] (an explicitly retired event, or a new defaulted event field on an
     * older node of N): permitted ONLY for those cases (Art. 10).
     */
    data class ValueSkipped(val detail: String) : SelfLogAnswer

    /**
     * The node failed visibly without silently dropping a commit: the command answered FAILED to its caller (naming
     * the unreadable event and committing nothing), or the own-context subscription parked the aggregate.
     */
    data object FailedVisibly : SelfLogAnswer

    /** A committed event was silently skipped or omitted while the command succeeded or the subscription moved on. */
    data class Lost(val detail: String) : SelfLogAnswer

    /** A committed event or state arrived with wrong class, wrong values, or a mismatched snapshot. */
    data class Altered(val detail: String) : SelfLogAnswer
}
