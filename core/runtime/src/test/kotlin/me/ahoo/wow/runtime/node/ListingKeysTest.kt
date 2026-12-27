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

package me.ahoo.wow.runtime.node

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.Base64
import java.util.HexFormat
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** The keys the nodes of a service seal their listings' cursors with: how each finds the others', and for how long. */
@OptIn(ExperimentalCoroutinesApi::class)
class ListingKeysTest : ServiceNodeFixtures() {
    private val clock = MutableClock()
    private val time = TestTimeSource()
    private val store = CountedLeases(InMemoryLeaseStore(clock))

    private fun keysOf(node: String, vararg stores: LeaseStore = arrayOf(store)): ListingKeys =
        ListingKeys(SERVICE, node, { "$node.internal:7070" }, { stores.toList() }, time)

    /** Lets [by] pass for the store and for the nodes. */
    private fun pass(by: Duration) {
        clock.advance(by)
        time += by
    }

    @Test
    fun `a key is recorded once it is first used, and again when its record is half an hour old`() = runTest {
        val keys = keysOf("node-a")
        store.heartbeats.assert().isZero()

        val own = List(8) { async { keys.own() } }.awaitAll().distinct().single()

        store.heartbeats.assert().isEqualTo(1)
        val record = store.members(SERVICE, ListingKeys.MEMBERSHIP).single()
        val id = own.id.toULong().toString(16)
        record.node.assert().isEqualTo("node-a/$id")
        record.address.assert().isEqualTo("node-a.internal:7070")
        record.expiresAt.assert().isEqualTo(clock.millis() + 1.hours.inWholeMilliseconds)
        record.groups.single().assert().startsWith("$id.")
        // A membership of its own: the node joins none of the service's by it.
        store.members(SERVICE).assert().isEmpty()

        pass(ListingKeys.RENEW - 1.seconds)
        keys.own().assert().isSameAs(own)
        store.heartbeats.assert().isEqualTo(1)
        pass(1.seconds)
        keys.own().assert().isSameAs(own)
        store.heartbeats.assert().isEqualTo(2)
        store.members(SERVICE, ListingKeys.MEMBERSHIP).single().expiresAt.assert()
            .isEqualTo(clock.millis() + 1.hours.inWholeMilliseconds)
    }

    @Test
    fun `every node finds the key of another, which outlives its node by at least half an hour`() = runTest {
        val gone = keysOf("node-a").own()
        // Used last just before its record is written again: the least a key has left.
        pass(ListingKeys.RENEW - 1.seconds)

        val found = keysOf("node-b").find(gone.id)
        found!!.secret().assert().isEqualTo(gone.secret())
        pass(ListingKeys.TTL - ListingKeys.RENEW)
        // A node that starts only now, the one that sealed long gone.
        keysOf("node-c").find(gone.id)!!.secret().assert().isEqualTo(gone.secret())
    }

    @Test
    fun `a node started again under the same id leaves the key it had before to be found`() = runTest {
        val before = keysOf("node-a").own()
        val again = keysOf("node-a")
        val after = again.own()

        after.id.assert().isNotEqualTo(before.id)
        again.find(before.id)!!.secret().assert().isEqualTo(before.secret())
        val other = keysOf("node-b")
        listOf(before, after).forEach { other.find(it.id)!!.secret().assert().isEqualTo(it.secret()) }
    }

    @Test
    fun `a key is found no more once its record expired, not even by a node that had read it`() = runTest {
        val gone = keysOf("node-a").own()
        val other = keysOf("node-b")
        other.find(gone.id).assert().isNotNull()

        pass(61.minutes)

        other.find(gone.id).assert().isNull()
        keysOf("node-c").find(gone.id).assert().isNull()
    }

    @Test
    fun `a node knows its own key without a store, and keys of its own alone when it shares none`() = runTest {
        val local = ListingKeys.local()
        val own = local.own()
        local.find(own.id).assert().isSameAs(own)
        ListingKeys.local().find(own.id).assert().isNull()
        testScheduler.currentTime.assert().isZero()

        val keys = keysOf("node-a")
        keys.find(keys.own().id).assert().isSameAs(keys.own())
        store.reads.assert().isZero()
    }

    @Test
    fun `ids made up cost one read a second, whoever asks for them`() = runTest {
        val keys = keysOf("node-b")
        keys.find(0).assert().isNull()
        store.reads.assert().isEqualTo(1)

        (1L..500L).map { id -> async { keys.find(id) } }.awaitAll().filterNotNull().assert().isEmpty()

        // Each asked within the second of the first read: all of them waited it out, and one read answered them.
        store.reads.assert().isEqualTo(2)
        testScheduler.currentTime.assert().isEqualTo(ListingKeys.READ_EVERY.inWholeMilliseconds)
    }

    @Test
    fun `a key recorded just after a read is found by the next one, not taken for one made up`() = runTest {
        val other = keysOf("node-b")
        other.find(0).assert().isNull()

        val own = keysOf("node-a").own()

        other.find(own.id)!!.secret().assert().isEqualTo(own.secret())
        store.reads.assert().isEqualTo(2)
        // Known from here on.
        other.find(own.id).assert().isNotNull()
        store.reads.assert().isEqualTo(2)
    }

