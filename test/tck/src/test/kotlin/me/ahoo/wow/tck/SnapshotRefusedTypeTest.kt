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
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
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

        private fun refusal(aggregateName: String) = IllegalStateException("Table for [$aggregateName] is missing.")

        override suspend fun save(snapshot: SnapshotRecord): Boolean {
            if (snapshot.ref.type.name != made) throw refusal(snapshot.ref.type.name)
            val current = stored[snapshot.ref]
            if (current != null && snapshot.version <= current.version) return false
            stored[snapshot.ref] = snapshot
            return true
        }

        override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> = when (mode) {
            Mode.THROWS_ALL -> snapshots.map { snapshot ->
                if (save(snapshot)) SnapshotSaveOutcome.Written else SnapshotSaveOutcome.Refused
            }

            Mode.WRONG_OUTCOME -> snapshots.map { snapshot ->
                if (snapshot.ref.type.name != made) {
                    SnapshotSaveOutcome.Refused
                } else if (save(snapshot)) {
                    SnapshotSaveOutcome.Written
                } else {
                    SnapshotSaveOutcome.Refused
                }
            }

            Mode.CONTRACT -> snapshots.map { snapshot ->
                if (snapshot.ref.type.name != made) {
                    SnapshotSaveOutcome.Failed(refusal(snapshot.ref.type.name))
                } else if (save(snapshot)) {
                    SnapshotSaveOutcome.Written
                } else {
                    SnapshotSaveOutcome.Refused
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
