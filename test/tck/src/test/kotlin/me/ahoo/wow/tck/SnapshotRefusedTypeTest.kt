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

package me.ahoo.wow.tck

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.tck.snapshot.SnapshotStoreSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.opentest4j.TestAbortedException

/**
 * Verifies the [SnapshotStoreSpec] `refusedTypeStore` contract case (#8050): a store that answers
 * [SnapshotSaveOutcome.Failed] with the cause `save` throws alone for a refused aggregate type in `saveAll` while
 * writing the other types' snapshots passes; one that throws for the whole batch or returns the wrong outcome fails;
 * and a spec that does not override the hook skips naming it.
 */
class SnapshotRefusedTypeTest {
    private enum class Mode { CONTRACT, THROWS_ALL, WRONG_OUTCOME }

    private class FakeSnapshotStore(
        private val made: String,
        private val mode: Mode,
    ) : SnapshotStore {
        private val stored = mutableMapOf<AggregateRef, SnapshotRecord>()

        override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore {
            override suspend fun prepare(type: AggregateType) = Unit
            override suspend fun table(type: AggregateType): SnapshotTable? = null
            override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable) = false
            override suspend fun pending(
                type: AggregateType,
                epoch: Int,
                after: AggregateRef?,
                limit: Int,
            ): List<PendingSnapshot> = emptyList()

            override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag) = false
            override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?) = false
            override suspend fun markStale(ref: AggregateRef) = false
            override suspend fun newest(type: AggregateType): SnapshotNewest = SnapshotNewest.Unsupported
            override suspend fun outdated(type: AggregateType, fingerprint: String): Boolean = false
            override suspend fun committedAfter(
                type: AggregateType,
                commitTime: Long,
                after: AggregateRef?,
                limit: Int,
            ): List<AggregateRef> = emptyList()
        }

        private fun refusal(aggregateName: String) = IllegalStateException("Table for [$aggregateName] is missing.")

        override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
            if (snapshot.ref.type.name != made) throw refusal(snapshot.ref.type.name)
            val current = stored[snapshot.ref]
            if (current != null && snapshot.version <= current.version) return SnapshotSaveOutcome.Refused
            stored[snapshot.ref] = snapshot
            return SnapshotSaveOutcome.Written
        }

        override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> = when (mode) {
            Mode.THROWS_ALL -> snapshots.map { snapshot -> save(snapshot) }

            Mode.WRONG_OUTCOME -> snapshots.map { snapshot ->
                if (snapshot.ref.type.name != made) {
                    SnapshotSaveOutcome.Refused
                } else {
                    save(snapshot)
                }
            }

            Mode.CONTRACT -> snapshots.map { snapshot ->
                if (snapshot.ref.type.name != made) {
                    SnapshotSaveOutcome.Failed(refusal(snapshot.ref.type.name))
                } else {
                    save(snapshot)
                }
            }
        }

        override suspend fun load(ref: AggregateRef): SnapshotRecord? = stored[ref]
    }

    private fun spec(mode: Mode): SnapshotStoreSpec = object : SnapshotStoreSpec() {
        override fun createStore(context: String): SnapshotStore = error("Not used.")

        override suspend fun refusedTypeStore(context: String, made: String): SnapshotStore =
            FakeSnapshotStore(made, mode)
    }

    @Test
    fun `the refused type case passes a compliant store and rejects non-compliant ones (#8050)`() {
        spec(Mode.CONTRACT).`a batch fails a refused type's snapshots alone and writes the others`()
        assertThrows<IllegalStateException> {
            spec(Mode.THROWS_ALL).`a batch fails a refused type's snapshots alone and writes the others`()
        }
        assertThrows<AssertionError> {
            spec(Mode.WRONG_OUTCOME).`a batch fails a refused type's snapshots alone and writes the others`()
        }
        // A spec that leaves refusedTypeStore at its default skips the case, naming the hook.
        val defaultSpec = object : SnapshotStoreSpec() {
            override fun createStore(context: String): SnapshotStore = error("Not used.")
        }
        assertThrows<TestAbortedException> {
            defaultSpec.`a batch fails a refused type's snapshots alone and writes the others`()
        }.message.assert().startsWith("Assumption failed: refusedTypeStore is null")
    }
}
