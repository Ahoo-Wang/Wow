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

import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.bson.Document
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * [MongoFailureLedger.due] reads only the due entries of the requested partitions through [MongoFailureLedger.DUE_INDEX]
 * with no blocking sort, even when most parked entries are scheduled in the future (`NEVER`) or in other partitions,
 * and even when a competing narrower index on `(partition, next_attempt_at)` is present (#8867, MG-7).
 */
class MongoFailureLedgerDuePlanTest {
    @Test
    fun `a round reads only due entries via ledger_due with no blocking sort`() {
        assumeFalse(MongoLogFixture.sharded, "A mongos has no profiler.")
        val database = MongoLogFixture.client.getDatabase(DATABASE)
        try {
            val ledger = MongoFailureLedger(MongoLogFixture.client, DATABASE).also { it.createSchema() }
            val collection = database.getCollection(COLLECTION)
            seedCollection(database, ledger, collection)

            val owned = (0 until PARTITIONS / 4).toList()
            val expectedCount = countDue(collection, owned)
            val seen = mutableListOf<ParkedAggregate>()
            val round = profiled(database) {
                runBlocking {
                    var after: DueCursor? = null
                    do {
                        val due = ledger.due(SUBSCRIPTION, owned, NOW, after)
                        seen += due
                        after = due.lastOrNull()?.let(DueCursor::of)
                    } while (due.size == FailureLedger.DEFAULT_PAGE)
                }
            }
            seen.size.assert().isEqualTo(expectedCount)
            seen.map { it.ref }.distinct().size.assert().isEqualTo(expectedCount)
            round.forEach { profile ->
                val summary = profile.getString("planSummary")
                summary.assert().contains(DUE_INDEX).doesNotContain("SORT ").doesNotContain("COLLSCAN")
                profile.getBoolean("hasSortStage", false).assert().isFalse()
            }
            // Total keys examined across the entire round scales with due entries in owned partitions, NOT PARKED.
            val keys = round.sumOf { it.getInteger("keysExamined") }
            keys.assert().isLessThan(PARKED / 4)
        } finally {
            database.runCommand(Document("profile", 0))
            database.drop()
        }
    }

    @Test
    fun `a NEVER read uses a single-branch ledger_due IXSCAN with no OR and no blocking sort`() {
        assumeFalse(MongoLogFixture.sharded, "A mongos has no profiler.")
        val database = MongoLogFixture.client.getDatabase(DATABASE)
        try {
            val ledger = MongoFailureLedger(MongoLogFixture.client, DATABASE).also { it.createSchema() }
            val collection = database.getCollection(COLLECTION)
            seedCollection(database, ledger, collection)

            // 1. Single partition (startup pattern in #9543): single IXSCAN, no $or, no OR stage, no SORT.
            val singleExpected = collection.countDocuments(Document("partition", 7)).toInt()
            assertNeverRound(database, ledger, listOf(7), singleExpected, limit = 50)

            // 2. Multi-partition startup batch at NEVER: first page is a single IXSCAN without OR or SORT.
            val owned = (0 until PARTITIONS / 4).toList()
            val multiExpected = collection.countDocuments(Document("partition", Document("\$in", owned))).toInt()
            assertNeverRound(database, ledger, owned, multiExpected, limit = FailureLedger.DEFAULT_PAGE)

            // 3. Empty subscription at NEVER: single IXSCAN, 0 docsExamined, 0 keysExamined, no OR, no SORT.
            val emptyRound = profiled(database) {
                runBlocking {
                    ledger.due(SubscriptionId("shop", "empty-sub"), owned, ParkedAggregate.NEVER).assert().isEmpty()
                }
            }
            emptyRound.size.assert().isEqualTo(1)
            emptyRound.single().let { profile ->
                profile.getString("planSummary").assert()
                    .contains(DUE_INDEX)
                    .doesNotContain("SORT ")
                    .doesNotContain("COLLSCAN")
                    .doesNotContain("OR")
                profile.getBoolean("hasSortStage", false).assert().isFalse()
                profile.getInteger("docsExamined").assert().isZero()
                profile.getInteger("keysExamined").assert().isLessThanOrEqualTo(1)
            }
        } finally {
            database.runCommand(Document("profile", 0))
            database.drop()
        }
    }

    private fun assertNeverRound(
        database: MongoDatabase,
        ledger: MongoFailureLedger,
        partitions: List<Int>,
        expectedCount: Int,
        limit: Int,
    ) {
        val seen = mutableListOf<ParkedAggregate>()
        val round = profiled(database) {
            runBlocking {
                var after: DueCursor? = null
                do {
                    val page = ledger.due(SUBSCRIPTION, partitions, ParkedAggregate.NEVER, after, limit)
                    seen += page
                    after = page.lastOrNull()?.let(DueCursor::of)
                } while (page.size == limit)
            }
        }
        seen.size.assert().isEqualTo(expectedCount)
        seen.map { it.ref }.distinct().size.assert().isEqualTo(expectedCount)
        val firstFilter = round.first()
            .get("command", Document::class.java)
            .get("filter", Document::class.java)
            .toJson()
        firstFilter.assert().doesNotContain("\$or").doesNotContain("next_attempt_at")
        round.first().getString("planSummary").assert()
            .contains(DUE_INDEX)
            .doesNotContain("SORT ")
            .doesNotContain("COLLSCAN")
            .doesNotContain("OR")
        round.forEach { profile ->
            profile.getString("planSummary").assert()
                .contains(DUE_INDEX)
                .doesNotContain("SORT ")
                .doesNotContain("COLLSCAN")
            profile.getBoolean("hasSortStage", false).assert().isFalse()
        }
    }

    @Test
    fun `parkedSubscriptions uses DISTINCT_SCAN with zero docsExamined across empty and populated subscriptions`() {
        assumeFalse(MongoLogFixture.sharded, "A mongos has no profiler.")
        val database = MongoLogFixture.client.getDatabase(DATABASE)
        try {
            val ledger = MongoFailureLedger(MongoLogFixture.client, DATABASE).also { it.createSchema() }
            val collection = database.getCollection(COLLECTION)
            val subscriptions = (1..20).map { SubscriptionId("shop", "sub-$it") }

            // Empty collection: returns emptySet() via DISTINCT_SCAN with 0 docsExamined and 0 keysExamined.
            val emptyProbe = profiledDistinct(database) {
                runBlocking {
                    ledger.parkedSubscriptions(subscriptions).assert().isEmpty()
                }
            }
            emptyProbe.size.assert().isEqualTo(1)
            emptyProbe.single().let { profile ->
                profile.getString("planSummary").assert().contains("DISTINCT_SCAN").doesNotContain("COLLSCAN")
                profile.getInteger("docsExamined").assert().isZero()
                profile.getInteger("keysExamined").assert().isZero()
            }

            // Seed 10,000 parked entries in SUBSCRIPTION + 1 entry in another context/service.
            seedCollection(database, ledger, collection)
            val otherService = MongoFailureLedger(MongoLogFixture.client, DATABASE, service = "other")
            runBlocking {
                otherService.replace(
                    null,
                    ParkedAggregate.of(subscriptions.first(), TYPE.ref("t", "o"), 0, 1, "boom", 1)
                )
            }

            // Populated collection: DISTINCT_SCAN jumps over all 10,000 entries of SUBSCRIPTION with 0 docsExamined!
            val populatedProbe = profiledDistinct(database) {
                runBlocking {
                    ledger.parkedSubscriptions(subscriptions + SUBSCRIPTION)
                        .assert().containsExactly(SUBSCRIPTION)
                }
            }
            populatedProbe.size.assert().isEqualTo(1)
            populatedProbe.single().let { profile ->
                profile.getString("planSummary").assert().contains("DISTINCT_SCAN").doesNotContain("COLLSCAN")
                profile.getInteger("docsExamined").assert().isZero()
                profile.getInteger("keysExamined").assert().isLessThan(10)
            }
        } finally {
            database.runCommand(Document("profile", 0))
            database.drop()
        }
    }

    private fun seedCollection(
        database: MongoDatabase,
        ledger: MongoFailureLedger,
        collection: MongoCollection<Document>,
    ) {
        // A competing narrower index on partition and next_attempt_at (e.g. added by an operator).
        collection.createIndex(
            Indexes.ascending("service", "subscription_context", "subscription", "partition", "next_attempt_at"),
            IndexOptions().name("custom_due"),
        )
        val first = ParkedAggregate.of(SUBSCRIPTION, TYPE.ref("tenant", "template"), 0, 1, "failed", 1)
        runBlocking { ledger.replace(null, first) }
        val template = checkNotNull(collection.find().first()).apply { remove("_id") }
        collection.deleteMany(Document())
        collection.insertMany(
            (1..PARKED).map { index ->
                val id = UUID.nameUUIDFromBytes("$index".toByteArray()).toString()
                val nextAttemptAt: Long? = when {
                    index % DUE_EVERY == 0 && index % (DUE_EVERY * 2) == 0 -> null
                    index % DUE_EVERY == 0 -> NOW - (index % 50)
                    else -> ParkedAggregate.NEVER
                }
                Document(template)
                    .append("tenant_id", "tenant-${index % TENANTS}")
                    .append("aggregate_id", id)
                    .append("partition", Math.floorMod(id.hashCode(), PARTITIONS))
                    .append("next_attempt_at", nextAttemptAt)
            },
        )
        database.runCommand(Document("planCacheClear", COLLECTION))
    }

    private fun countDue(collection: MongoCollection<Document>, owned: List<Int>): Int =
        collection.countDocuments(
            Document("partition", Document("\$in", owned))
                .append(
                    "\$or",
                    listOf(
                        Document("next_attempt_at", null),
                        Document("next_attempt_at", Document("\$lte", NOW)),
                    ),
                ),
        ).toInt()

    /** The finds of the ledger's collection that [block] runs, as the profiler records them. */
    private fun profiled(database: MongoDatabase, block: () -> Unit): List<Document> {
        database.runCommand(Document("profile", 0))
        database.getCollection("system.profile").drop()
        database.runCommand(Document("profile", 2))
        block()
        database.runCommand(Document("profile", 0))
        return database.getCollection("system.profile")
            .find(Document("op", "query").append("ns", "$DATABASE.$COLLECTION"))
            .toList()
    }

    /** The `distinct` commands on the ledger's collection that [block] runs, as the profiler records them. */
    private fun profiledDistinct(database: MongoDatabase, block: () -> Unit): List<Document> {
        database.runCommand(Document("profile", 0))
        database.getCollection("system.profile").drop()
        database.runCommand(Document("profile", 2))
        block()
        database.runCommand(Document("profile", 0))
        return database.getCollection("system.profile")
            .find(Document("op", "command").append("command.distinct", COLLECTION))
            .toList()
    }

    private companion object {
        const val COLLECTION = "wow_failure_ledger"
        val DATABASE = "wow_ledger_due_plan_${UUID.randomUUID().toString().take(8)}"
        val SUBSCRIPTION = SubscriptionId("shop", "projector")
        val TYPE = AggregateType("shop", "order")
        const val PARKED = 10_000
        const val TENANTS = 20
        const val PARTITIONS = 64

        /** One entry in ten is due (half unscheduled, half scheduled <= NOW); nine in ten are NEVER. */
        const val DUE_EVERY = 10
        const val NOW = 1_770_000_000_000

        /** How the profiler summarizes a read by the due index. */
        const val DUE_INDEX = "IXSCAN { service: 1, subscription_context: 1, subscription: 1, partition: 1, " +
            "next_attempt_at: 1, context: 1, aggregate: 1, tenant_id: 1, aggregate_id: 1 }"
    }
}
