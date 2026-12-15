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

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.model.Filters
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.MongoNoneFixtures.newDatabase
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.tck.MutableClock
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A lease call's expiry counts from the call's start (#7927): under `ddl: none` the first acquisition and the first
 * heartbeat of a store wait for their collection's key check, and the expiry they write and return is [TTL] from
 * before that wait, while what decides liveness reads the clock after it. Here the check's `listIndexes` moves the
 * store's clock [WAIT] ahead, as a check that took that long would.
 */
class MongoLeaseExpiryTest {
    private val database = newDatabase()
    private val clock = MutableClock()

    /** A store under `ddl: none` on the made schema, whose key checks move [clock] by [WAIT]. */
    private fun waiting(): MongoLeaseStore {
        MongoLeaseStore(MongoLogFixture.client, database).createSchema()
        waits[database] = clock
        return MongoLeaseStore(Waiting.client, database, clock, ddl = Ddl.NONE, wowVersion = "10.0.0")
    }

    private fun leases() = MongoLogFixture.client.getDatabase(database).getCollection("wow_lease")

    private fun members() = MongoLogFixture.client.getDatabase(database).getCollection("wow_lease_member")

    private fun lease(owner: String, epoch: Long, expiresAt: Long) {
        leases().insertOne(
            Document(
                "service",
                GROUP.service
            ).append("lease_group", GROUP.name).append("partition", 0).append("owner", owner)
                .append("epoch", epoch).append("expires_at", expiresAt),
        )
    }

    private fun stored(collection: String, filter: Document): Document =
        MongoLogFixture.client.getDatabase(database).getCollection(collection).find(filter).first()!!

    @Test
    fun `a free lease acquired after the wait expires a ttl from the call's start`(): Unit = runBlocking {
        val store = waiting()
        val start = clock.millis()
        val lease = checkNotNull(store.acquire(GROUP, 0, ME, TTL))
        clock.millis().assert().isEqualTo(start + WAIT.inWholeMilliseconds)
        lease.expiresAt.assert().isEqualTo(start + TTL.inWholeMilliseconds)
        lease.epoch.assert().isEqualTo(1L)
        val document = stored("wow_lease", Document("service", GROUP.service).append("lease_group", GROUP.name))
        document.getLong("expires_at").assert().isEqualTo(start + TTL.inWholeMilliseconds)
        // Only the value of the expiry moved: the document holds the fields it held.
        document.keys.assert()
            .containsExactlyInAnyOrder("_id", "service", "lease_group", "partition", "owner", "epoch", "expires_at")
        leases().countDocuments().assert().isEqualTo(1L)
    }

    @Test
    fun `the caller's own lease live after the wait keeps its epoch and expires a ttl from the call's start`(): Unit =
        runBlocking {
            val store = waiting()
            val start = clock.millis()
            lease(ME, 4, start + (WAIT + 30.seconds).inWholeMilliseconds)
            val lease = checkNotNull(store.acquire(GROUP, 0, ME, TTL))
            lease.epoch.assert().isEqualTo(4L)
            lease.expiresAt.assert().isEqualTo(start + TTL.inWholeMilliseconds)
            stored(
                "wow_lease",
                Document("service", GROUP.service).append("lease_group", GROUP.name)
            ).getLong("expires_at")
                .assert().isEqualTo(start + TTL.inWholeMilliseconds)
        }

    @Test
    fun `a lease that expired during the wait is taken, its liveness read after the wait`(): Unit = runBlocking {
        val store = waiting()
        val start = clock.millis()
        // Live at the call's start, expired once the check passed.
        lease(OTHER, 7, start + 30.seconds.inWholeMilliseconds)
        val lease = checkNotNull(store.acquire(GROUP, 0, ME, TTL))
        lease.owner.assert().isEqualTo(ME)
        lease.epoch.assert().isEqualTo(8L)
        lease.expiresAt.assert().isEqualTo(start + TTL.inWholeMilliseconds)
    }

    @Test
    fun `my own lease that expired during the wait is taken with the next epoch`(): Unit = runBlocking {
        val store = waiting()
        val start = clock.millis()
        lease(ME, 2, start + 30.seconds.inWholeMilliseconds)
        val lease = checkNotNull(store.acquire(GROUP, 0, ME, TTL))
        lease.epoch.assert().isEqualTo(3L)
        lease.expiresAt.assert().isEqualTo(start + TTL.inWholeMilliseconds)
    }

    @Test
    fun `another owner's lease live after the wait is not taken`(): Unit = runBlocking {
        val store = waiting()
        val start = clock.millis()
        lease(OTHER, 7, start + (WAIT + 30.seconds).inWholeMilliseconds)
        store.acquire(GROUP, 0, ME, TTL).assert().isNull()
        stored("wow_lease", Document("service", GROUP.service).append("lease_group", GROUP.name)).getString("owner")
            .assert().isEqualTo(OTHER)
    }

    @Test
    fun `a heartbeat after the wait expires a ttl from the call's start`(): Unit = runBlocking {
        val store = waiting()
        val start = clock.millis()
        val member = store.heartbeat(SERVICE, ME, "10.0.0.1:8080", TTL, setOf(GROUP.name))
        clock.millis().assert().isEqualTo(start + WAIT.inWholeMilliseconds)
        member.expiresAt.assert().isEqualTo(start + TTL.inWholeMilliseconds)
        val document = stored("wow_lease_member", Document("service", SERVICE))
        document.getLong("expires_at").assert().isEqualTo(start + TTL.inWholeMilliseconds)
        document.keys.assert()
            .containsExactlyInAnyOrder(
                "_id",
                "service",
                "membership",
                "node",
                "address",
                "expires_at",
                "groups",
                "wow_version",
            )
        members().countDocuments(Filters.eq("service", SERVICE)).assert().isEqualTo(1L)
        // Live after the wait: the members read it.
        store.members(SERVICE).map { it.node }.assert().containsExactly(ME)
    }

    /** A client whose `listIndexes` moves the clock of the database it lists by [WAIT]. */
    private object Waiting {
        val client: MongoClient by lazy {
            MongoClients.create(
                MongoClientSettings.builder()
                    .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
                    .addCommandListener(
                        object : CommandListener {
                            override fun commandStarted(event: CommandStartedEvent) {
                                if (event.commandName == "listIndexes") {
                                    waits[event.databaseName]?.advance(WAIT)
                                }
                            }
                        },
                    )
                    .build(),
            )
        }
    }

    private companion object {
        const val SERVICE = "svc"
        val GROUP = LeaseGroup.of(SERVICE, "g")
        const val ME = "me"
        const val OTHER = "other"

        /**
         * Longer than [WAIT], so the lease written is live after it, as a wait within a call's bound (at most its TTL)
         * leaves it. The bound itself runs on the monotonic clock, which the moved clock does not touch.
         */
        val TTL = 2.minutes

        /** How long the key check took, on the store's clock. */
        val WAIT = 60.seconds

        /** The clock each database's key checks move. */
        val waits = ConcurrentHashMap<String, MutableClock>()
    }
}
