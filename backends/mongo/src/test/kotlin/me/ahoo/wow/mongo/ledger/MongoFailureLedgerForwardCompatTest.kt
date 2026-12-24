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

import com.mongodb.MongoCommandException
import com.mongodb.MongoNamespace
import com.mongodb.ServerAddress
import com.mongodb.client.FindIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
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
    fun `parked keeps an unknown request distinct from absent and replace merges retry_spec`(): Unit = runBlocking {
        val storedSpec = Document(MongoFailureLedger.MAX_RETRIES, 3)
            .append(MongoFailureLedger.INITIAL_BACKOFF, 1_000L)
            .append(MongoFailureLedger.CLAIM_TTL, 5_000L)
            .append("max_backoff_millis", 60_000L)
        val document = storedDocument(request = "later-request", retrySpec = storedSpec)
        val pipeline = slot<List<Document>>()
        val collection: MongoCollection<Document> = mockk {
            val found: FindIterable<Document> = mockk { every { first() } returns document }
            every { find(any<Bson>()) } returns found
            every { updateOne(any<Bson>(), capture(pipeline)) } returns UpdateResult.acknowledged(1L, 1L, null)
        }

        val store = ledger(collection)
        val read = store.parked(subscription, ref)!!
        read.request.assert().isNull()
        read.unknownRequest.assert().isEqualTo("later-request")
        read.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)

        val amended = store.amend(
            subscription,
            ref,
            ParkedAmendment.ApplyRetrySpec(ParkedRetrySpec(5, 2.seconds, 10.seconds)),
        )!!
        amended.unknownRequest.assert().isEqualTo("later-request")
        val setStage = pipeline.captured.single().get("\$set", Document::class.java)
        val retrySpecExpr = setStage.get(MongoFailureLedger.RETRY_SPEC, Document::class.java).toJson()
        retrySpecExpr.assert().contains("\$mergeObjects", "\$retry_spec")
        val requestExpr = setStage.get(MongoFailureLedger.REQUEST, Document::class.java).toJson()
        requestExpr.assert().contains("\$in", "\$request", "later-request")
    }

    @Test
    fun `amend preserves a known request wire name on replace`(): Unit = runBlocking {
        val document = storedDocument(request = "retry")
        val pipeline = slot<List<Document>>()
        val collection: MongoCollection<Document> = mockk {
            val found: FindIterable<Document> = mockk { every { first() } returns document }
            every { find(any<Bson>()) } returns found
            every { updateOne(any<Bson>(), capture(pipeline)) } returns UpdateResult.acknowledged(1L, 1L, null)
        }

        val store = ledger(collection)
        val amended = store.amend(
            subscription,
            ref,
            ParkedAmendment.ApplyRetrySpec(ParkedRetrySpec(5, 2.seconds, 10.seconds)),
        )!!
        amended.request.assert().isEqualTo(LedgerRequest.RETRY)
        amended.unknownRequest.assert().isNull()
        val setStage = pipeline.captured.single().get("\$set", Document::class.java)
        val requestExpr = setStage.get(MongoFailureLedger.REQUEST, Document::class.java).toJson()
        requestExpr.assert().contains("\$in", "\$request", "\"retry\"")
    }

    @Test
    fun `revision amendments fence on both revision and parking failure time (#9385)`(): Unit = runBlocking {
        val spec = ParkedRetrySpec(3, 5.seconds, 10.seconds)

        suspend fun filterJson(amendment: ParkedAmendment): String {
            val filter = slot<Bson>()
            val collection: MongoCollection<Document> = mockk {
                every {
                    findOneAndUpdate(
                        capture(filter),
                        any<Bson>(),
                        any<FindOneAndUpdateOptions>(),
                    )
                } returns null
            }
            ledger(collection).amend(subscription, ref, amendment).assert().isNull()
            return filter.captured.toBsonDocument().toJson()
        }

        val fenced = listOf(
            ParkedAmendment.ClaimRetry(2L, 500L, 100L),
            ParkedAmendment.Schedule(2L, 600L, 100L),
            ParkedAmendment.ClaimRequest(2L, 700L, 100L),
            ParkedAmendment.TakeRequest(2L, 100L),
            ParkedAmendment.Restate(2L, "restated", 200L, 1, 150L, spec, Recoverable.UNRECOVERABLE, 100L),
        )
        fenced.forEach { amendment ->
            val json = filterJson(amendment)
            json.assert()
                .describedAs("$amendment filter")
                .contains(""""revision": 2""")
                .contains(""""failed_at": 100""")
        }

        val unfenced = listOf(
            ParkedAmendment.ClaimRetry(2L, 500L, null),
            ParkedAmendment.Schedule(2L, 600L, null),
            ParkedAmendment.ClaimRequest(2L, 700L, null),
            ParkedAmendment.TakeRequest(2L, null),
            ParkedAmendment.Restate(2L, "restated", 200L, 1, 150L, spec, Recoverable.UNRECOVERABLE, null),
        )
        unfenced.forEach { amendment ->
            val json = filterJson(amendment)
            json.assert()
                .describedAs("$amendment filter")
                .contains(""""revision": 2""")
                .doesNotContain("failed_at")
        }

        // Sent for whatever a parked aggregate holds back, it is one command too, on whichever parking is there (#10760).
        filterJson(ParkedAmendment.Hold).assert().doesNotContain("revision", "failed_at")
    }

    private fun ledgerWithKeyIndex(
        onUpdate: (Bson, List<Document>, UpdateOptions) -> UpdateResult,
    ): MongoFailureLedger {
        val keyIndex = Document("name", MongoFailureLedger.LEDGER_KEY)
            .append("unique", true)
            .append(
                "key",
                Document(MongoFailureLedger.SERVICE, 1)
                    .append(MongoFailureLedger.SUBSCRIPTION_CONTEXT, 1)
                    .append(MongoFailureLedger.SUBSCRIPTION, 1)
                    .append(MongoFailureLedger.CONTEXT, 1)
                    .append(MongoFailureLedger.AGGREGATE_NAME, 1)
                    .append(MongoFailureLedger.TENANT_ID, 1)
                    .append(MongoFailureLedger.AGGREGATE_ID, 1),
            )
        val indexes: ListIndexesIterable<Document> = mockk {
            every { into(any<MutableCollection<Document>>()) } answers {
                firstArg<MutableCollection<Document>>().apply { add(keyIndex) }
            }
        }
        val collection: MongoCollection<Document> = mockk {
            every { namespace } returns MongoNamespace("wow", MongoFailureLedger.DEFAULT_COLLECTION)
            every { listIndexes() } returns indexes
            every { updateOne(any<Bson>(), any<List<Document>>(), any<UpdateOptions>()) } answers {
                onUpdate(firstArg(), secondArg(), thirdArg())
            }
        }
        return ledger(collection)
    }

    @Test
    fun `adopt builds atomic filter and pipeline preserving unknownRequest, claim TTL, and operator state (#8961)`():
        Unit = runBlocking {
        val spec = ParkedRetrySpec(4, 2.seconds, 10.seconds)
        var capturedFilter: Bson? = null
        var capturedPipeline: List<Document>? = null
        val storeFull = ledgerWithKeyIndex { filter, pipeline, _ ->
            capturedFilter = filter
            capturedPipeline = pipeline
            UpdateResult.acknowledged(0L, 0L, BsonString("upserted"))
        }
        val unknownClaimed = ParkedAggregate(
            subscription = subscription,
            ref = ref,
            partition = 0,
            fromVersion = 2,
            reason = "boom",
            failedAt = 100L,
            retrySpec = spec,
            recoverable = Recoverable.UNRECOVERABLE,
            nextAttemptAt = 700L,
            unknownRequest = "later-request",
        )
        storeFull.adopt(unknownClaimed).assert().isTrue()
        capturedFilter!!.toBsonDocument().toJson().assert()
            .contains("\$or", "from_version", "request", "recoverable", "retry_spec")
        val fullSet = capturedPipeline!!.single().get("\$set", Document::class.java)
        fullSet.get(MongoFailureLedger.REQUEST, Document::class.java).toJson().assert().contains("later-request")
        fullSet.get(MongoFailureLedger.NEXT_ATTEMPT_AT, Document::class.java).toJson().assert().contains("700")
        fullSet.get(MongoFailureLedger.RETRY_SPEC, Document::class.java).toJson().assert().contains("\$retry_spec")
    }

    @Test
    fun `adopt clears schedule without request and handles matched and duplicate-key no-op updates (#8961)`(): Unit =
        runBlocking {
            val dupKey = MongoCommandException(
                BsonDocument("code", BsonInt32(11000)).append("errmsg", BsonString("E11000 duplicate key")),
                ServerAddress(),
            )
            var capturedPlainFilter: Bson? = null
            var capturedPlainPipeline: List<Document>? = null
            val storePlain = ledgerWithKeyIndex { filter, pipeline, options ->
                capturedPlainFilter = filter
                capturedPlainPipeline = pipeline
                if (options.isUpsert) {
                    throw dupKey
                }
                UpdateResult.acknowledged(0L, 0L, null)
            }
            val plainScheduled = ParkedAggregate(
                subscription = subscription,
                ref = ref,
                partition = 0,
                fromVersion = 3,
                reason = "boom",
                failedAt = 100L,
                nextAttemptAt = 999L,
            )
            storePlain.adopt(plainScheduled).assert().isFalse()
            capturedPlainFilter!!.toBsonDocument().toJson().assert()
                .doesNotContain("\$or")
                .contains("from_version")
            val plainSet = capturedPlainPipeline!!.single().get("\$set", Document::class.java)
            plainSet.get(MongoFailureLedger.NEXT_ATTEMPT_AT, Document::class.java).toJson().assert()
                .doesNotContain("999")
                .contains(""""${'$'}literal": null""")

            val storeMatched = ledgerWithKeyIndex { _, _, _ -> UpdateResult.acknowledged(1L, 1L, null) }
            storeMatched.adopt(plainScheduled.copyWith(request = LedgerRequest.SKIP)).assert().isTrue()
        }
}
