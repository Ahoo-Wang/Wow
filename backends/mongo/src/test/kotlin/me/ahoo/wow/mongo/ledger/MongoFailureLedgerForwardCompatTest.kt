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

import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.amended
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

class MongoFailureLedgerForwardCompatTest {
    private val subscription = SubscriptionId("shop", "projection")
    private val ref = AggregateType("shop", "order").ref("t", "o-1")

    private fun ledger(collection: MongoCollection<Document>): MongoFailureLedger {
        val database: MongoDatabase = mockk(relaxed = true) {
            every { withCodecRegistry(any()) } answers { self as MongoDatabase }
            every { withWriteConcern(any()) } answers { self as MongoDatabase }
            every { withReadPreference(any()) } answers { self as MongoDatabase }
            every { withTimeout(any(), any()) } answers { self as MongoDatabase }
            every { getCollection(any()) } returns collection
        }
        val client: MongoClient = mockk {
            every { getDatabase("wow") } returns database
        }
        return MongoFailureLedger(
            client = client,
            databaseName = "wow",
            dispatcher = Dispatchers.Unconfined,
            ddl = Ddl.NONE,
        )
    }

    private fun storedDocument(request: String?, retrySpec: Document? = null): Document = Document()
        .append(MongoFailureLedger.SUBSCRIPTION_CONTEXT, subscription.context)
        .append(MongoFailureLedger.SUBSCRIPTION, subscription.name)
        .append(MongoFailureLedger.CONTEXT, ref.type.context)
        .append(MongoFailureLedger.AGGREGATE_NAME, ref.type.name)
        .append(MongoFailureLedger.TENANT_ID, ref.tenantId)
        .append(MongoFailureLedger.AGGREGATE_ID, ref.id)
        .append(MongoFailureLedger.PARTITION, 0)
        .append(MongoFailureLedger.FROM_VERSION, 2)
        .append(MongoFailureLedger.REASON, "boom")
        .append(MongoFailureLedger.FAILED_AT, 100L)
        .append(MongoFailureLedger.FROM_POSITION, null)
        .append(MongoFailureLedger.SKIP_ONLY, false)
        .append(MongoFailureLedger.FROM_INCARNATION, null)
        .append(MongoFailureLedger.RETRIES, 0)
        .append(MongoFailureLedger.LAST_RETRY_AT, null)
        .append(MongoFailureLedger.RETRY_SPEC, retrySpec)
        .append(MongoFailureLedger.RECOVERABLE, "unknown")
        .append(MongoFailureLedger.REQUEST, request)
        .append(MongoFailureLedger.NEXT_ATTEMPT_AT, null)
        .append(MongoFailureLedger.REVISION, 1L)

    @Test
    fun `keptRetrySpec clears on null and merges known fields over an existing retry_spec object`() {
        MongoFailureLedger.keptRetrySpec(null).toJson().assert().isEqualTo("""{"${'$'}literal": null}""")
        val spec = Document(MongoFailureLedger.MAX_RETRIES, 5)
            .append(MongoFailureLedger.INITIAL_BACKOFF, 2_000L)
            .append(MongoFailureLedger.CLAIM_TTL, 10_000L)
        val merged = MongoFailureLedger.keptRetrySpec(spec).toJson()
        merged.assert().contains("\$cond", "\$type", "\$retry_spec", "\"object\"", "\$mergeObjects", "\$literal")
    }

