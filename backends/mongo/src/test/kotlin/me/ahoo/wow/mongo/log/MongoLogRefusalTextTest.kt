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

package me.ahoo.wow.mongo.log

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.MongoCommandException
import com.mongodb.MongoNamespace
import com.mongodb.ServerAddress
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.spi.Ddl
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory

/**
 * MongoDB log refusals and placeholder warnings name the collection and error code rather than quoting the driver's
 * whole message (which holds the command document, session id `lsid` and `maxTimeMS`) (#8182).
 */
class MongoLogRefusalTextTest {
    private fun unauthorized(command: String, collection: String) = MongoCommandException(
        BsonDocument("ok", BsonInt32(0))
            .append("code", BsonInt32(MongoFailures.UNAUTHORIZED))
            .append(
                "errmsg",
                BsonString(
                    "not authorized on wow to execute command { $command: \"$collection\", " +
                        "documents: [ { _id: 123, partition: 0, sequence: 7, gap: \"failed\" } ], " +
                        "lsid: { id: { \"\$binary\": \"aBcDeFgH\", \"\$type\": \"04\" } }, " +
                        "maxTimeMS: 5000, \"\$clusterTime\": { signature: { keyId: 1 } }, \$db: \"wow\" }",
                ),
            ),
        ServerAddress(),
    )

    @Test
    fun `a placeholder refused for want of a grant names the collection and code, not the driver's message`() {
        val order = "wow_log__refusal_text__order"
        val refused = unauthorized("insert", order)
        val appends = mockk<MongoCollection<Document>>()
        every { appends.insertOne(any<Document>()) } throws refused
        val collection = mockk<AggregateCollection> {
            every { name } returns order
            every { this@mockk.appends } returns appends
        }
        val collections = mockk<MongoLogCollections> {
            every { appendMillis } returns 5_000L
        }
        val placeholders = MongoLogPlaceholders(mockk(relaxed = true), collections)

        val logged = warnings {
            placeholders.fill(collection, 0, SEQUENCE, GAP_FAILED, deadline = null)
        }

        val message = logged.single().formattedMessage
        message.assert()
            .contains(order)
            .contains("${MongoFailures.UNAUTHORIZED}")
            .doesNotContain(refused.message)
            .doesNotContain("lsid")
            .doesNotContain("maxTimeMS")
    }

    private fun logCollections(
        database: MongoDatabase = mockk(),
        registry: MongoCollection<Document> = mockk(),
    ) = MongoLogCollections(
        client = mockk<MongoClient>(),
        database = database,
        registry = registry,
        context = "shop",
        partitions = 1,
        countersName = "wow_log_partition__shop",
        ddl = Ddl.NONE,
        sharded = false,
        appendMillis = 5_000L,
    )

    @Test
    fun `insertRefusal omits the driver's whole message on unauthorized and command failures`() {
        val order = "wow_log__shop__order"
        val listDenied = unauthorized("listIndexes", order)
        val listFailed = MongoCommandException(
            BsonDocument("ok", BsonInt32(0))
                .append("code", BsonInt32(50))
                .append("codeName", BsonString("MaxTimeMSExpired"))
                .append("errmsg", BsonString("exceeded time limit lsid: { id: 1 } maxTimeMS: 5000")),
            ServerAddress(),
        )
        val logCollection = mockk<MongoCollection<Document>> {
            every { namespace } returns MongoNamespace("wow", order)
            every { listIndexes() } throws listDenied
        }
        val otherCollection = mockk<MongoCollection<Document>> {
            every { namespace } returns MongoNamespace("wow", "wow_log__shop__cart")
            every { listIndexes() } throws listFailed
        }
        val database = mockk<MongoDatabase> {
            every { getCollection(order) } returns logCollection
            every { getCollection("wow_log__shop__cart") } returns otherCollection
        }
        val collections = logCollections(database = database)

        collections.insertRefusal(order)!!.assert()
            .contains(order)
            .contains("${MongoFailures.UNAUTHORIZED}")
            .doesNotContain(listDenied.message)
            .doesNotContain("lsid")
            .doesNotContain("maxTimeMS")

        collections.insertRefusal("wow_log__shop__cart")!!.assert()
            .contains("wow_log__shop__cart")
            .contains("code 50, MaxTimeMSExpired")
            .doesNotContain(listFailed.message)
            .doesNotContain("lsid")
            .doesNotContain("maxTimeMS")
    }

