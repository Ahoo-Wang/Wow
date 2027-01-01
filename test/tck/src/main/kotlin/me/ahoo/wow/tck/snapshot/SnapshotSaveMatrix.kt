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

package me.ahoo.wow.tck.snapshot

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveDecision
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.StoredHead
import me.ahoo.wow.tck.ExactJson

/**
 * Exhaustive 274-cell save-decision matrix for [SnapshotStoreSpec]: every reachable `(stored, incoming)` state
 * constructible through [SnapshotStore] (4 absent-row cells + 270 existing-row cells where `staleVersion` is absent or
 * `>= stored.version`), verified for outcome, stored row fields, and idempotency on repeat save.
 */
internal object SnapshotSaveMatrix {
    private const val INCOMING_VERSION = 5
    private const val INCOMING_REV = 2
    private const val COMPLETE_FP = "0123456789abcdef"
    private const val INCOMPLETE_FP = "0123456789abcdef without *"
    private const val CONCURRENCY = 16

    /** One cell of the matrix: optional initial row, optional stale-mark setup, and the incoming snapshot to save. */
    data class Cell(
        val id: String,
        val initial: SnapshotRecord?,
        val markAtSelf: Boolean,
        val markAbove: SnapshotRecord?,
        val expectedHead: StoredHead?,
        val incoming: SnapshotRecord,
    )

    fun cells(type: AggregateType, prefix: String): List<Cell> {
        val built = ArrayList<Cell>(274)
        var n = 0
        for (ie in listOf(0, 2)) {
            for (inc in listOf(false, true)) {
                val id = "$prefix-${n++}"
                val ref = type.ref("tenant", id)
                built += Cell(id, null, false, null, null, record(ref, INCOMING_VERSION, INCOMING_REV, ie, inc))
            }
        }
        for (sv in listOf(3, 5, 7)) {
            for (stale in listOf(null, 3, 5, 8).filter { it == null || it >= sv }) {
                for (sr in listOf(1, 2, 3)) {
                    for (ie in listOf(0, 2)) {
                        for (se in storedEpochsFor(ie)) {
                            for (inc in listOf(false, true)) {
                                built += existingCell(type, "$prefix-${n++}", sv, stale, sr, ie, se, inc)
                            }
                        }
                    }
                }
            }
        }
        return built
    }

    private fun storedEpochsFor(incomingEpoch: Int): List<Int> =
        if (incomingEpoch == 0) listOf(0, 1) else listOf(1, 2, 3)

    private fun existingCell(
        type: AggregateType,
        id: String,
        sv: Int,
        stale: Int?,
        sr: Int,
        ie: Int,
        se: Int,
        inc: Boolean,
    ): Cell {
        val ref = type.ref("tenant", id)
        val markHigher = stale != null && stale > sv
        val baseRev = if (markHigher) maxOf(sr, 2) else sr
        val initial = record(
            ref = ref,
            version = sv,
            stateRevision = baseRev,
            epoch = se,
            incomplete = false,
            state = """{"at":"old"}""",
        )
        val markAbove = if (markHigher) {
            record(
                ref = ref,
                version = stale,
                stateRevision = baseRev - 1,
                epoch = se,
                incomplete = false,
                state = """{"at":"mark"}""",
            )
        } else {
            null
        }
        // Preserve storedRev < incomingRev when baseRev was bumped from 1 to 2 for markAbove setup.
        val incRev = if (markHigher && sr == 1) INCOMING_REV + 1 else INCOMING_REV
        val incoming = record(
            ref = ref,
            version = INCOMING_VERSION,
            stateRevision = incRev,
            epoch = ie,
            incomplete = inc,
            state = """{"at":"new"}""",
        )
        return Cell(
            id = id,
            initial = initial,
            markAtSelf = stale == sv,
            markAbove = markAbove,
            expectedHead = StoredHead(sv, baseRev, se, stale),
            incoming = incoming,
        )
    }

    suspend fun verify(store: SnapshotStore, type: AggregateType, prefix: String, batched: Boolean) {
        val cells = cells(type, prefix)
        cells.size.assert().isEqualTo(274)
        seed(store, cells)
        val outcomes = saveAll(store, cells, batched)
        val loaded = store.loadAll(cells.map { it.incoming.ref })
        assertFirstRound(cells, outcomes, loaded)
        val repeats = saveAll(store, cells, batched)
        val afterRepeat = store.loadAll(cells.map { it.incoming.ref })
        assertRepeatRound(cells, repeats, loaded, afterRepeat)
    }