    @Test
    fun `parked keeps an unknown request distinct from absent and ApplyRetrySpec merges retry_spec atomically`(): Unit =
        runBlocking {
            val storedSpec = Document(MongoFailureLedger.MAX_RETRIES, 3)
                .append(MongoFailureLedger.INITIAL_BACKOFF, 1_000L)
                .append(MongoFailureLedger.CLAIM_TTL, 5_000L)
                .append("max_backoff_millis", 60_000L)
            val document = storedDocument(request = "later-request", retrySpec = storedSpec)
            val updatedDocument = Document(document).append(MongoFailureLedger.REVISION, 2L)
            val filter = slot<Bson>()
            val pipeline = slot<List<Document>>()
            val collection: MongoCollection<Document> = mockk {
                val found: FindIterable<Document> = mockk { every { first() } returns document }
                every { find(any<Bson>()) } returns found
                every {
                    findOneAndUpdate(capture(filter), capture(pipeline), any<FindOneAndUpdateOptions>())
                } returns updatedDocument
            }

            val store = ledger(collection)
            val read = store.parked(subscription, ref)!!
            read.request.assert().isNull()
            read.unknownRequest.assert().isEqualTo("later-request")
            read.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)

            val amended = store.amend(
                subscription,
                ref,
                ParkedAmendment.ApplyRetrySpec(ParkedRetrySpec(5, 2.seconds, 10.seconds), failedAt = 100L),
            )!!
            amended.unknownRequest.assert().isEqualTo("later-request")
            val setStage = pipeline.captured.single().get("\$set", Document::class.java)
            val retrySpecExpr = setStage.get(MongoFailureLedger.RETRY_SPEC, Document::class.java).toJson()
            retrySpecExpr.assert().contains("\$mergeObjects", "\$retry_spec")
            // Direct update touches only retry_spec, next_attempt_at and revision; never overwrites where/why parked.
            setStage.containsKey(MongoFailureLedger.FROM_VERSION).assert().isFalse()
            setStage.containsKey(MongoFailureLedger.REQUEST).assert().isFalse()
            filter.captured.toBsonDocument().toJson().assert().contains("failed_at", "100")
        }

    @Test
    fun `replace preserves known and unknown requests and conditions on revision and failed_at`(): Unit = runBlocking {
        val storedSpec = Document(MongoFailureLedger.MAX_RETRIES, 3)
            .append(MongoFailureLedger.INITIAL_BACKOFF, 1_000L)
            .append(MongoFailureLedger.CLAIM_TTL, 5_000L)
            .append("max_backoff_millis", 60_000L)
        val unknownDoc = storedDocument(request = "later-request", retrySpec = storedSpec)
        val knownDoc = storedDocument(request = "retry")
        val filter = slot<Bson>()
        val pipeline = slot<List<Document>>()
        val collection: MongoCollection<Document> = mockk {
            val found: FindIterable<Document> = mockk {
                every { first() } returnsMany listOf(unknownDoc, knownDoc)
            }
            every { find(any<Bson>()) } returns found
            every { updateOne(capture(filter), capture(pipeline)) } returns UpdateResult.acknowledged(1L, 1L, null)
        }

        val store = ledger(collection)
        val spec = ParkedRetrySpec(5, 2.seconds, 10.seconds)

        val unknownRead = store.parked(subscription, ref)!!
        val unknownAmended = unknownRead.amended(ParkedAmendment.ApplyRetrySpec(spec))!!
        store.replace(unknownAmended, unknownRead.revision, unknownRead.failedAt).assert().isTrue()
        val unknownSet = pipeline.captured.single().get("\$set", Document::class.java)
        unknownSet.get(MongoFailureLedger.RETRY_SPEC, Document::class.java).toJson()
            .assert().contains("\$mergeObjects", "\$retry_spec")
        unknownSet.get(MongoFailureLedger.REQUEST, Document::class.java).toJson()
            .assert().contains("\$in", "\$request", "later-request")
        filter.captured.toBsonDocument().toJson().assert().contains("revision", "failed_at")

        val knownRead = store.parked(subscription, ref)!!
        val knownAmended = knownRead.amended(ParkedAmendment.ApplyRetrySpec(spec))!!
        store.replace(knownAmended, knownRead.revision, knownRead.failedAt).assert().isTrue()
        val knownSet = pipeline.captured.single().get("\$set", Document::class.java)
        knownSet.get(MongoFailureLedger.REQUEST, Document::class.java).toJson()
            .assert().contains("\$in", "\$request", "\"retry\"")
    }
}
