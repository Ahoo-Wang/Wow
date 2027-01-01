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

package me.ahoo.wow.cocache

import io.lettuce.core.RedisURI
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.redis.RedisBackend
import me.ahoo.cocache.redis.RedisBackendOptions
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.read.TenantQueryApi
import me.ahoo.wow.spi.sink.CommitMark
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import tools.jackson.databind.node.ObjectNode
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A view of the aggregate `shop.order`, as an api module generates one. */
@StateView("shop.order")
data class RedisOrderView(val item: String)

/**
 * The owner and two readers of one aggregate type, each a node with its own CoCache runtime on one Redis: what one
 * reads from the owner on a miss, the other reads from Redis; the owner's writes at their versions, which no replay
 * takes back and which win over a reader's fill in flight.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisStateViewCachesTest {
    private val redis = GenericContainer(REDIS_IMAGE).withExposedPorts(REDIS_PORT).also { it.start() }
    private val order = AggregateType("shop", "order")
    private val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
    private val api = apiOf(snapshots, ReadFreshness.CURRENT)
    private val firstNode = runtime()
    private val secondNode = runtime()
    private val ownerNode = runtime()
    private val first = StateViewCaches(CoCacheFactory(firstNode)) { api }
    private val second = StateViewCaches(CoCacheFactory(secondNode)) { api }
    private val writer = StateViewCaches(CoCacheFactory(ownerNode)) { api }
        .writerOf(RedisOrderView::class.java)

    /** The owner's queries: [rows] for every tenant, each list reporting [freshness] before its first row. */
    private fun apiOf(rows: TenantSnapshotQueries<ObjectNode>, freshness: ReadFreshness): TenantQueryApi = mockk {
        every { tenant(any()) } answers {
            mockk<SubscriptionQueries> {
                fun observed(listener: FreshnessListener): SubscriptionQueries = mockk {
                    every { snapshots(order) } returns object : TenantSnapshotQueries<ObjectNode> by rows {
                        override fun list(query: ListQuery): Flow<Snapshot<ObjectNode>> =
                            rows.list(query).onStart { listener.read(freshness) }
                    }
                }
                every { snapshots(order) } returns rows
                every { observing(any()) } answers { observed(firstArg()) }
                every { (this@mockk as Queries).observing(any()) } answers { observed(firstArg()) }
            }
        }
    }

    private fun orderState(item: String): ObjectNode = WowJson.mapper.valueToTree(RedisOrderView(item))

    private fun runtime(): CacheRuntime = CacheRuntime.builder().backend(
        RedisBackend.standalone(
            RedisURI.create(redis.host, redis.getMappedPort(REDIS_PORT)),
            RedisBackendOptions(clientName = "wow-cocache-" + UUID.randomUUID()),
        ),
    ).build()

    private fun keyOf(): StateKey = StateKey("t", UUID.randomUUID().toString())

    /**
     * Reads with [read] until it gives [expected], within [SETTLED], failing with what it read last. Another node's
     * local tier learns of the owner's write or delete through the invalidation the writer publishes, which the writer
     * does not await: it arrives after `write` or `delete` returns, and the node reads the new state once it has
     * (#8525). A node reads at once what it reads from Redis or from the owner on a miss.
     */
    private suspend fun <T> reads(expected: T, read: suspend () -> T) {
        var last = read()
        withTimeoutOrNull(SETTLED) {
            while (last != expected) {
                delay(POLL)
                last = read()
            }
        }
        last.assert().isEqualTo(expected)
    }

    @AfterAll
    fun close() {
        firstNode.close()
        secondNode.close()
        ownerNode.close()
        redis.stop()
    }

    @Test
    fun `a state one node read from the owner should be the other node's from Redis`() = runBlocking<Unit> {
        val key = keyOf()
        coEvery { snapshots.state(key.id) } returns
            Snapshot.of(order.ref("t", key.id), 3, Scope.NONE, emptyMap(), false, null, 0, 0, orderState("book"))
        first.of<RedisOrderView>().get(key).assert().isEqualTo(RedisOrderView("book"))
        second.of<RedisOrderView>().get(key).assert().isEqualTo(RedisOrderView("book"))
        coVerify(exactly = 1) { snapshots.state(key.id) }
    }

    @Test
    fun `an absent aggregate should be read from the owner once, for both nodes`() = runBlocking<Unit> {
        val key = keyOf()
        coEvery { snapshots.state(key.id) } returns null
        first.of<RedisOrderView>().get(key).assert().isNull()
        second.of<RedisOrderView>().get(key).assert().isNull()
        coVerify(exactly = 1) { snapshots.state(key.id) }
    }

    @Test
    fun `a batch should read the owner once, and the other node Redis`() = runBlocking<Unit> {
        val keys = listOf(keyOf(), keyOf())
        every { snapshots.list(any()) } returns flowOf(
            *keys.map {
                Snapshot.of(order.ref("t", it.id), 1, Scope.NONE, emptyMap(), false, null, 0, 0, orderState(it.id))
            }.toTypedArray(),
        )
        val expected = keys.associateWith { RedisOrderView(it.id) }
        first.of<RedisOrderView>().getAll(keys).assert().isEqualTo(expected)
        second.of<RedisOrderView>().getAll(keys).assert().isEqualTo(expected)
        verify(exactly = 1) {
            @Suppress("IgnoredReturnValue")
            snapshots.list(any())
        }
    }

    @Test
    fun `a batch whose list is behind should share the committed states, read from the owner once`() =
        runBlocking<Unit> {
            val keys = listOf(keyOf(), keyOf())
            fun rowOf(key: StateKey, version: Int, item: String): Snapshot<ObjectNode> {
                val ref = order.ref("t", key.id)
                return Snapshot.of(ref, version, Scope.NONE, emptyMap(), false, null, 0, 0, orderState(item))
            }
            // Behind: it answers an older state of the first aggregate, and has not seen the second one.
            val behind = mockk<TenantSnapshotQueries<ObjectNode>>()
            every { behind.list(any()) } returns flowOf(rowOf(keys.first(), 1, "stale"))
            keys.forEach { coEvery { behind.state(it.id) } returns rowOf(it, 2, "committed-${it.id}") }
            val owner = apiOf(behind, ReadFreshness.BEHIND)
            val expected = keys.associateWith { RedisOrderView("committed-${it.id}") }
            runtime().use { one ->
                StateViewCaches(CoCacheFactory(one)) { owner }.of<RedisOrderView>().getAll(keys)
                    .assert().isEqualTo(expected)
            }
            runtime().use { other ->
                StateViewCaches(CoCacheFactory(other)) { owner }.of<RedisOrderView>().getAll(keys)
                    .assert().isEqualTo(expected)
            }
            keys.forEach { coVerify(exactly = 1) { behind.state(it.id) } }
            verify(exactly = 1) {
                @Suppress("IgnoredReturnValue")
                behind.list(any())
            }
        }

    @Test
    fun `the owner's writes should reach the readers in version order, a replay refused`() = runBlocking<Unit> {
        val key = keyOf()
        writer.write(key, RedisOrderView("v1"), 1).assert().isTrue()
        reads(RedisOrderView("v1")) { first.of<RedisOrderView>().get(key) }
        writer.write(key, RedisOrderView("v2"), 2).assert().isTrue()
        writer.write(key, RedisOrderView("v1"), 1).assert().isFalse()
        writer.write(key, RedisOrderView("again"), 2).assert().isFalse()
        reads(RedisOrderView("v2")) { first.of<RedisOrderView>().get(key) }
        reads(RedisOrderView("v2")) { second.of<RedisOrderView>().get(key) }
        coVerify(exactly = 0) { snapshots.state(key.id) }
    }

    @Test
    fun `a deleted aggregate should not be resurrected by an older state`() = runBlocking<Unit> {
        val deleted = keyOf()
        writer.write(deleted, RedisOrderView("v1"), 1).assert().isTrue()
        writer.delete(deleted, 2).assert().isTrue()
        writer.write(deleted, RedisOrderView("v1"), 1).assert().isFalse()
        reads(null) { first.of<RedisOrderView>().get(deleted) }
        // A deletion a reader reads on a miss is a tombstone at its version too.
        val read = keyOf()
        coEvery { snapshots.state(read.id) } returns
            Snapshot.of(order.ref("t", read.id), 4, Scope.NONE, emptyMap(), true, null, 0, 0, orderState("gone"))
        first.of<RedisOrderView>().get(read).assert().isNull()
        writer.write(read, RedisOrderView("replayed"), 3).assert().isFalse()
        reads(null) { second.of<RedisOrderView>().get(read) }
    }

    @Test
    fun `the owner's write should win over a reader's fill in flight`() = runBlocking<Unit> {
        val key = keyOf()
        val loading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { snapshots.state(key.id) } coAnswers {
            loading.complete(Unit)
            release.await()
            Snapshot.of(order.ref("t", key.id), 1, Scope.NONE, emptyMap(), false, null, 0, 0, orderState("stale"))
        }
        val fill = async { first.of<RedisOrderView>().get(key) }
        loading.await()
        writer.write(key, RedisOrderView("fresh"), 4).assert().isTrue()
        release.complete(Unit)
        fill.await()
        reads(RedisOrderView("fresh")) { first.of<RedisOrderView>().get(key) }
        reads(RedisOrderView("fresh")) { second.of<RedisOrderView>().get(key) }
        coVerify(exactly = 1) { snapshots.state(key.id) }
    }

    @Test
    fun `slash and percent-encoded tenant keys should stay isolated across nodes on Redis`() = runBlocking<Unit> {
        val run = UUID.randomUUID().toString()
        val slashTenant = StateKey("t-$run/sub", "id")
        val slashId = StateKey("t-$run", "sub/id")
        val encodedTenant = StateKey("t-$run%2Fsub", "id")

        writer.write(slashTenant, RedisOrderView("slash-tenant"), 1).assert().isTrue()
        writer.write(slashId, RedisOrderView("slash-id"), 1).assert().isTrue()
        writer.write(encodedTenant, RedisOrderView("encoded-tenant"), 1).assert().isTrue()

        val expected = mapOf(
            slashTenant to RedisOrderView("slash-tenant"),
            slashId to RedisOrderView("slash-id"),
            encodedTenant to RedisOrderView("encoded-tenant"),
        )
        val keys = listOf(slashTenant, slashId, encodedTenant)
        reads(expected) { first.of<RedisOrderView>().getAll(keys) }
        reads(expected) { second.of<RedisOrderView>().getAll(keys) }

        writer.delete(slashTenant, 2).assert().isTrue()
        reads(null) { second.of<RedisOrderView>().get(slashTenant) }
        reads(RedisOrderView("slash-id")) { second.of<RedisOrderView>().get(slashId) }
        reads(RedisOrderView("encoded-tenant")) { second.of<RedisOrderView>().get(encodedTenant) }
    }

    /** The commits the owner's writes name (#10449), and what a refused start tells the operator to delete. */
    @Test
    fun `a partition's last commit should stay named in Redis until the type's keys are deleted`() = runBlocking<Unit> {
        val prefix = "cocache:wow.shop.order:"
        val last = CommitMark(order.ref("t", "o-1"), 3, "append-3", LogPosition(PARTITION, 7), "c-3")
        val earlier = last.copy(
            version = 2,
            appendId = "append-2",
            position = LogPosition(PARTITION, 6),
            commandId = "c-2",
        )
        val restarted = second.writerOf(RedisOrderView::class.java).marks
        writer.marks.put(last)
        writer.marks.put(earlier)
        listOf(0, PARTITION).map { restarted.of(it) }.assert().isEqualTo(listOf(null, last))
        redisCli("pttl", "${prefix}commit:$PARTITION").toLong().assert().isGreaterThan(TEN_YEARS_MILLIS)

        restarted.remedy.assert().contains("$prefix*")
        redisCli("--scan", "--pattern", "$prefix*").lines().forEach { redisCli("del", it) }
        // Asked of Redis, not of the copy this node read above.
        restarted.of(PARTITION).assert().isNull()
        writer.marks.put(earlier)
        reads(earlier) { restarted.of(PARTITION) }
    }

    private fun redisCli(vararg command: String): String =
        redis.execInContainer("redis-cli", *command).also { it.exitCode.assert().isZero() }.stdout.trim()

    private companion object {
        const val PARTITION = 5
        const val TEN_YEARS_MILLIS = 315_360_000_000

        /** CI-only and pinned, as the other backends' images are (WowContainers). */
        const val REDIS_IMAGE = "redis:7.4-alpine"
        const val REDIS_PORT = 6379

        /** How long another node may take to receive an invalidation, far past what a CI runner needs. */
        val SETTLED = 10.seconds

        /** The pause between two reads while one is awaited. */
        val POLL = 10.milliseconds
    }
}