    private suspend fun seed(store: SnapshotStore, cells: List<Cell>) {
        store.saveAll(cells.mapNotNull { it.initial }).forEach { it.assert().isEqualTo(SnapshotSaveOutcome.Written) }
        cells.filter { it.markAtSelf }.chunked(CONCURRENCY).forEach { chunk ->
            coroutineScope {
                chunk.map { cell ->
                    async(Dispatchers.Default) { store.rebuilds.markStale(cell.incoming.ref).assert().isTrue() }
                }.awaitAll()
            }
        }
        val aboveMarks = cells.mapNotNull { it.markAbove }
        if (aboveMarks.isNotEmpty()) {
            store.saveAll(aboveMarks).forEach { it.assert().isEqualTo(SnapshotSaveOutcome.RefusedPending) }
        }
    }

    private suspend fun saveAll(
        store: SnapshotStore,
        cells: List<Cell>,
        batched: Boolean,
    ): List<SnapshotSaveOutcome> = if (batched) {
        store.saveAll(cells.map { it.incoming })
    } else {
        cells.chunked(CONCURRENCY).flatMap { chunk ->
            coroutineScope {
                chunk.map { cell -> async(Dispatchers.Default) { store.save(cell.incoming) } }.awaitAll()
            }
        }
    }

    private fun assertFirstRound(
        cells: List<Cell>,
        outcomes: List<SnapshotSaveOutcome>,
        loaded: Map<AggregateRef, SnapshotRecord>,
    ) {
        cells.zip(outcomes).forEach { (cell, actualOutcome) ->
            val decision = SnapshotSaveDecision.decide(cell.expectedHead, cell.incoming)
            val label = "cell=${cell.id} head=${cell.expectedHead} incoming=(v=${cell.incoming.version}," +
                "rev=${cell.incoming.stateRevision},e=${cell.incoming.epoch},inc=${cell.incoming.incomplete})"
            actualOutcome.assert().describedAs(label).isEqualTo(decision.outcome)
            val stored = checkNotNull(loaded[cell.incoming.ref]) { "Missing row for $label" }
            val expectedRow = when (decision) {
                is SnapshotSaveDecision.Write -> cell.incoming.copyWith(staleVersion = decision.staleVersion)
                is SnapshotSaveDecision.MarkStale -> cell.initial!!.copyWith(staleVersion = decision.staleVersion)
                is SnapshotSaveDecision.Keep -> cell.initial!!.copyWith(staleVersion = cell.expectedHead!!.staleVersion)
            }
            stored.copyWith(state = expectedRow.state).assert().describedAs(label).isEqualTo(expectedRow)
            ExactJson.of(stored.state).assert().describedAs(label).isEqualTo(ExactJson.of(expectedRow.state))
        }
    }

    private fun assertRepeatRound(
        cells: List<Cell>,
        repeats: List<SnapshotSaveOutcome>,
        loaded: Map<AggregateRef, SnapshotRecord>,
        afterRepeat: Map<AggregateRef, SnapshotRecord>,
    ) {
        cells.zip(repeats).forEach { (cell, repeatOutcome) ->
            val afterFirst = checkNotNull(loaded[cell.incoming.ref])
            val headAfterFirst = StoredHead(
                afterFirst.version,
                afterFirst.stateRevision,
                afterFirst.epoch,
                afterFirst.staleVersion,
            )
            val expectedRepeat = SnapshotSaveDecision.decide(headAfterFirst, cell.incoming)
            expectedRepeat.assert().isInstanceOf(SnapshotSaveDecision.Keep::class.java)
            repeatOutcome.assert().describedAs("repeat ${cell.id}").isEqualTo(expectedRepeat.outcome)
            afterRepeat[cell.incoming.ref].assert().describedAs("repeat row ${cell.id}").isEqualTo(afterFirst)
        }
    }

    private fun record(
        ref: AggregateRef,
        version: Int,
        stateRevision: Int,
        epoch: Int,
        incomplete: Boolean,
        state: String = """{"v":$version}""",
    ): SnapshotRecord = SnapshotRecord.of(
        ref = ref,
        version = version,
        schemaFingerprint = if (incomplete) INCOMPLETE_FP else COMPLETE_FP,
        state = state,
        firstEventTime = 100L,
        lastEventTime = 100L + version,
        stateRevision = stateRevision,
        epoch = epoch,
        appendId = "append-$version",
    )
}
