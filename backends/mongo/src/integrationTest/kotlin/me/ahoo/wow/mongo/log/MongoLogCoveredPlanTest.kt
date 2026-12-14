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

import com.mongodb.client.MongoDatabase
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.Document
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Verifies against real MongoDB that conflict version lookups ([MongoLogLookups.currentVersion]) and access-walk
 * aggregate paging ([MongoLogAccess.aggregates]) use covered index scans on `version_key` (`docsExamined == 0`)
 * without fetching full stream documents or `_id`, and that auxiliary reads project only required fields (#9282).
 */
class MongoLogCoveredPlanTest {
    @Test
    fun `conflict currentVersion and access-walk aggregates run as covered IXSCAN with zero docsExamined`(): Unit =
        runBlocking {
            assumeFalse(MongoLogFixture.sharded, "A mongos has no profiler.")
            val dbName = "wow_log_covered_plan_${UUID.randomUUID().toString().take(8)}"
            val database = MongoLogFixture.client.getDatabase(dbName)
            val context = "shop"
            val type = AggregateType(context, "order")
            val collectionName = MongoNames.of(MongoEventLog.PREFIX, context, "order")
            val payload = """{"blob":"${"x".repeat(4096)}"}"""
            try {
                val log = MongoEventLog(MongoLogFixture.client, dbName, context, PARTITIONS).also { it.createSchema() }
                val ids = (1..6).map { "order-$it" }
                seedStreams(log, type, ids, payload)
                val hotRef = type.ref("tenant-a", "order-1")

                assertConflictVersionCovered(database, dbName, collectionName, log, hotRef, payload)
                assertAccessWalkCovered(database, dbName, collectionName, log, type, ids)
                assertAuxiliaryProjections(database, dbName, context, collectionName, log, type, hotRef)
            } finally {
                database.runCommand(Document("profile", 0))
                database.drop()
            }
        }

    private suspend fun seedStreams(log: MongoEventLog, type: AggregateType, ids: List<String>, payload: String) {
        for (id in ids) {
            val ref = type.ref("tenant-a", id)
            for (version in 1..3) {
                log.append(stream(ref, version, "req-$id-$version", payload), transport = ByteArray(512))
                    .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
        }
    }

    private fun assertConflictVersionCovered(
        database: MongoDatabase,
        dbName: String,
        collectionName: String,
        log: MongoEventLog,
        hotRef: AggregateRef,
        payload: String,
    ) {
        val conflictFinds = profiled(database, dbName, collectionName) {
            runBlocking {
                log.append(stream(hotRef, 1, "req-conflict-v1", payload))
                    .assert().isEqualTo(AppendOutcome.Conflict(3))
            }
        }
        val versionQuery = conflictFinds.first { profile ->
            val command = profile.get("command", Document::class.java)
            command.get("sort", Document::class.java)?.getInteger(MongoEventLog.VERSION) == -1 &&
                command.getInteger("limit") == 1
        }
        versionQuery.get("command", Document::class.java)
            .get("projection", Document::class.java)
            .assert().isEqualTo(Document(MongoEventLog.VERSION, 1).append(MongoEventLog.ID, 0))
        versionQuery.getString("planSummary").assert().contains(VERSION_KEY_PREFIX)
        versionQuery.getInteger("docsExamined").assert().isEqualTo(0)
    }

    private fun assertAccessWalkCovered(
        database: MongoDatabase,
        dbName: String,
        collectionName: String,
        log: MongoEventLog,
        type: AggregateType,
        expectedIds: List<String>,
    ) {
        val walked = mutableListOf<String>()
        val walkFinds = profiled(database, dbName, collectionName) {
            runBlocking {
                val first = log.aggregates(type, after = null, limit = 2)
                walked += first.refs.map { it.id }
                first.next.assert().isNotNull()
                var cursor = first.next
                while (cursor != null) {
                    val page = log.aggregates(type, after = cursor, limit = 2)
                    walked += page.refs.map { it.id }
                    cursor = page.next
                }
            }
        }
        walked.assert().containsExactlyInAnyOrderElementsOf(expectedIds)
        walkFinds.isNotEmpty().assert().isTrue()
        val expectedProjection = Document(MongoEventLog.AGGREGATE_ID, 1)
            .append(MongoEventLog.TENANT_ID, 1)
            .append(MongoEventLog.ID, 0)
        walkFinds.forEach { profile ->
            profile.get("command", Document::class.java)
                .get("projection", Document::class.java)
                .assert().isEqualTo(expectedProjection)
            profile.getString("planSummary").assert().contains(VERSION_KEY_PREFIX)
            profile.getInteger("docsExamined").assert().isEqualTo(0)
        }
    }

    private suspend fun assertAuxiliaryProjections(
        database: MongoDatabase,
        dbName: String,
        context: String,
        collectionName: String,
        log: MongoEventLog,
        type: AggregateType,
        hotRef: AggregateRef,
    ) {
        val positionFinds = profiled(database, dbName, collectionName) {
            runBlocking { log.positionOf(hotRef, 2).assert().isNotNull() }
        }
        positionFinds.single().get("command", Document::class.java)
            .get("projection", Document::class.java)
            .assert().isEqualTo(
                Document(MongoEventLog.PARTITION, 1)
                    .append(MongoEventLog.SEQUENCE, 1)
                    .append(MongoEventLog.ID, 0),
            )

        val walk = AccessWalk("region:string", mapOf(0 to 1L, 1 to 1L))
        log.claim(type, walk, expected = null).assert().isTrue()
        val registryFinds = profiled(database, dbName, MongoEventLog.REGISTRY) {
            runBlocking { log.walk(type).assert().isEqualTo(walk) }
        }
        registryFinds.single().get("command", Document::class.java)
            .get("projection", Document::class.java)
            .assert().isEqualTo(Document(MongoEventLog.ACCESS_WALK, 1).append(MongoEventLog.ID, 0))

        val countersName = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context)
        val lineageFinds = profiled(database, dbName, countersName) {
            runBlocking { log.lineage(0).epoch.assert().isEqualTo(0) }
        }
        lineageFinds.single().get("command", Document::class.java)
            .get("projection", Document::class.java)
            .assert().isEqualTo(
                Document(MongoEventLog.PARENT, 1)
                    .append(MongoEventLog.EPOCH, 1)
                    .append(MongoEventLog.ID, 0),
            )
    }

    private fun stream(ref: AggregateRef, version: Int, requestId: String, payload: String) = EventStreamRecord(
        ref = ref,
        version = version,
        commandId = "cmd-$requestId",
        requestId = requestId,
        commandType = "${ref.type.context}.${ref.type.name}.Act",
        commitTime = version.toLong(),
        events = listOf(EventRecord("${ref.type.context}.${ref.type.name}.Acted", 1, payload)),
        scope = Scope.NONE,
    )

    private fun profiled(database: MongoDatabase, dbName: String, collection: String, block: () -> Unit): List<Document> {
        database.runCommand(Document("profile", 0))
        database.getCollection("system.profile").drop()
        database.runCommand(Document("profile", 2))
        block()
        database.runCommand(Document("profile", 0))
        return database.getCollection("system.profile")
            .find(Document("op", "query").append("ns", "$dbName.$collection"))
            .toList()
    }

    private companion object {
        const val PARTITIONS = 2
        const val VERSION_KEY_PREFIX = "IXSCAN { partition: 1, aggregate_id: 1, tenant_id: 1, version: 1 }"
    }
}
