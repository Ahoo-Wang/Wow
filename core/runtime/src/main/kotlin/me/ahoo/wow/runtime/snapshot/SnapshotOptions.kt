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
import me.ahoo.wow.kernel.KernelOptions
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The tuning of each context's [SnapshotMaintenance]: it runs every [maintenanceInterval]; an in-place rebuild
 * rewrites [rebuildPageSize] snapshots a page, at most [rebuildMaxPages] pages a run, under a lease of [leaseTtl]; a
 * node is a member of its state revision from when it is ready to join until it stops, heartbeated every third of
 * [memberTtl] whatever its runs take, and stays one for [memberTtl] after its last heartbeat, so a rollback waits up to
 * that long after the last node of the higher revision is gone (none when it leaves gracefully). A node on standby has
 * its prepare's one heartbeat only: [memberTtl] after its start, a node of a lower revision rolls its claim back. The
 * snapshot subscriptions write at most [writeBatch] snapshots of a partition with one
 * [me.ahoo.wow.spi.snapshot.SnapshotStore.saveAll]. A command's cache miss, and a shared state's, waits at most
 * [loadTimeout] for a snapshot before it replays the log ([me.ahoo.wow.kernel.KernelOptions.snapshotLoadTimeout]).
 * With [writesInFlight], the subscriptions run that many writes at once over the store's own
 * [me.ahoo.wow.spi.snapshot.SnapshotStore.writesInFlight]: a seam for measuring the count, bound to no configuration
 * and internal like the constructor; null, the store's. Once the writes follow their backlog it fixes the count,
 * steady and behind alike. Backfill writes across all aggregate types and target stores of a context can be bounded
 * with [backfillMaxConcurrentWrites] (`0` bounds none), [backfillWriteRate] snapshots a second (`0` bounds none), and
 * [backfillWriteShare] of wall time per active write slot (`1.0` adds no rest).
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
@InternalWowApi
@Poko
class SnapshotOptions @InternalWowApi constructor(
    val maintenanceInterval: Duration = DEFAULT_MAINTENANCE_INTERVAL,
    val rebuildPageSize: Int = DEFAULT_REBUILD_PAGE_SIZE,
    val rebuildMaxPages: Int = DEFAULT_REBUILD_MAX_PAGES,
    val leaseTtl: Duration = DEFAULT_TTL,
    val memberTtl: Duration = DEFAULT_TTL,
    val writeBatch: Int = DEFAULT_WRITE_BATCH,
    val loadTimeout: Duration = KernelOptions.DEFAULT_SNAPSHOT_LOAD_TIMEOUT,
    @property:InternalWowApi
    val writesInFlight: Int? = null,
    val backfillMaxConcurrentWrites: Int = DEFAULT_BACKFILL_MAX_CONCURRENT_WRITES,
    val backfillWriteRate: Int = DEFAULT_BACKFILL_WRITE_RATE,
    val backfillWriteShare: Double = DEFAULT_BACKFILL_WRITE_SHARE,
) {
    init {
        require(maintenanceInterval.isPositive()) { "The snapshot maintenance runs at a positive interval." }
        require(rebuildPageSize >= 1) { "A rebuild rewrites at least one snapshot a page." }
        require(rebuildMaxPages >= 1) { "A rebuild rewrites at least one page a run." }
        require(leaseTtl > maintenanceInterval) { "The rebuild lease outlives the interval between runs." }
        require(memberTtl.isPositive()) { "A revision membership lasts a positive time." }
        require(writeBatch >= 1) { "A snapshot write holds at least one snapshot." }
        require(loadTimeout.isPositive()) { "A snapshot load's timeout is positive." }
        require(writesInFlight == null || writesInFlight >= 1) { "The snapshot writes run at least one at a time." }
        require(backfillMaxConcurrentWrites >= 0) {
            "The concurrent backfill writes are never negative; 0 bounds none."
        }
        require(backfillWriteRate >= 0) {
            "The backfill write rate is never negative; 0 bounds none."
        }
        require(isValidBackfillWriteShare(backfillWriteShare)) {
            "A backfill takes a share of the time between $MIN_BACKFILL_WRITE_SHARE and 1."
        }
    }

    /** This [SnapshotOptions] with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    @Suppress("LongParameterList")
    fun copyWith(
        maintenanceInterval: Duration = this.maintenanceInterval,
        rebuildPageSize: Int = this.rebuildPageSize,
        rebuildMaxPages: Int = this.rebuildMaxPages,
        leaseTtl: Duration = this.leaseTtl,
        memberTtl: Duration = this.memberTtl,
        writeBatch: Int = this.writeBatch,
        loadTimeout: Duration = this.loadTimeout,
        writesInFlight: Int? = this.writesInFlight,
        backfillMaxConcurrentWrites: Int = this.backfillMaxConcurrentWrites,
        backfillWriteRate: Int = this.backfillWriteRate,
        backfillWriteShare: Double = this.backfillWriteShare,
    ): SnapshotOptions = SnapshotOptions(
        maintenanceInterval = maintenanceInterval,
        rebuildPageSize = rebuildPageSize,
        rebuildMaxPages = rebuildMaxPages,
        leaseTtl = leaseTtl,
        memberTtl = memberTtl,
        writeBatch = writeBatch,
        loadTimeout = loadTimeout,
        writesInFlight = writesInFlight,
        backfillMaxConcurrentWrites = backfillMaxConcurrentWrites,
        backfillWriteRate = backfillWriteRate,
        backfillWriteShare = backfillWriteShare,
    )

    @InternalWowApi
    companion object {
        val DEFAULT_MAINTENANCE_INTERVAL: Duration = 5.seconds
        const val DEFAULT_REBUILD_PAGE_SIZE: Int = 100
        const val DEFAULT_REBUILD_MAX_PAGES: Int = 10
        val DEFAULT_TTL: Duration = 30.seconds

        /** How many snapshots one write of a partition holds at most, by default. */
        const val DEFAULT_WRITE_BATCH: Int = 256

        /** No concurrency cap across backfill subscriptions by default. */
        const val DEFAULT_BACKFILL_MAX_CONCURRENT_WRITES: Int = 0

        /** No snapshot-per-second rate cap on backfill writes by default. */
        const val DEFAULT_BACKFILL_WRITE_RATE: Int = 0

        /** Full wall-time share on backfill writes by default (no pause between writes). */
        const val DEFAULT_BACKFILL_WRITE_SHARE: Double = 1.0

        /** Minimum valid wall-time share for backfill writes (`0.1%`, rest multiplier at most `999x`). */
        const val MIN_BACKFILL_WRITE_SHARE: Double = 0.001

        /** Whether [share] is in `[MIN_BACKFILL_WRITE_SHARE, 1.0]`. */
        fun isValidBackfillWriteShare(share: Double): Boolean =
            share >= MIN_BACKFILL_WRITE_SHARE && share <= 1.0
    }
}

/**
 * Whether the snapshots of an aggregate type are being rebuilt or backfilled: its primary target is
 * not caught up, so a query of them answers with `rebuilding`; and the store that target's table was removed from under
 * its record ([removedFrom]), so a query of them is refused.
 */
@InternalWowApi
fun interface SnapshotStatus {
    fun rebuilding(type: AggregateType): Boolean

    /**
     * The store, by name, the table [type]'s snapshot queries read was removed from under its record, or null while it
     * is there; none is removed by default.
     */
    fun removedFrom(type: AggregateType): String? = null
}
