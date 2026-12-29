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

package me.ahoo.wow.mongo

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.MongoClientSettings
import com.mongodb.MongoCommandException
import com.mongodb.ReadPreference
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.StoreConfig
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

class MongoServerVersionTest {
    private fun captureLogs(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(MongoServerVersion::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            block()
            appender.list.toList()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
    }

    private fun mockBuildInfoClient(response: Document): Pair<MongoClient, MongoDatabase> {
        val emptyFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { first() } returns null
        }
        val collection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns emptyFind
            every { find() } returns emptyFind
        }
        val bounded = mockk<MongoDatabase>(relaxed = true) {
            every { runCommand(Document("buildInfo", 1)) } returns response
            every { withTimeout(any(), TimeUnit.MILLISECONDS) } returns this
            every { getCollection(any<String>()) } returns collection
        }
        val raw = mockk<MongoDatabase>()
        every { raw.codecRegistry } returns MongoClientSettings.getDefaultCodecRegistry()
        every { raw.withCodecRegistry(any()) } returns raw
        every { raw.withWriteConcern(WriteConcern.MAJORITY) } returns raw
        every { raw.withReadPreference(ReadPreference.primary()) } returns raw
        every { raw.withTimeout(any(), TimeUnit.MILLISECONDS) } returns bounded
        every { raw.getCollection(any<String>()) } returns collection
        val adminDb = mockk<MongoDatabase>(relaxed = true) {
            every { withTimeout(any(), TimeUnit.MILLISECONDS) } returns this
            every { runCommand(Document("hello", 1)) } returns Document("setName", "rs0")
        }
        val client = mockk<MongoClient> {
            every { getDatabase("wow") } returns raw
            every { getDatabase("admin") } returns adminDb
        }
        return client to bounded
    }

    @Test
    fun `parse and extractVersion handle standard, rc, versionArray, and invalid values`() {
        MongoServerVersion.parse("8.0.4").assert().isEqualTo(MongoServerVersion.Parsed(8, 0))
        MongoServerVersion.parse("7.0.0").assert().isEqualTo(MongoServerVersion.Parsed(7, 0))
        MongoServerVersion.parse("7.0.0-rc0").assert().isEqualTo(MongoServerVersion.Parsed(7, 0))
        MongoServerVersion.parse("6.0.19").assert().isEqualTo(MongoServerVersion.Parsed(6, 0))
        MongoServerVersion.parse("7.0").assert().isEqualTo(MongoServerVersion.Parsed(7, 0))

        MongoServerVersion.parse(null).assert().isNull()
        MongoServerVersion.parse("").assert().isNull()
        MongoServerVersion.parse("   ").assert().isNull()
        MongoServerVersion.parse("7").assert().isNull()
        MongoServerVersion.parse("unknown").assert().isNull()
        MongoServerVersion.parse("99999999999999999999.0").assert().isNull()
        MongoServerVersion.parse("7.99999999999999999999").assert().isNull()

        MongoServerVersion.extractVersion(Document("version", "8.0.4")).assert().isEqualTo("8.0.4")
        MongoServerVersion.extractVersion(Document("versionArray", listOf(6, 0, 19, 0))).assert().isEqualTo("6.0.19")
        MongoServerVersion.extractVersion(Document("versionArray", listOf(7, 0))).assert().isEqualTo("7.0")
        MongoServerVersion.extractVersion(Document("versionArray", listOf(7))).assert().isNull()
        MongoServerVersion.extractVersion(Document("versionArray", listOf("bad", 0))).assert().isNull()
        MongoServerVersion.extractVersion(Document("versionArray", listOf(7, "bad"))).assert().isNull()
        MongoServerVersion.extractVersion(Document()).assert().isNull()
    }

    @Test
    fun `isSupported checks documented minimum MongoDB 7_0`() {
        MongoServerVersion.isSupported(MongoServerVersion.Parsed(6, 0)).assert().isFalse()
        MongoServerVersion.isSupported(MongoServerVersion.Parsed(6, 9)).assert().isFalse()
        MongoServerVersion.isSupported(MongoServerVersion.Parsed(7, 0)).assert().isTrue()
        MongoServerVersion.isSupported(MongoServerVersion.Parsed(7, 3)).assert().isTrue()
        MongoServerVersion.isSupported(MongoServerVersion.Parsed(8, 0)).assert().isTrue()
    }

    @Test
    fun `check warns below minimum, logs debug at or above minimum, and degrades gracefully on errors`() {
        val belowEvents = captureLogs {
            MongoServerVersion.check("primary") { "6.0.19" }
        }
        val warnings = belowEvents.filter { it.level == Level.WARN }
        warnings.size.assert().isEqualTo(1)
        warnings.single().formattedMessage.assert()
            .contains("MongoDB")
            .contains("primary")
            .contains("6.0.19")
            .contains("7.0")

        val supportedEvents = captureLogs {
            MongoServerVersion.check("primary") { "7.0.0" }
            MongoServerVersion.check("primary") { "7.0.0-rc0" }
            MongoServerVersion.check("primary") { "8.0.4" }
        }
        supportedEvents.filter { it.level == Level.WARN }.assert().isEmpty()
        supportedEvents.count { it.level == Level.DEBUG && "supported version" in it.formattedMessage }
            .assert().isEqualTo(3)

        val degradedEvents = captureLogs {
            MongoServerVersion.check("primary") { "unrecognized" }
            MongoServerVersion.check("primary") { null }
            MongoServerVersion.check("primary") {
                throw MongoCommandException(BsonDocument(), ServerAddress("localhost", 27017))
            }
        }
        degradedEvents.filter { it.level == Level.WARN }.assert().isEmpty()
        degradedEvents.count { it.level == Level.DEBUG }.assert().isEqualTo(3)
    }

    @Test
    fun `checkOnce and MongoStore createSchemas probe at most once per store`() {
        val (client, bounded) = mockBuildInfoClient(Document("version", "6.0.15"))
        val guard = AtomicBoolean(false)
        val events = captureLogs {
            MongoServerVersion.checkOnce(guard, client, "wow", 3.seconds, "primary")
            MongoServerVersion.checkOnce(guard, client, "wow", 3.seconds, "primary")
        }
        events.filter { it.level == Level.WARN }.size.assert().isEqualTo(1)
        verify(exactly = 1) { bounded.runCommand(Document("buildInfo", 1)) }

        // Through MongoStore with ddl=NONE in dev mode, opening multiple ports and running createSchemas probes once.
        val (storeClient, storeDb) = mockBuildInfoClient(Document("version", "6.0.14"))
        val store = MongoStore(
            StoreConfig("main", "mongo", ddl = Ddl.NONE, development = true),
            storeClient,
            "wow",
            sharding = MongoSharding.NONE,
            operationTimeout = 3.seconds,
        )
        store.checkpoints
        store.leases
        store.ledger
        store.reservations
        store.snapshots("shop")
        store.timers("shop", 4)
        val storeEvents = captureLogs { store.createSchemas() }
        storeEvents.filter { it.level == Level.WARN }.size.assert().isEqualTo(1)
        storeEvents.single { it.level == Level.WARN }.formattedMessage.assert().contains("main").contains("6.0.14")
        verify(exactly = 1) { storeDb.runCommand(Document("buildInfo", 1)) }
    }

    @Test
    fun `failing MongoStore version probe emits NodeStepFailed with class name only`() {
        val seen = mutableListOf<NodeStepFailed>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is NodeStepFailed) seen += event
            }
        }
        val (client, bounded) = mockBuildInfoClient(Document("version", "7.0.0"))
        every { bounded.runCommand(Document("buildInfo", 1)) } throws MongoCommandException(
            BsonDocument(),
            ServerAddress("secret-mongo.internal", 27017),
        )
        val store = MongoStore(
            StoreConfig.of("primary", "mongo", ddl = Ddl.NONE, development = true, observer = observer),
            client,
            "wow",
            sharding = MongoSharding.NONE,
            operationTimeout = 3.seconds,
        )
        store.checkServerVersionOnce()
        seen.assert().containsExactly(
            NodeStepFailed(NodeStepFailed.Step.SERVER_VERSION, "primary", MongoCommandException::class.java.name),
        )
    }
}
