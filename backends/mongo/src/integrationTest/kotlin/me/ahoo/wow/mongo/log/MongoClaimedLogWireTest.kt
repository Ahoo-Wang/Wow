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

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClients
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import com.mongodb.event.CommandSucceededEvent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.BsonDocument
import org.bson.BsonTimestamp
import org.junit.jupiter.api.Test
import org.testcontainers.mongodb.MongoDBContainer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Wire-level verification against a real MongoDB replica set that [MongoEventLog.accessWalks] `afterClaim` issues a
 * linearizable claim read on `wow_log_aggregate` and propagates `readConcern.afterClusterTime` at or past that claim
 * read's `operationTime` onto every [me.ahoo.wow.spi.access.ClaimedLog] operation (`aggregates`, `read`, and
 * `positionOf`), while direct log reads outside `afterClaim` stay majority-committed without `afterClusterTime`.
 */
class MongoClaimedLogWireTest : MongoLogFixtures() {
    private data class FindCommand(
        val collection: String,
        val level: String?,
        val afterClusterTime: BsonTimestamp?,
    )

    private class FindRecorder(private val expectedCollection: String) : CommandListener {
        val started = CopyOnWriteArrayList<FindCommand>()
        val claimOpTimes = CopyOnWriteArrayList<BsonTimestamp>()

        @Volatile
        var capture = false

        @Volatile
        private var claimRequestId: Int? = null

        override fun commandStarted(event: CommandStartedEvent) {
            if (!capture || event.commandName != "find") return
            val cmd = event.command
            val coll = cmd.getString("find")?.value ?: return
            if (coll != expectedCollection && coll != MongoEventLog.REGISTRY) return
            val rc = cmd.getDocument("readConcern", BsonDocument())
            val level = if (rc.containsKey("level")) rc.getString("level").value else null
            val afterClusterTime =
                if (rc.containsKey("afterClusterTime")) rc.getTimestamp("afterClusterTime") else null
            if (coll == MongoEventLog.REGISTRY && level == "linearizable") {
                claimRequestId = event.requestId
            }
            started += FindCommand(coll, level, afterClusterTime)
        }

        override fun commandSucceeded(event: CommandSucceededEvent) {
            if (!capture || event.requestId != claimRequestId) return
            val response = event.response
            if (response.containsKey("operationTime")) {
                claimOpTimes += response.getTimestamp("operationTime")
            }
        }
    }

