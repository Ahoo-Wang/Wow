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

package me.ahoo.wow.mongo.snapshot

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.SCHEMA_FINGERPRINT
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.STALE_VERSION
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.junit.jupiter.api.Test

/** What a write of an incomplete snapshot (#10399) says of the stale mark, and that a complete one's says nothing. */
class MongoIncompleteSnapshotWritesTest {
    private fun snapshot(schemaFingerprint: String) = SnapshotRecord.of(
        ref = AggregateType("shop", "order").ref("t1", "o-1"),
        version = 5,
        schemaFingerprint = schemaFingerprint,
        state = "{}",
        firstEventTime = 1,
        lastEventTime = 1,
    )

    private val complete = snapshot("0123456789abcdef")
    private val incomplete = snapshot("0123456789abcdef without *")

    @Test
    fun `an incomplete snapshot's update should mark it stale in the same write, never under a higher mark`() {
        val update = MongoSnapshotWrites.updateOf(incomplete)
        update["\$max"].assert().isEqualTo(BsonDocument(STALE_VERSION, BsonInt32(5)))
        update.getDocument("\$set").assert().doesNotContainKey(STALE_VERSION)
        MongoSnapshotWrites.updateOf(complete).assert().doesNotContainKey("\$max")
    }

    @Test
    fun `a batch should write an incomplete snapshot over a marked document, and a complete one over none`() {
        val incompleteGuard = MongoSnapshotWrites.unmarkedGuardOf(incomplete)
        incompleteGuard.assert().doesNotContainKey(STALE_VERSION)
        incompleteGuard.assert().containsKey(MongoSnapshotStore.CLAIM_EPOCH)
        val completeGuard = MongoSnapshotWrites.unmarkedGuardOf(complete)
        completeGuard.assert().containsKey(STALE_VERSION)
        completeGuard.assert().containsKey(MongoSnapshotStore.CLAIM_EPOCH)
    }

    @Test
    fun `only a complete snapshot should clear a mark, of a version up to its own, and over itself alone`() {
        MongoSnapshotWrites.clearGuardOf(complete, null).assert().isNull()
        MongoSnapshotWrites.clearGuardOf(complete, 6).assert().isNull()
        MongoSnapshotWrites.clearGuardOf(incomplete, 5).assert().isNull()
        val guard = MongoSnapshotWrites.clearGuardOf(complete, 5) as BsonDocument
        guard.getString(SCHEMA_FINGERPRINT).value.assert().isEqualTo(complete.schemaFingerprint)
        guard[STALE_VERSION].assert().isEqualTo(BsonDocument("\$lte", BsonInt32(5)))
    }
}
