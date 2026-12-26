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
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.ParkedAggregate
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

    private fun storedDocument(
        request: String?,
        recoverable: String = "unknown",
        retrySpec: Document? = null,
    ): Document = Document()
        .append(MongoFailureLedger.SUBSCRIPTION_CONTEXT, subscription.context)
        .append(MongoFailureLedger.SUBSCRIPTION, subscription.name)
        .append(MongoFailureLedger.CONTEXT, ref.type.context)
        .append(MongoFailureLedger.AGGREGATE_NAME, ref.type.name)
        .append(MongoFailureLedger.TENANT_ID, ref.tenantId)
        .append(MongoFailureLedger.AGGREGATE_ID, ref.id)
        .append(MongoFailureLedger.PARKING_ID, "park-1")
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
        .append(MongoFailureLedger.RECOVERABLE, recoverable)
        .append(MongoFailureLedger.REQUEST, request)
        .append(MongoFailureLedger.NEXT_ATTEMPT_AT, null)
        .append(MongoFailureLedger.REVISION, 1L)
        .append(MongoLedgerRemains.PARKED, true)

    @Test
    fun `parked keeps unknown request and unknown recoverable distinct and replace diffs columns`(): Unit =
        runBlocking {
            val storedSpec = Document(MongoFailureLedger.MAX_RETRIES, 3)
                .append(MongoFailureLedger.INITIAL_BACKOFF, 1_000L)
                .append(MongoFailureLedger.CLAIM_TTL, 5_000L)
                .append("max_backoff_millis", 60_000L)
            val document = storedDocument(
                request = "later-request",
                recoverable = "later-mark",
                retrySpec = storedSpec,
            )
            val filter = slot<Bson>()
            val update = slot<Bson>()
            val collection: MongoCollection<Document> = mockk {
                val found: FindIterable<Document> = mockk { every { first() } returns document }
                every { find(any<Bson>()) } returns found
                every { updateOne(capture(filter), capture(update)) } returns UpdateResult.acknowledged(1L, 1L, null)
            }

            val store = ledger(collection)
            val read = store.parked(subscription, ref)!!
            read.request.assert().isNull()
            read.unknownRequest.assert().isEqualTo("later-request")
            read.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
            read.unknownRecoverable.assert().isEqualTo("later-mark")

            // Unchanged retry_spec, request, and recoverable are NOT rewritten at all by replace.
            val scheduled = read.copyWith(nextAttemptAt = 500L, revision = 2L)
            store.replace(read, scheduled).assert().isTrue()
            filter.captured.toBsonDocument().toJson().assert()
                .contains(""""parking_id": "park-1"""")
                .contains(""""revision": 1""")
            update.captured.toBsonDocument().toJson().assert()
                .contains(""""next_attempt_at": 500""")
                .contains(""""revision": 2""")
                .doesNotContain("retry_spec", "recoverable", "request", "reason")

            // Updating known retry_spec fields on an existing object uses dotted paths so unknown sub-fields survive.
            val specUpdated = read.copyWith(retrySpec = ParkedRetrySpec(5, 2.seconds, 10.seconds), revision = 2L)
            store.replace(read, specUpdated).assert().isTrue()
            update.captured.toBsonDocument().toJson().assert()
                .contains("retry_spec.max_retries")
                .contains("retry_spec.initial_backoff_millis")
                .contains("retry_spec.claim_ttl_millis")
                .doesNotContain("recoverable", "request")
        }

    @Test
    fun `hold raises the revision and what is held back in one update, touching no other field`(): Unit = runBlocking {
        val filter = slot<Bson>()
        val update = slot<Bson>()
        val collection: MongoCollection<Document> = mockk {
            every { updateOne(capture(filter), capture(update)) } returns UpdateResult.acknowledged(1L, 1L, null)
        }
        ledger(collection).hold(subscription, ref, through = 41L).assert().isTrue()
        filter.captured.toBsonDocument().toJson().assert()
            .contains(""""parked": true""")
            .doesNotContain("revision", "failed_at")
        update.captured.toBsonDocument().assert().isEqualTo(
            BsonDocument.parse(
                """{"${'$'}inc": {"revision": {"${'$'}numberLong": "1"}},""" +
                    """ "${'$'}max": {"held_through": {"${'$'}numberLong": "41"}}}""",
            ),
        )
        assertThrownBy<IllegalArgumentException> {
            runBlocking { ledger(collection).hold(subscription, ref, through = -1L) }
        }
    }

    @Test
    fun `insert uses hinted setOnInsert preserving unknownRequest and unknownRecoverable and handles duplicate key`():
        Unit = runBlocking {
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
        val dupKey = MongoCommandException(
            BsonDocument("code", BsonInt32(11000)).append("errmsg", BsonString("E11000 duplicate key")),
            ServerAddress(),
        )
        val capturedUpdate = slot<Bson>()
        val capturedOptions = slot<UpdateOptions>()
        val collection: MongoCollection<Document> = mockk {
            every { namespace } returns MongoNamespace("wow", MongoFailureLedger.DEFAULT_COLLECTION)
            every { listIndexes() } returns indexes
            every { updateOne(any<Bson>(), capture(capturedUpdate), capture(capturedOptions)) } returns
                UpdateResult.acknowledged(0L, 0L, BsonString("upserted")) andThenThrows dupKey
        }
        val entry = ParkedAggregate(
            subscription = subscription,
            ref = ref,
            parkingId = "park-1",
            partition = 0,
            fromVersion = 2,
            reason = "boom",
            failedAt = 100L,
            request = null,
            unknownRequest = "later-request",
            unknownRecoverable = "later-mark",
        )
        val store = ledger(collection)
        store.replace(null, entry).assert().isTrue()
        capturedOptions.captured.isUpsert.assert().isTrue()
        capturedOptions.captured.hintString.assert().isEqualTo(MongoFailureLedger.LEDGER_KEY)
        capturedUpdate.captured.toBsonDocument().toJson().assert()
            .contains("\$setOnInsert", "later-request", "later-mark")
        store.replace(null, entry).assert().isFalse()
    }
}
