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

package me.ahoo.wow.migrate

import me.ahoo.wow.api.aggregate.AggregateType
import java.util.TreeSet

/**
 * The snapshots one run of [SnapshotWriter] computed without a field of their events, as no class of the V10 model
 * reads it: how many ([count]), and the names of the fields, each once and sorted: the first [MAX_NAMES], and whether
 * there are more. The names alone, never a value. The run adds to them from one thread at a time.
 */
internal class IncompleteSnapshots {
    private val names = TreeSet<String>()
    private var more = false

    /** The incomplete snapshots, those the store already held at their version among them. */
    var count: Long = 0
        private set

    /** Adds those of [written] whose state lacks a field; an instance that failed (null) has no snapshot. */
    fun add(written: List<SnapshotWriter.Written?>) {
        written.mapNotNull { it?.leftOut }.filter { it.isNotEmpty() }.forEach { leftOut ->
            count++
            leftOut.forEach { hold(it) }
        }
    }

    private fun hold(name: String) {
        if (name == MANY) {
            more = true
            return
        }
        names += name
        if (names.size > MAX_NAMES) {
            names.pollLast()
            more = true
        }
    }

    /** What a person has to know of those of [aggregate], written as snapshots of [type]; null when there are none. */
    fun warning(aggregate: NineXAggregate, type: AggregateType, hasAccess: Boolean = false): String? {
        if (count == 0L) {
            return null
        }
        val fields = when {
            names.isEmpty() -> "too many to name"
            more -> "${names.joinToString()} and more"
            else -> names.joinToString()
        }
        val access = if (hasAccess) ", and @Access attributes are withheld," else ""
        return "WARNING $aggregate: $count V10 snapshots of $type are incomplete, as no class of the V10 model reads " +
            "these fields of their events: $fields. The snapshot table stays rebuilding: true (Wow-Freshness: " +
            "rebuilding)$access until each field is read by a property or named in @JsonIgnoreProperties on its class."
    }

    companion object {
        private const val MAX_NAMES = 128

        /** What the kernel names in place of the fields of a state that lacks too many to name. */
        private const val MANY = "*"

        /** Warning when this run wrote no incomplete snapshot itself, yet pending rows remain in the table. */
        fun pendingWarning(
            type: AggregateType,
            hasAccess: Boolean,
            incomplete: Long,
            hasPending: Boolean,
        ): String? {
            if (incomplete != 0L || !hasPending) return null
            val access = if (hasAccess) ", and @Access attributes may remain withheld," else ""
            return "WARNING $type: its snapshot table holds pending snapshots (from an earlier run or a claim epoch " +
                "change). The snapshot table stays rebuilding: true (Wow-Freshness: rebuilding)$access until any " +
                "unread fields are resolved (check with migrate-data check --decode) and V10 nodes rewrite them."
        }

        /** Warning when an already-completed access walk cannot be reopened while incomplete or pending rows exist. */
        fun completedWalkWarning(type: AggregateType, schema: String, incomplete: Long): String {
            val detail = if (incomplete > 0L) {
                "$incomplete of its snapshots were computed without fields that no class of its model reads: " +
                    "unstamped streams are left to the wow.access subscription once V10 nodes read every field"
            } else {
                "its snapshot table holds pending snapshots (from an earlier run or a claim epoch change): " +
                    "any unstamped streams are left to the wow.access subscription once V10 nodes rewrite them"
            }
            return "WARNING $type: its access walk was already recorded as completed for the schema [$schema], so it " +
                "stays completed, even though $detail."
        }
    }
}
