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

package me.ahoo.wow.elasticsearch.snapshot

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Test

/** Pure unit coverage of [ElasticsearchSnapshotDecisions] across version, state revision, epoch, and stale guards. */
class ElasticsearchSnapshotDecisionsTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("tenant", "o-1")

    private fun record(
        version: Int,
        stateRevision: Int = 1,
        epoch: Int = 1,
        fingerprint: String = "fp-1",
    ) = SnapshotRecord(
        ref = ref,
        version = version,
        schemaFingerprint = fingerprint,
        state = """{"v":$version}""",
        firstEventTime = 1L,
        lastEventTime = version.toLong(),
        stateRevision = stateRevision,
        epoch = epoch,
        appendId = "append-$version",
    )

    private fun stored(record: SnapshotRecord, staleVersion: Int? = null) =
        Stored(ElasticsearchSnapshotDocuments.document(record, staleVersion), seqNo = 1L, primaryTerm = 1L)

    @Test
    fun `lower-epoch or unclaimed save over higher-epoch row writes with stale mark and answers WrittenPending`() {
        val current = stored(record(version = 5, stateRevision = 1, epoch = 2))
        listOf(1, 0).forEach { lowerEpoch ->
            val incoming = record(version = 6, stateRevision = 1, epoch = lowerEpoch)
            val decision = ElasticsearchSnapshotDecisions.saveOver(incoming, current) as Decision.Write
            decision.result.assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
            ElasticsearchSnapshotDocuments.versionOf(decision.document).assert().isEqualTo(6)
            ElasticsearchSnapshotDocuments.claimEpochOf(decision.document).assert().isEqualTo(lowerEpoch)
            ElasticsearchSnapshotDocuments.staleVersionOf(decision.document).assert().isEqualTo(6)
        }
        // Existing higher stale mark is preserved.
        val alreadyStale = stored(record(version = 5, stateRevision = 1, epoch = 2), staleVersion = 9)
        val decision = ElasticsearchSnapshotDecisions.saveOver(record(version = 6, epoch = 1), alreadyStale)
            as Decision.Write
        decision.result.assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
        ElasticsearchSnapshotDocuments.staleVersionOf(decision.document).assert().isEqualTo(9)
    }

    @Test
    fun `any write leaving a non-null stale_version answers WrittenPending, clean writes answer Written`() {
        // Fresh incomplete insert carries stale_version -> WrittenPending.
        val incomplete = record(version = 3, epoch = 2, fingerprint = "fp-1 without Field")
        val insertedIncomplete = ElasticsearchSnapshotDecisions.saveOver(incomplete, null) as Decision.Write
        insertedIncomplete.result.assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
        ElasticsearchSnapshotDocuments.staleVersionOf(insertedIncomplete.document).assert().isEqualTo(3)

        // Same-epoch update that still preserves a higher stale mark -> WrittenPending.
        val higherStale = stored(record(version = 2, stateRevision = 2, epoch = 2), staleVersion = 6)
        val stillStale = ElasticsearchSnapshotDecisions.saveOver(
            record(version = 4, stateRevision = 2, epoch = 2),
            higherStale,
        ) as Decision.Write
        stillStale.result.assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
        ElasticsearchSnapshotDocuments.staleVersionOf(stillStale.document).assert().isEqualTo(6)

        // Same-epoch update reaching stale_version clears stale_version -> Written.
        val cleared = ElasticsearchSnapshotDecisions.saveOver(
            record(version = 6, stateRevision = 2, epoch = 2),
            higherStale,
        ) as Decision.Write
        cleared.result.assert().isEqualTo(SnapshotSaveOutcome.Written)
        ElasticsearchSnapshotDocuments.staleVersionOf(cleared.document).assert().isNull()
    }

    @Test
    fun `equal or older version refusal is strictly asymmetric on claim epoch`() {
        val newerEpoch = stored(record(version = 10, stateRevision = 1, epoch = 2))
        // Lower or zero epoch replaying older or equal version never marks newer-epoch healthy row stale.
        listOf(record(5, epoch = 1), record(10, epoch = 1), record(5, epoch = 0)).forEach { replay ->
            val decision = ElasticsearchSnapshotDecisions.saveOver(replay, newerEpoch)
            decision.assert().isInstanceOf(Decision.Keep::class.java)
            decision.result.assert().isEqualTo(SnapshotSaveOutcome.Refused)
        }

        // Higher positive epoch meeting older-epoch row at same or lower version marks it stale and RefusedPending.
        val olderEpoch = stored(record(version = 5, stateRevision = 1, epoch = 1))
        val mark = ElasticsearchSnapshotDecisions.saveOver(record(version = 5, epoch = 2), olderEpoch)
            as Decision.Write
        mark.result.assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        ElasticsearchSnapshotDocuments.staleVersionOf(mark.document).assert().isEqualTo(5)

        // Already-stale row returns RefusedPending without redundant write when stale version is already sufficient.
        val staleRow = stored(record(version = 5, stateRevision = 1, epoch = 2), staleVersion = 5)
        val keepPending = ElasticsearchSnapshotDecisions.saveOver(record(version = 4, epoch = 1), staleRow)
        keepPending.assert().isInstanceOf(Decision.Keep::class.java)
        keepPending.result.assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
    }

    @Test
    fun `pendingOf decodes full SnapshotTag including staleVersion`() {
        val doc = ElasticsearchSnapshotDocuments.document(record(version = 7, epoch = 2), staleVersion = 9)
        val pending = ElasticsearchSnapshotDecisions.pendingOf(type, doc)
        val expected = SnapshotTag(version = 7, epoch = 2, schemaFingerprint = "fp-1", staleVersion = 9)
        pending.ref.assert().isEqualTo(ref)
        pending.tag.assert().isEqualTo(expected)
    }
}
