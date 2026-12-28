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

package me.ahoo.wow.mongo.subscription

import com.mongodb.MongoClientSettings
import com.mongodb.MongoException
import com.mongodb.ReadPreference
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.StoreConfig
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/** Verifies [MongoLeaseStore] emits [NodeStepFailed.Step.LEASE_CLEANUP] when expired member cleanup fails. */
class MongoLeaseCleanupStepFailureTest {
    private val seen = mutableListOf<NodeStepFailed>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is NodeStepFailed) seen += event
        }
    }

    @Test
    fun `failing deleteExpired during heartbeat emits LEASE_CLEANUP via StoreConfig observer`(): Unit = runBlocking {
        val store = storeFailingCleanup(MongoException("secret-mongo-lease-host"))
        store.heartbeat(membership = "")
        store.heartbeat(membership = "analytics")
        seen.assert().containsExactly(
            NodeStepFailed(NodeStepFailed.Step.LEASE_CLEANUP, "orders", MongoException::class.java.name),
            NodeStepFailed(NodeStepFailed.Step.LEASE_CLEANUP, "orders/analytics", MongoException::class.java.name),
        )
    }

    @Test
    fun `an error fatal to the JVM that a MongoException wraps escapes the heartbeat, untold`() {
        val store = storeFailingCleanup(MongoException("boom", OutOfMemoryError("oom")))
        assertThrows<OutOfMemoryError> {
            runBlocking { store.heartbeat(membership = "") }
        }.message.assert().isEqualTo("oom")
        seen.assert().isEmpty()
    }

    /** A store whose heartbeats are written, and whose deletion of the expired members fails with [failure]. */
    private fun storeFailingCleanup(failure: MongoException): MongoStore {
        val members: MongoCollection<Document> = mockk(relaxed = true) {
            every { withTimeout(any(), TimeUnit.MILLISECONDS) } returns this
            every { updateOne(any<Bson>(), any<Bson>(), any<UpdateOptions>()) } returns UpdateResult.acknowledged(
                1L,
                1L,
                null,
            )
            every { deleteMany(any<Bson>()) } throws failure
        }
        val database: MongoDatabase = mockk(relaxed = true) {
            every { codecRegistry } returns MongoClientSettings.getDefaultCodecRegistry()
            every { withCodecRegistry(any()) } returns this
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
            every { withReadPreference(ReadPreference.primary()) } returns this
            every { withTimeout(any(), TimeUnit.MILLISECONDS) } returns this
            every { getCollection("wow_lease_member") } returns members
            every { getCollection("wow_lease") } returns mockk(relaxed = true)
        }
        val client: MongoClient = mockk(relaxed = true) {
            every { getDatabase("wow") } returns database
        }
        return MongoStore(
            StoreConfig.of("main", "mongo", ddl = Ddl.AUTO, development = true, observer = observer),
            client,
            "wow",
            sharding = MongoSharding.NONE,
        )
    }

    private suspend fun MongoStore.heartbeat(membership: String) {
        leases.heartbeat(
            service = "orders",
            node = "node-1",
            address = "127.0.0.1:8080",
            ttl = 10.seconds,
            groups = setOf("shop"),
            membership = membership,
        )
    }
}
