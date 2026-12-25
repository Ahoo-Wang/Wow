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

package me.ahoo.wow.spi.snapshot

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The four fields of a stored snapshot row that govern what an incoming [SnapshotStore.save] does to it.
 */
@InternalWowApi
data class StoredHead(
    val version: Int,
    val stateRevision: Int,
    val epoch: Int,
    val staleVersion: Int?,
) {
    init {
        require(version >= 1) { "A stored snapshot version is positive: $version." }
        require(stateRevision >= 1) { "A stored state revision is positive: $stateRevision." }
        require(epoch >= 0) { "A stored claim epoch is non-negative: $epoch." }
        staleVersion?.let { require(it >= 1) { "A stored stale version is positive: $it." } }
    }
}

/**
 * The single save-precedence rule shared across snapshot stores: given the stored row's [StoredHead] (or null when
 * absent) and an incoming [SnapshotRecord], says whether to write the incoming snapshot, raise the stored row's stale
 * mark, or keep the stored row as it is, together with the exact [SnapshotSaveOutcome] to return.
 */
@InternalWowApi
sealed interface SnapshotSaveDecision {
    /** The [SnapshotSaveOutcome] reported once this decision is applied. */
    val outcome: SnapshotSaveOutcome

    /** Write the incoming snapshot with [staleVersion] (null when clean, non-null when left pending for rebuild). */
    @InternalWowApi
    data class Write(val staleVersion: Int?) : SnapshotSaveDecision {
        override val outcome: SnapshotSaveOutcome
            get() = if (staleVersion != null) SnapshotSaveOutcome.WrittenPending else SnapshotSaveOutcome.Written
    }

    /** Refuse the incoming snapshot and raise the stored row's `stale_version` to [staleVersion]. */
    @InternalWowApi
    data class MarkStale(val staleVersion: Int) : SnapshotSaveDecision {
        override val outcome: SnapshotSaveOutcome get() = SnapshotSaveOutcome.RefusedPending
    }

    /** Leave the stored row untouched and return [outcome] ([SnapshotSaveOutcome.Refused] or `RefusedPending`). */
    @InternalWowApi
    data class Keep(override val outcome: SnapshotSaveOutcome) : SnapshotSaveDecision

    @InternalWowApi
    companion object {
        /**
         * Decides what saving [incoming] does over [stored] (null when no row exists).
         *
         * Any `staleVersion` carried on [incoming] itself is ignored: the stored stale mark derives solely from
         * [stored], [incoming]'s version, state revision, epoch, and [SnapshotRecord.incomplete].
         */
        fun decide(stored: StoredHead?, incoming: SnapshotRecord): SnapshotSaveDecision {
            if (stored == null) {
                return Write(staleAfterWrite(null, incoming))
            }
            if (incoming.version > stored.version && incoming.stateRevision >= stored.stateRevision) {
                val stale = if (incoming.epoch < stored.epoch) {
                    maxOf(stored.staleVersion ?: 0, incoming.version)
                } else {
                    staleAfterWrite(stored.staleVersion, incoming)
                }
                return Write(stale)
            }
            if (incoming.version > stored.version || stored.staleVersion != null || stored.epoch < incoming.epoch) {
                val target = maxOf(stored.staleVersion ?: 0, stored.version, incoming.version)
                return if (stored.staleVersion != null && stored.staleVersion >= target) {
                    Keep(SnapshotSaveOutcome.RefusedPending)
                } else {
                    MarkStale(target)
                }
            }
            return Keep(SnapshotSaveOutcome.Refused)
        }

        /**
         * The `stale_version` left on a row written with [incoming] over a prior stale mark [marked] (used by both
         * same-or-higher-epoch saves and `rewrite`): a prior mark strictly above [incoming]'s version stays, else an
         * incomplete [incoming] is marked at its own version, else null.
         */
        fun staleAfterWrite(marked: Int?, incoming: SnapshotRecord): Int? =
            marked?.takeIf { it > incoming.version } ?: incoming.version.takeIf { incoming.incomplete }
    }
}
