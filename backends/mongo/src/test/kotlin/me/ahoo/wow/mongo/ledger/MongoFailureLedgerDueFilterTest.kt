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

import com.mongodb.Function
import com.mongodb.client.DistinctIterable
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.MongoIterable
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/** Unit checks of [MongoFailureLedger.due] filter shapes (especially `ParkedAggregate.NEVER`) and [MongoFailureLedger.parkedSubscriptions]. */
class MongoFailureLedgerDueFilterTest {
    private val subscription = SubscriptionId("shop", "projection")
    private val ref = AggregateType("shop", "order").ref("t", "o-1")

    private fun ledger(collection: MongoCollection<Document>, service: String = "orders"): MongoFailureLedger {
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
            service = service,
            ddl = Ddl.NONE,
        )
    }

    private fun emptyFindCollection(capturedFilter: MutableList<Bson>): MongoCollection<Document> {
        val emptyMappedCursor: MongoCursor<ParkedAggregate> = mockk(relaxed = true) {
            every { hasNext() } returns false
        }
        val mapped: MongoIterable<ParkedAggregate> = mockk()
        every { mapped.iterator() } returns emptyMappedCursor
        every { (mapped as Iterable<ParkedAggregate>).iterator() } returns emptyMappedCursor
        val iterable: FindIterable<Document> = mockk()
        every { iterable.sort(any()) } returns iterable
        every { iterable.limit(any()) } returns iterable
        every { iterable.map(any<Function<Document, ParkedAggregate>>()) } returns mapped
        return mockk {
            every { find(any<Bson>()) } answers {
                capturedFilter += firstArg<Bson>()
                iterable
            }
        }
    }

    @Test
    fun `due at NEVER without cursor omits $or and next_attempt_at for single and multiple partitions`(): Unit =
        runBlocking {
            val filters = mutableListOf<Bson>()
            val store = ledger(emptyFindCollection(filters))

            store.due(subscription, listOf(7), ParkedAggregate.NEVER).assert().isEmpty()
            store.due(subscription, listOf(7, 2, 7), ParkedAggregate.NEVER).assert().isEmpty()

            filters.size.assert().isEqualTo(2)
            val singleJson = filters[0].toBsonDocument().toJson()
            singleJson.assert()
                .contains(""""service": "orders"""")
                .contains(""""subscription_context": "shop"""")
                .contains(""""subscription": "projection"""")
                .contains(""""partition": 7""")
                .doesNotContain("\$or")
                .doesNotContain("next_attempt_at")

            val multiJson = filters[1].toBsonDocument().toJson()
            multiJson.assert()
                .contains(""""partition": {"${'$'}in": [2, 7]}""")
                .doesNotContain("\$or")
                .doesNotContain("next_attempt_at")
        }

    @Test
    fun `due at NEVER with cursor simplifies upper bound and later partitions while keeping null exclusion`(): Unit =
        runBlocking {
            val filters = mutableListOf<Bson>()
            val store = ledger(emptyFindCollection(filters))

            val laterBranch =
                """{"${'$'}and": [{"service": "orders"}, {"subscription_context": "shop"}, """ +
                    """{"subscription": "projection"}, {"partition": 7}]}"""
            // 1. Cursor at scheduled timestamp < NEVER: same partition uses $gt without redundant $lte, later partitions omit next_attempt_at.
            store.due(
                subscription,
                listOf(2, 7),
                ParkedAggregate.NEVER,
                after = DueCursor.of(2, 100L, ref),
            ).assert().isEmpty()
            // 2. Cursor at null: same partition numeric branch keeps $lte: Long.MAX_VALUE so null is excluded.
            store.due(
                subscription,
                listOf(2, 7),
                ParkedAggregate.NEVER,
                after = DueCursor.of(2, null, ref),
            ).assert().isEmpty()
            // 3. Cursor at NEVER: same partition has no later-timestamp branch, later partitions omit next_attempt_at.
            store.due(
                subscription,
                listOf(2, 7),
                ParkedAggregate.NEVER,
                after = DueCursor.of(2, ParkedAggregate.NEVER, ref),
            ).assert().isEmpty()
            // 4. Cursor past all requested partitions: short-circuits without hitting MongoDB.
            store.due(
                subscription,
                listOf(2, 7),
                ParkedAggregate.NEVER,
                after = DueCursor.of(9, null, ref),
            ).assert().isEmpty()

            filters.size.assert().isEqualTo(3)
            val scheduledJson = filters[0].toBsonDocument().toJson()
            scheduledJson.assert()
                .contains(""""next_attempt_at": {"${'$'}gt": 100}""")
                .doesNotContain("${Long.MAX_VALUE}")
                .contains(laterBranch)

            val nullCursorJson = filters[1].toBsonDocument().toJson()
            nullCursorJson.assert()
                .contains(""""next_attempt_at": null""")
                .contains(""""next_attempt_at": {"${'$'}lte": ${Long.MAX_VALUE}}""")
                .contains(laterBranch)

            val neverCursorJson = filters[2].toBsonDocument().toJson()
            neverCursorJson.assert()
                .contains(""""next_attempt_at": ${Long.MAX_VALUE}""")
                .doesNotContain(""""next_attempt_at": {"${'$'}gt"""")
                .contains(laterBranch)
        }

    @Test
    fun `due at finite now keeps two-branch $or for unscheduled and scheduled entries`(): Unit = runBlocking {
        val filters = mutableListOf<Bson>()
        val store = ledger(emptyFindCollection(filters))

        store.due(subscription, listOf(3), 1_000L).assert().isEmpty()
        store.due(subscription, listOf(3), 1_000L, after = DueCursor.of(3, 500L, ref)).assert().isEmpty()

        val json = filters[0].toBsonDocument().toJson()
        json.assert()
            .contains("\$or")
            .contains(""""next_attempt_at": null""")
            .contains(""""next_attempt_at": {"${'$'}lte": 1000}""")

        val pagedJson = filters[1].toBsonDocument().toJson()
        pagedJson.assert()
            .contains(""""next_attempt_at": {"${'$'}gt": 500}""")
            .contains(""""next_attempt_at": {"${'$'}lte": 1000}""")
    }

    @Test
    fun `parkedSubscriptions groups by context, queries distinct once per context, and intersects requested names`(): Unit =
        runBlocking {
            val capturedFilters = mutableListOf<Bson>()
            val shopIterable: DistinctIterable<String> = mockDistinctIterable(listOf("sub-a", "other-unrequested"))
            val billingIterable: DistinctIterable<String> = mockDistinctIterable(emptyList())
            val collection: MongoCollection<Document> = mockk {
                every { distinct(MongoFailureLedger.SUBSCRIPTION, any<Bson>(), String::class.java) } answers {
                    val filter = secondArg<Bson>()
                    capturedFilters += filter
                    if (filter.toBsonDocument().toJson().contains(""""subscription_context": "shop"""")) {
                        shopIterable
                    } else {
                        billingIterable
                    }
                }
            }
            val store = ledger(collection)

            store.parkedSubscriptions(emptyList()).assert().isEmpty()
            verify(exactly = 0) { collection.distinct(any(), any<Bson>(), String::class.java) }

            val requested = listOf(
                SubscriptionId("shop", "sub-a"),
                SubscriptionId("shop", "sub-b"),
                SubscriptionId("billing", "inv-1"),
            )
            store.parkedSubscriptions(requested).assert().containsExactly(SubscriptionId("shop", "sub-a"))
            capturedFilters.size.assert().isEqualTo(2)
            capturedFilters[0].toBsonDocument().toJson().assert()
                .contains(""""service": "orders"""")
                .contains(""""subscription_context": "shop"""")
            capturedFilters[1].toBsonDocument().toJson().assert()
                .contains(""""service": "orders"""")
                .contains(""""subscription_context": "billing"""")
        }

    private fun mockDistinctIterable(values: List<String>): DistinctIterable<String> {
        fun cursor(): MongoCursor<String> {
            val iterator = values.iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { iterator.hasNext() }
                every { next() } answers { iterator.next() }
            }
        }
        val iterable: DistinctIterable<String> = mockk()
        every { iterable.iterator() } answers { cursor() }
        every { (iterable as Iterable<String>).iterator() } answers { cursor() }
        return iterable
    }
}
