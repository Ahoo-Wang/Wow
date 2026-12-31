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
import org.junit.jupiter.api.Test

/** The stale mark a write leaves in a snapshot's document: an incomplete snapshot's own version (#10399), or a higher. */
class ElasticsearchIncompleteSnapshotTest {
    private fun snapshot(schemaFingerprint: String) = SnapshotRecord.of(
        ref = AggregateType("shop", "order").ref("t1", "o-1"),
        version = 5,
        schemaFingerprint = schemaFingerprint,
        state = "{}",
        firstEventTime = 1,
        lastEventTime = 1,
        appendId = "append-5",
    )

    private val complete = snapshot("0123456789abcdef")
    private val incomplete = snapshot("0123456789abcdef without *")

    /** The mark [snapshot]'s write leaves over a document marked at [stored], or over none marked. */
    private fun markOf(snapshot: SnapshotRecord, stored: Int?): Int? = ElasticsearchSnapshotDocuments.staleVersionOf(
        ElasticsearchSnapshotDocuments.written(snapshot, ElasticsearchSnapshotDocuments.document(complete, stored)),
    )

    @Test
    fun `an incomplete snapshot is stale from its write on, at its version or the higher one of a mark it met`() {
        ElasticsearchSnapshotDocuments.staleVersionOf(ElasticsearchSnapshotDocuments.written(incomplete))
            .assert().isEqualTo(5)
        listOf(null, 4, 5, 6).map { markOf(incomplete, it) }.assert().containsExactly(5, 5, 5, 6)
    }

    @Test
    fun `a complete snapshot keeps no mark but one of a higher version`() {
        ElasticsearchSnapshotDocuments.staleVersionOf(ElasticsearchSnapshotDocuments.written(complete))
            .assert().isNull()
        listOf(null, 4, 5, 6).map { markOf(complete, it) }.assert().containsExactly(null, null, null, 6)
    }
}