    @Test
    fun `registry insert refusal omits the driver's whole message`() {
        val insertDenied = unauthorized("insert", MongoEventLog.REGISTRY)
        val emptyFind = mockk<FindIterable<Document>> { every { first() } returns null }
        val registry = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } returns emptyFind
            every { insertOne(any<Document>()) } throws insertDenied
        }
        val collections = logCollections(registry = registry)

        val registryFailure = assertThrows<IllegalStateException> { collections.recordedPartitions(1) }
        registryFailure.message.assert()
            .contains(MongoEventLog.REGISTRY)
            .contains("${MongoFailures.UNAUTHORIZED}")
            .doesNotContain(insertDenied.message)
            .doesNotContain("lsid")
            .doesNotContain("maxTimeMS")
    }

    @Test
    fun `access walk grant refusals omit the driver's whole message`() {
        val type = AggregateType("shop", "order")
        val denied = unauthorized("update", "wow_log__shop__order")
        MongoLogAccess.refusal(listOf(type), denied).message.assert()
            .contains(MongoEventLog.REGISTRY)
            .contains("${MongoFailures.UNAUTHORIZED}")
            .doesNotContain(denied.message)
            .doesNotContain("lsid")
            .doesNotContain("maxTimeMS")
        MongoLogAccess.logRefusal(type, "wow_log__shop__order", denied).message.assert()
            .contains("wow_log__shop__order")
            .contains("${MongoFailures.UNAUTHORIZED}")
            .doesNotContain(denied.message)
            .doesNotContain("lsid")
            .doesNotContain("maxTimeMS")
    }

    @Test
    fun `unensuredLogOf and verifyWalkGrant accept an aggregate named partition apart from partition counters`() {
        val orders = mockk<MongoCollection<Document>>()
        val partitions = mockk<MongoCollection<Document>>()
        val database = mockk<MongoDatabase> {
            every { getCollection("wow_log__shop__order") } returns orders
            every { getCollection("wow_log__shop__partition") } returns partitions
        }
        val collections = logCollections(database = database)

        collections.unensuredLogOf("order").assert().isSameAs(orders)
        listOf("partition", "Partition").forEach { name ->
            collections.unensuredLogOf(name).assert().describedAs(name).isSameAs(partitions)
        }
        // Even with a long context truncated to MAX_LENGTH, wow_log_partition__ and wow_log__ never collide.
        val longContext = "c".repeat(80)
        val longCounters = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, longContext)
        val longAggregate = MongoNames.of(MongoEventLog.PREFIX, longContext, "partition")
        longCounters.assert().startsWith("wow_log_partition__").isNotEqualTo(longAggregate)

        every { partitions.updateOne(any<Bson>(), any<Bson>()) } returns UpdateResult.acknowledged(0, 0, null)
        val walks = mockk<MongoCollection<Document>> {
            every { updateOne(any<Bson>(), any<Bson>()) } returns UpdateResult.acknowledged(0, 0, null)
        }
        val access = MongoLogAccess(
            mockk(),
            standalone = true,
            Dispatchers.Unconfined,
            collections,
            mockk(),
            walks,
            1,
        )
        access.verifyWalkGrant("shop", listOf("Partition"))
    }

    private fun warnings(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(MongoEventLog::class.java) as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            block()
        } finally {
            logger.detachAppender(lines)
        }
        return lines.list.filter { it.level == Level.WARN }
    }

    private companion object {
        const val SEQUENCE = 7L
    }
}