    @Test
    fun `afterClaim attaches majority readConcern with afterClusterTime to aggregates, read, and positionOf`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("claimed-wire")
            val type = AggregateType(context, "order")
            val expectedCollection = collection(context, "order")
            val recorder = FindRecorder(expectedCollection)
            MongoClients.create(settingsOf(WowContainers.mongoUrl, recorder)).use { client ->
                val seeded = seed(client, context, type)

                recorder.capture = true
                seeded.log.accessWalks.afterClaim(type) { claimed ->
                    claimed.walk.assert().isEqualTo(seeded.walk)
                    claimed.aggregates(after = null, limit = 10).refs.assert().containsExactly(seeded.ref)
                    claimed.read(seeded.ref).toList().map { it.version }.assert().containsExactly(1, 2)
                    claimed.positionOf(seeded.ref, 2).assert().isEqualTo(seeded.directPos)
                }
                recorder.capture = false

                val claimFinds = recorder.started.filter { it.collection == MongoEventLog.REGISTRY }
                claimFinds.assert().hasSize(1)
                claimFinds.single().level.assert().isEqualTo("linearizable")
                recorder.claimOpTimes.assert().hasSize(1)
                assertMajorityFinds(
                    recorder.started,
                    expectedCollection,
                    minAfterClusterTime = recorder.claimOpTimes.single()
                )

                recorder.started.clear()
                recorder.capture = true
                seeded.log.accessWalks.aggregates(type, after = null, limit = 10).refs.assert()
                    .containsExactly(seeded.ref)
                seeded.log.read(seeded.ref).toList().map { it.version }.assert().containsExactly(1, 2)
                seeded.log.positionOf(seeded.ref, 2).assert().isEqualTo(seeded.directPos)
                recorder.capture = false

                assertMajorityFinds(recorder.started, expectedCollection, minAfterClusterTime = null)
            }
        }

    @Test
    fun `standalone mongod runs afterClaim and majority aggregates without sessions`(): Unit =
        runBlocking {
            MongoDBContainer(WowContainers.MONGO_IMAGE).use { standalone ->
                standalone.start()
                val context = MongoLogFixture.newContext("claimed-standalone")
                val type = AggregateType(context, "order")
                val expectedCollection = collection(context, "order")
                val recorder = FindRecorder(expectedCollection)
                MongoClients.create(settingsOf(standalone.connectionString, recorder)).use { client ->
                    val seeded = seed(client, context, type)

                    recorder.capture = true
                    seeded.log.accessWalks.afterClaim(type) { claimed ->
                        claimed.walk.assert().isEqualTo(seeded.walk)
                        claimed.aggregates(after = null, limit = 10).refs.assert().containsExactly(seeded.ref)
                        claimed.read(seeded.ref).toList().map { it.version }.assert().containsExactly(1, 2)
                        claimed.positionOf(seeded.ref, 2).assert().isEqualTo(seeded.directPos)
                    }
                    recorder.capture = false

                    val claimFinds = recorder.started.filter { it.collection == MongoEventLog.REGISTRY }
                    claimFinds.assert().hasSize(1)
                    claimFinds.single().level.assert().isNotEqualTo("linearizable")
                    assertMajorityFinds(recorder.started, expectedCollection, minAfterClusterTime = null)

                    recorder.started.clear()
                    recorder.capture = true
                    seeded.log.accessWalks.aggregates(type, after = null, limit = 10).refs.assert()
                        .containsExactly(seeded.ref)
                    recorder.capture = false

                    val directAgg = recorder.started.filter { it.collection == expectedCollection }
                    directAgg.assert().hasSize(2)
                    directAgg.forEach { cmd ->
                        cmd.level.assert().isEqualTo("majority")
                        cmd.afterClusterTime.assert().isNull()
                    }
                }
            }
        }

    private data class Seeded(
        val log: MongoEventLog,
        val ref: me.ahoo.wow.api.aggregate.AggregateRef,
        val walk: AccessWalk,
        val directPos: me.ahoo.wow.spi.log.LogPosition,
    )

    private fun settingsOf(url: String, recorder: FindRecorder): MongoClientSettings =
        MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(url))
            .addCommandListener(recorder)
            .build()

    private suspend fun seed(
        client: com.mongodb.client.MongoClient,
        context: String,
        type: AggregateType,
    ): Seeded {
        val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, partitions = 2)
        log.createSchema()
        val ref = type.ref("tenant", "o-1")
        log.append(stream("o-1", 1, aggregate = type)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.append(stream("o-1", 2, aggregate = type)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val walk = AccessWalk.first("region:string", mapOf(0 to 2L, 1 to 2L))
        log.accessWalks.replace(type, before = null, after = walk).assert().isTrue()
        return Seeded(log, ref, walk, checkNotNull(log.positionOf(ref, 2)))
    }

    private fun assertMajorityFinds(
        started: List<FindCommand>,
        expectedCollection: String,
        minAfterClusterTime: BsonTimestamp?,
    ) {
        val finds = started.filter { it.collection == expectedCollection }
        // 2 partitions scanned by aggregates + 1 find for read + 1 find for positionOf.
        finds.assert().hasSize(4)
        finds.forEach { cmd ->
            cmd.level.assert().isEqualTo("majority")
            if (minAfterClusterTime != null) {
                val after = checkNotNull(cmd.afterClusterTime)
                (after >= minAfterClusterTime).assert()
                    .describedAs("afterClusterTime $after must be >= claim operationTime $minAfterClusterTime")
                    .isTrue()
            } else {
                cmd.afterClusterTime.assert().isNull()
            }
        }
    }
}