    @Test
    fun `a store that does not answer is an outage, not a key that is not there, and is asked again`() = runTest {
        val keys = keysOf("node-a")
        store.down = true
        val refused = runCatching { keys.own() }.exceptionOrNull()
        refused.assert().isInstanceOf(StorageUnavailableException::class.java)
        store.down = false
        val own = keys.own()
        store.heartbeats.assert().isEqualTo(1)

        val other = keysOf("node-b")
        store.down = true
        runCatching { other.find(own.id) }.exceptionOrNull().assert()
            .isInstanceOf(StorageUnavailableException::class.java)
        store.down = false
        other.find(own.id).assert().isNotNull()
    }

    @Test
    fun `a key is recorded in every store of the node, and found where one of them does not answer`() = runTest {
        val second = CountedLeases(InMemoryLeaseStore(clock))
        val own = keysOf("node-a", store, second).own()
        listOf(store, second).forEach { it.members(SERVICE, ListingKeys.MEMBERSHIP).assert().hasSize(1) }

        // A node of other contexts shares only the second store with it.
        keysOf("node-b", second).find(own.id).assert().isNotNull()
        store.down = true
        keysOf("node-c", store, second).find(own.id).assert().isNotNull()
        // No cursor is sealed that a node of the store that did not take the key could not open.
        runCatching { keysOf("node-d", second, store).own() }.exceptionOrNull().assert()
            .isInstanceOf(StorageUnavailableException::class.java)
    }

    @Test
    fun `a record that holds no key is passed over`() = runTest {
        val short = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16))
        val strange = setOf("", "none", "x.$short", "2.$short", "3.not base64")
        store.heartbeat(SERVICE, "node-z", "node-z.internal:7070", 1.hours, strange, ListingKeys.MEMBERSHIP)
        val own = keysOf("node-a").own()

        val other = keysOf("node-b")
        other.find(own.id).assert().isNotNull()
        listOf(2L, 3L).forEach { other.find(it).assert().isNull() }
    }

    @Test
    fun `neither a text nor a log line tells a key`() = runTest {
        val root = LoggerFactory.getLogger("me.ahoo.wow") as Logger
        val level = root.level
        root.level = Level.TRACE
        try {
            LoggedEvents(root).use { logged ->
                val keys = keysOf("node-a")
                val own = keys.own()
                val other = keysOf("node-b")
                val found = other.find(own.id)!!
                store.down = true
                runCatching { keysOf("node-c").find(own.id) }.exceptionOrNull().assert().isNotNull()

                own.toString().assert().isEqualTo("ListingKey(id=${own.id})")
                val texts = logged.messages + listOf(own, found, keys, other).map { "$it" }
                val secret = own.secret()
                listOf(
                    Base64.getUrlEncoder().withoutPadding().encodeToString(secret),
                    Base64.getEncoder().withoutPadding().encodeToString(secret),
                    HexFormat.of().formatHex(secret),
                    secret.contentToString(),
                ).forEach { told -> texts.filter { told in it }.assert().isEmpty() }
            }
        } finally {
            root.level = level
        }
    }

    @Test
    fun `the secret handed out is a copy`() = runTest {
        val own = keysOf("node-a").own()
        val secret = own.secret()
        secret.size.assert().isEqualTo(32)
        own.secret().fill(0)
        own.secret().assert().isEqualTo(secret)
    }

    @Test
    fun `the nodes of a service find each other's keys over the stores they share, a stopped node's too`(): Unit =
        runBlocking {
            val backends = InMemoryBackends()
            val first = node("node-1", BANK, LEDGER, backends = backends)
            val second = node("node-2", BANK, backends = backends)
            first.start()
            val own = first.listingKeys.own()
            // Each context of these backends has a lease store of its own: the key is in both.
            listOf(BANK, LEDGER).forEach { context ->
                backends.backends(context).leases.members(NODE_SERVICE, ListingKeys.MEMBERSHIP)
                    .map { it.node.substringBefore('/') }.assert().containsExactly("node-1")
            }

            first.stop()

            second.listingKeys.find(own.id)!!.secret().assert().isEqualTo(own.secret())
        }

    /** [leases], its calls counted, which fails while it is [down]. */
    private class CountedLeases(private val leases: LeaseStore) : LeaseStore by leases {
        var down = false
        var heartbeats = 0
            private set
        var reads = 0
            private set

        override suspend fun heartbeat(
            service: String,
            node: String,
            address: String,
            ttl: Duration,
            groups: Set<String>,
            membership: String,
        ): Member {
            check(!down) { "The lease store is down." }
            heartbeats++
            return leases.heartbeat(service, node, address, ttl, groups, membership)
        }

        override suspend fun members(service: String, membership: String): List<Member> {
            check(!down) { "The lease store is down." }
            reads++
            return leases.members(service, membership)
        }
    }

    private companion object {
        const val SERVICE = "shop-service"
    }
}
