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

package me.ahoo.wow.mongo.ledger

import com.mongodb.client.model.Updates
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.ledger.AwaitedReceipts
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.bson.Document
import org.junit.jupiter.api.Test

/** What an entry of the ledger keeps besides its parking, or once it ended, in a document ([MongoLedgerRemains]). */
class MongoLedgerRemainsTest {
    private val pending = AwaitedReceipts.of(3, 2, true, linkedSetOf("c-2", "c-1"))
    private val entry = ParkedAggregate(
        subscription = SubscriptionId("shop", "projection"),
        ref = AggregateType("shop", "order").ref("t", "o-1"),
        parkingId = "park-1",
        partition = 2,
        fromVersion = 3,
        reason = "boom",
        failedAt = 100L,
    )

    private fun inserted(entry: ParkedAggregate): Document =
        Document().also { MongoLedgerRemains.appendTo(it, entry) }

    /** The update from [before] to [after] as JSON, null when it changes nothing of it. */
    private fun updated(before: ParkedAggregate, after: ParkedAggregate): String? =
        MongoLedgerRemains.updates(before, after).takeIf { it.isNotEmpty() }
            ?.let { Updates.combine(it).toBsonDocument().toJson() }

    @Test
    fun `an entry that skipped and awaits nothing says only that it parks its aggregate`() {
        val document = inserted(entry)
        document.assert().isEqualTo(Document(MongoLedgerRemains.PARKED, true))
        MongoLedgerRemains.skippedOf(document).assert().isNull()
        MongoLedgerRemains.awaitedOf(document).assert().isNull()
    }

    @Test
    fun `what was skipped and what is awaited read back as they were inserted`() {
        val skipped = SkippedRange.of(500, 1)
        listOf(
            pending,
            AwaitedReceipts.of(3, 0, false, emptySet(), ReceiptMark.of(4, 41)),
            AwaitedReceipts.of(9, 1, false, setOf("c-1"), ReceiptMark.of(0, Long.MAX_VALUE, "topic-1")),
            AwaitedReceipts.of(1, 0, false, emptySet(), receipt = null, skippedVersions = setOf(1, 3)),
            AwaitedReceipts.of(2, 1, true, setOf("c-1"), ReceiptMark.of(4, 41), setOf(Int.MAX_VALUE)),
        ).forEach { awaited ->
            val document = inserted(entry.copyWith(parked = false, skipped = skipped, awaited = awaited))
            document.getBoolean(MongoLedgerRemains.PARKED).assert().isFalse()
            MongoLedgerRemains.skippedOf(document).assert().isEqualTo(skipped)
            MongoLedgerRemains.awaitedOf(document).assert().isEqualTo(awaited)
        }
    }

    @Test
    fun `commands are stored in order, and a member a later version wrote is passed over`() {
        val document = inserted(entry.copyWith(awaited = pending))
        val awaited = document.get(MongoLedgerRemains.AWAITED, Document::class.java)
        awaited.getList("commands", String::class.java).assert().containsExactly("c-1", "c-2")
        awaited.append("later", 1)
        MongoLedgerRemains.awaitedOf(document).assert().isEqualTo(pending)
    }

    @Test
    fun `the versions skipped are stored in order, and left out when there are none`() {
        fun stored(awaited: AwaitedReceipts): Document =
            inserted(entry.copyWith(awaited = awaited)).get(MongoLedgerRemains.AWAITED, Document::class.java)
        stored(pending).containsKey("skippedVersions").assert().isFalse()
        stored(pending.copyWith(skippedVersions = linkedSetOf(3, 1)))
            .getList("skippedVersions", Int::class.javaObjectType).assert().containsExactly(1, 3)
    }

    @Test
    fun `an update writes only what changed, and takes off what is gone`() {
        val holding = entry.copyWith(skipped = SkippedRange.of(3, 9), awaited = pending)
        updated(holding, holding.copyWith(nextAttemptAt = 9, revision = 1)).assert().isNull()

        updated(entry, entry.copyWith(parked = false, skipped = SkippedRange.of(3, 9)))!!.assert()
            .contains(""""parked": false""", """"skipped": {"from": 3, "through": 9}""")
            .doesNotContain("awaited", "unset")
        updated(entry, entry.copyWith(awaited = pending))!!.assert()
            .contains(""""awaited": {"version": 3""", """"commands": ["c-1", "c-2"]""")
            .doesNotContain("parked", "skipped", "receipt")
        updated(holding, entry)!!.assert()
            .contains("\$unset", "skipped", "awaited")
            .doesNotContain("\$set", "parked")
    }

    @Test
    fun `how far entries are held back is a field of its own, left out while the ledger was told of none`() {
        inserted(entry.copyWith(heldThrough = 41)).getLong(MongoLedgerRemains.HELD_THROUGH).assert().isEqualTo(41L)
        inserted(entry).containsKey(MongoLedgerRemains.HELD_THROUGH).assert().isFalse()

        val held = entry.copyWith(heldThrough = 41)
        updated(held, held.copyWith(reason = "again")).assert().isNull()
        updated(entry, held)!!.assert().contains("\$set", """"held_through": 41""").doesNotContain("parked")
        updated(held, entry)!!.assert().contains("\$unset", "held_through").doesNotContain("\$set")
    }

    @Test
    fun `awaited receipts round-trip coveredVersions and omit the field when empty`() {
        val plain = entry.copyWith(awaited = AwaitedReceipts.of(1, 0, false, setOf("c-1")))
        val plainDoc = inserted(plain)
        plainDoc.get(MongoLedgerRemains.AWAITED, Document::class.java).containsKey("coveredVersions").assert().isFalse()
        MongoLedgerRemains.awaitedOf(plainDoc).assert().isEqualTo(plain.awaited)

        val awaited = AwaitedReceipts.of(1, 0, false, emptySet(), coveredVersions = setOf(4, 2))
        val covered = entry.copyWith(awaited = awaited)
        val coveredDoc = inserted(covered)
        coveredDoc.get(MongoLedgerRemains.AWAITED, Document::class.java)
            .getList("coveredVersions", Int::class.javaObjectType).assert().containsExactly(2, 4)
        MongoLedgerRemains.awaitedOf(coveredDoc).assert().isEqualTo(covered.awaited)
    }
}
