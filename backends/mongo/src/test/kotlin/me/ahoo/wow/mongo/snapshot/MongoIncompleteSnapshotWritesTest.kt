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

import com.mongodb.MongoClientSettings
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.CLAIM_EPOCH
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.SCHEMA_FINGERPRINT
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.STALE_VERSION
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.STATE_REVISION
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.VERSION
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.StoredHead
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.Document
import org.junit.jupiter.api.Test

/** What a write of an incomplete snapshot (#10399) and head-CAS writes say of `stale_version` and the 4-field guard. */
class MongoIncompleteSnapshotWritesTest {
    private val ref = AggregateType("shop", "order").ref("t1", "o-1")

    private fun snapshot(schemaFingerprint: String) = SnapshotRecord.of(
        ref = ref,
        version = 5,
        schemaFingerprint = schemaFingerprint,
        state = "{}",
        firstEventTime = 1,
        lastEventTime = 1,
        appendId = "append-5",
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
        incompleteGuard.assert().containsKey(CLAIM_EPOCH)
        val completeGuard = MongoSnapshotWrites.unmarkedGuardOf(complete)
        completeGuard.assert().containsKey(STALE_VERSION)
        completeGuard.assert().containsKey(CLAIM_EPOCH)
    }

    @Test
    fun `headFilter pins version, state_revision, claim_epoch, and stale_version without schema_fingerprint`() {
        val registry = MongoClientSettings.getDefaultCodecRegistry()
        val marked = MongoSnapshotWrites.headFilter(ref, StoredHead(4, 2, 3, 4))
            .toBsonDocument(Document::class.java, registry)
        val markedClauses = marked.getArray("\$and").map { it.asDocument() }
        markedClauses.first { it.containsKey(VERSION) }.getInt32(VERSION).value.assert().isEqualTo(4)
        markedClauses.first { it.containsKey(STATE_REVISION) }.getInt32(STATE_REVISION).value.assert().isEqualTo(2)
        markedClauses.first { it.containsKey(CLAIM_EPOCH) }.getInt32(CLAIM_EPOCH).value.assert().isEqualTo(3)
        markedClauses.first { it.containsKey(STALE_VERSION) }.getInt32(STALE_VERSION).value.assert().isEqualTo(4)
        marked.toJson().contains(SCHEMA_FINGERPRINT).assert().isFalse()

        val epochZero = MongoSnapshotWrites.headFilter(ref, StoredHead(4, 1, 0, null))
            .toBsonDocument(Document::class.java, registry)
        val zeroClauses = epochZero.getArray("\$and").map { it.asDocument() }
        zeroClauses.any { it.containsKey("\$or") }.assert().isTrue()
        zeroClauses.first { it.containsKey(STALE_VERSION) }.isNull(STALE_VERSION).assert().isTrue()
    }

    @Test
    fun `writeOf sets stale_version when non-null and unsets it when null`() {
        val clean = MongoSnapshotWrites.writeOf(complete, null)
        clean.getDocument("\$set").assert().doesNotContainKey(STALE_VERSION)
        clean.getDocument("\$unset").assert().containsKey(STALE_VERSION)

        val marked = MongoSnapshotWrites.writeOf(complete, 6)
        marked.getDocument("\$set")[STALE_VERSION].assert().isEqualTo(BsonInt32(6))
        marked.getDocument("\$unset").assert().doesNotContainKey(STALE_VERSION)
    }
}
