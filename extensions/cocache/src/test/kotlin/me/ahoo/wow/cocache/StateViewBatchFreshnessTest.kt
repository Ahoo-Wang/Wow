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

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.cocache.api.StateViewUnavailableException
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.read.TenantQueryApi
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.node.ObjectNode
import java.net.ConnectException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Contract tests for batch miss loading in [StateViewLoader.loadAll]: list answers are trusted only when the owner
 * reports [ReadFreshness.CURRENT]; missing keys, non-current answers, and query refusals fall back to committed
 * per-key [TenantSnapshotQueries.state] reads with bounded concurrency.
 */
class StateViewBatchFreshnessTest {
    private val backend = InMemoryBackend()
    private val owner = runtimeOn(backend)
    private val reader = runtimeOn(backend)
    private val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
    private val writer = StateViewCaches(CoCacheFactory(owner)) { observedQueryApiOf(snapshots) }
        .writerOf(OrderView::class.java)

    @AfterEach
    fun close() {
        owner.close()
        reader.close()
    }

    private fun cacheWith(freshness: () -> ReadFreshness?) =
        StateViewCaches(CoCacheFactory(reader)) { observedQueryApiOf(snapshots, freshness = freshness) }
            .of<OrderView>()

    @ParameterizedTest
    @ValueSource(strings = ["BEHIND", "REBUILDING", "UNKNOWN", "UNREPORTED"])
    fun `a batch whose list query is not current falls back to committed state for every key`(mode: String): Unit =
        runBlocking {
            val reported = if (mode == "UNREPORTED") null else ReadFreshness.valueOf(mode)
            val k1 = StateKey("t", "o-1")
            val k2 = StateKey("t", "o-2")
            every { snapshots.list(any()) } returns flowOf(
                stateOf("o-1", 1, "stale-1"),
                stateOf("o-2", 1, "stale-2"),
            )
            coEvery { snapshots.state("o-1") } returns stateOf("o-1", 2, "committed-1")
            coEvery { snapshots.state("o-2") } returns stateOf("o-2", 3, "committed-2")

            cacheWith { reported }.getAll(listOf(k1, k2)).assert().isEqualTo(
                mapOf(k1 to OrderView("committed-1"), k2 to OrderView("committed-2")),
            )
            coVerify(exactly = 1) { snapshots.state("o-1") }
            coVerify(exactly = 1) { snapshots.state("o-2") }
        }

    @Test
    fun `a current list query returning a subset reads only the missing keys via committed state`(): Unit =
        runBlocking {
            val k1 = StateKey("t", "o-1")
            val k2 = StateKey("t", "o-2")
            every { snapshots.list(any()) } returns flowOf(stateOf("o-1", 2, "listed-1"))
            coEvery { snapshots.state("o-2") } returns stateOf("o-2", 1, "committed-2")

            cacheWith { ReadFreshness.CURRENT }.getAll(listOf(k1, k2)).assert().isEqualTo(
                mapOf(k1 to OrderView("listed-1"), k2 to OrderView("committed-2")),
            )
            coVerify(exactly = 0) { snapshots.state("o-1") }
            coVerify(exactly = 1) { snapshots.state("o-2") }
        }

    @Test
    fun `a current list query returning every requested key uses the fast path without per-key reads`(): Unit =
        runBlocking {
            val live = StateKey("t", "o-1")
            val deleted = StateKey("t", "o-2")
            every { snapshots.list(any()) } returns flowOf(
                stateOf("o-1", 2, "book"),
                stateOf("o-2", 4, "gone", deleted = true),
            )

            val cache = cacheWith { ReadFreshness.CURRENT }
            cache.getAll(listOf(live, deleted)).assert().isEqualTo(mapOf(live to OrderView("book")))
            coVerify(exactly = 0) { snapshots.state(any<String>()) }
            // Tombstone from the current list refuses older versions.
            writer.write(deleted, OrderView("replayed"), 3).assert().isFalse()
            cache.get(deleted).assert().isNull()
        }

    @Test
    fun `a current list missing a truly absent key confirms via state and negative-caches the absence`(): Unit =
        runBlocking {
            val absent = StateKey("t", "missing-1")
            every { snapshots.list(any()) } returns flowOf()
            coEvery { snapshots.state("missing-1") } returns null

            val cache = cacheWith { ReadFreshness.CURRENT }
            cache.getAll(listOf(absent)).assert().isEmpty()
            cache.getAll(listOf(absent)).assert().isEmpty()
            coVerify(exactly = 1) { snapshots.state("missing-1") }
        }

    @Test
    fun `a non-current list whose committed fallback finds a deleted aggregate caches a versioned tombstone`(): Unit =
        runBlocking {
            val deleted = StateKey("t", "o-del")
            every { snapshots.list(any()) } returns flowOf()
            coEvery { snapshots.state("o-del") } returns stateOf("o-del", 4, "gone", deleted = true)

            val cache = cacheWith { ReadFreshness.BEHIND }
            cache.getAll(listOf(deleted)).assert().isEmpty()
            writer.write(deleted, OrderView("replayed"), 3).assert().isFalse()
            cache.get(deleted).assert().isNull()
            writer.write(deleted, OrderView("recreated"), 5).assert().isTrue()
            cache.get(deleted).assert().isEqualTo(OrderView("recreated"))
        }

    @Test
    fun `multi-chunk batches judge each chunk by its own freshness independently`(): Unit = runBlocking {
        val call = AtomicInteger()
        every { snapshots.list(any()) } answers {
            val chunk = call.incrementAndGet()
            if (chunk == 1) {
                flowOf(*(1..StateViewLoader.MAX_BATCH).map { stateOf("o-$it", 1, "listed-$it") }.toTypedArray())
            } else {
                flowOf(stateOf("o-${StateViewLoader.MAX_BATCH + 1}", 1, "stale-last"))
            }
        }
        val lastId = "o-${StateViewLoader.MAX_BATCH + 1}"
        coEvery { snapshots.state(lastId) } returns stateOf(lastId, 2, "committed-last")

        val freshness = AtomicInteger()
        val api = observedQueryApiOf(snapshots) {
            if (freshness.incrementAndGet() == 1) ReadFreshness.CURRENT else ReadFreshness.BEHIND
        }
        val keys = (1..(StateViewLoader.MAX_BATCH + 1)).map { StateKey("t", "o-$it") }
        val result = StateViewLoader(ORDER) { api }.loadAll(keys)
        result.size.assert().isEqualTo(StateViewLoader.MAX_BATCH + 1)
        result.getValue(StateKey("t", lastId)).version.assert().isEqualTo(2L)
        coVerify(exactly = 1) { snapshots.state(lastId) }
        coVerify(exactly = 0) { snapshots.state("o-1") }
    }

    @Test
    fun `multi-tenant and duplicate keys are isolated by tenant and read once per distinct key`(): Unit =
        runBlocking {
            val t1 = mockk<TenantSnapshotQueries<ObjectNode>>()
            val t2 = mockk<TenantSnapshotQueries<ObjectNode>>()
            every { t1.list(any()) } returns flowOf(stateOf("same", 1, "stale-t1", tenantId = "t1"))
            every { t2.list(any()) } returns flowOf(stateOf("same", 1, "stale-t2", tenantId = "t2"))
            coEvery { t1.state("same") } returns stateOf("same", 2, "from-t1", tenantId = "t1")
            coEvery { t2.state("same") } returns stateOf("same", 3, "from-t2", tenantId = "t2")

            val api = observedQueryApiByTenant(freshness = { ReadFreshness.BEHIND }) { tenantId ->
                if (tenantId == "t1") t1 else t2
            }
            val k1 = StateKey("t1", "same")
            val k2 = StateKey("t2", "same")
            val cache = StateViewCaches(CoCacheFactory(reader)) { api }.of<OrderView>()
            cache.getAll(listOf(k1, k1, k2, k2)).assert().isEqualTo(
                mapOf(k1 to OrderView("from-t1"), k2 to OrderView("from-t2")),
            )
            coVerify(exactly = 1) { t1.state("same") }
            coVerify(exactly = 1) { t2.state("same") }
        }

    @ParameterizedTest
    @CsvSource(
        "wow.query.invalid, 400",
        "wow.auth.forbidden, 403",
        "wow.not_found, 404",
        "wow.query.conflict, 409",
    )
    fun `a non-transient list query refusal falls back to committed state reads`(code: String, status: Int): Unit =
        runBlocking {
            val k1 = StateKey("t", "o-1")
            val k2 = StateKey("t", "o-2")
            every { snapshots.list(any()) } throws
                WowProblemException(code, status, RetryAdvice.NONE, null, "Query refused.")
            coEvery { snapshots.state("o-1") } returns stateOf("o-1", 2, "ok-1")
            coEvery { snapshots.state("o-2") } returns stateOf("o-2", 3, "ok-2")

            cacheWith { ReadFreshness.CURRENT }.getAll(listOf(k1, k2)).assert().isEqualTo(
                mapOf(k1 to OrderView("ok-1"), k2 to OrderView("ok-2")),
            )
            coVerify(exactly = 1) { snapshots.state("o-1") }
            coVerify(exactly = 1) { snapshots.state("o-2") }
        }

    @Test
    fun `transient list failures fail fast as unavailable without per-key amplification`(): Unit = runBlocking {
        val keys = listOf(StateKey("t", "o-1"), StateKey("t", "o-2"))
        val failures = listOf(
            WowProblemException("wow.unavailable", 503, RetryAdvice.SAME_REQUEST, null, "Down."),
            WowProblemException("wow.query.busy", 429, RetryAdvice.SAME_REQUEST, null, "Busy."),
            ConnectException("Connection refused"),
        )
        for (error in failures) {
            every { snapshots.list(any()) } throws error
            val thrown = runCatching {
                StateViewLoader(ORDER) { observedQueryApiOf(snapshots) }.loadAll(keys)
            }.exceptionOrNull() as StateViewUnavailableException
            thrown.keys.assert().containsExactlyInAnyOrderElementsOf(keys)
        }
        coVerify(exactly = 0) { snapshots.state(any<String>()) }
    }

    @Test
    fun `when both list and committed state refuse with 403 the refusal propagates as is`(): Unit = runBlocking {
        val listRefused = WowProblemException("wow.auth.forbidden", 403, RetryAdvice.NONE, null, "List denied.")
        val stateRefused = WowProblemException("wow.auth.forbidden", 403, RetryAdvice.NONE, null, "State denied.")
        every { snapshots.list(any()) } throws listRefused
        coEvery { snapshots.state(any<String>()) } throws stateRefused

        val failure = runCatching {
            cacheWith { ReadFreshness.CURRENT }.getAll(listOf(StateKey("t", "o-1")))
        }.exceptionOrNull()
        (failure is StateViewUnavailableException).assert().isFalse()
        val causes = generateSequence(failure) { it.cause }.toList()
        causes.any { it === stateRefused }.assert().isTrue()
        causes.any { it === listRefused }.assert().isFalse()
        coVerify(exactly = 1) { snapshots.state("o-1") }
    }

    @ParameterizedTest
    @CsvSource(
        "5, true, 4, false",
        "4, false, 5, true",
        "2, false, 5, false",
        "5, false, 2, false",
    )
    fun `an id a current list answers twice is read as committed, whichever of its rows comes last`(
        first: Int,
        firstDeleted: Boolean,
        last: Int,
        lastDeleted: Boolean,
    ): Unit = runBlocking {
        val twice = StateKey("t", "o-1")
        val once = StateKey("t", "o-2")
        every { snapshots.list(any()) } returns flowOf(
            stateOf("o-1", first, "first", deleted = firstDeleted),
            stateOf("o-2", 1, "listed-2"),
            stateOf("o-1", last, "last", deleted = lastDeleted),
        )
        coEvery { snapshots.state("o-1") } returns stateOf("o-1", 6, "committed-1")

        val loaded = StateViewLoader(ORDER) { observedQueryApiOf(snapshots) }.loadAll(listOf(twice, once))
        loaded.mapValues { (_, state) -> state.version }.assert().isEqualTo(mapOf(twice to 6L, once to 1L))
        coVerify(exactly = 1) { snapshots.state("o-1") }
        coVerify(exactly = 1) { snapshots.state(any<String>()) }
    }

    @Test
    fun `a current list's unrequested row is ignored and hides no missing key`(): Unit = runBlocking {
        val listed = StateKey("t", "o-1")
        val missing = StateKey("t", "o-2")
        every { snapshots.list(any()) } returns flowOf(
            stateOf("o-1", 2, "listed-1"),
            stateOf("unrequested", 9, "stray"),
        )
        coEvery { snapshots.state("o-2") } returns stateOf("o-2", 3, "committed-2")

        val loaded = StateViewLoader(ORDER) { observedQueryApiOf(snapshots) }.loadAll(listOf(listed, missing))
        loaded.mapValues { (_, state) -> state.version }.assert().isEqualTo(mapOf(listed to 2L, missing to 3L))
        coVerify(exactly = 1) { snapshots.state("o-2") }
        coVerify(exactly = 1) { snapshots.state(any<String>()) }
    }

    @ParameterizedTest
    @EnumSource
    fun `a current list's row of another aggregate is ignored and its id read as committed`(foreign: Foreign): Unit =
        runBlocking {
            val k1 = StateKey("t", "o-1")
            val k2 = StateKey("t", "o-2")
            every { snapshots.list(any()) } returns flowOf(foreign.rowOf("o-1"), stateOf("o-2", 1, "listed-2"))
            coEvery { snapshots.state("o-1") } returns stateOf("o-1", 2, "committed-1")

            cacheWith { ReadFreshness.CURRENT }.getAll(listOf(k1, k2)).assert().isEqualTo(
                mapOf(k1 to OrderView("committed-1"), k2 to OrderView("listed-2")),
            )
            coVerify(exactly = 1) { snapshots.state("o-1") }
            coVerify(exactly = 1) { snapshots.state(any<String>()) }
        }

    @ParameterizedTest
    @EnumSource
    fun `a committed state of another aggregate is loaded under no key asked for`(foreign: Foreign): Unit =
        runBlocking {
            val k1 = StateKey("t", "o-1")
            val k2 = StateKey("t", "o-2")
            every { snapshots.list(any()) } returns flowOf(foreign.rowOf("o-1"), foreign.rowOf("o-2"))
            coEvery { snapshots.state(any<String>()) } coAnswers { foreign.rowOf(firstArg()) }

            val loader = StateViewLoader(ORDER) { observedQueryApiOf(snapshots) }
            loader.load(k1).assert().isNull()
            // One id left open is read alone, several by the workers.
            loader.loadAll(listOf(k1)).assert().isEmpty()
            loader.loadAll(listOf(k1, k2)).assert().isEmpty()
            coVerify(exactly = 3) { snapshots.state("o-1") }
            coVerify(exactly = 1) { snapshots.state("o-2") }
        }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `another tenant's state is not cached for the tenant asked for, whose entry stays its own`(
        batch: Boolean,
    ): Unit = runBlocking {
        val ours = StateKey("t", "o-1")
        val theirs = StateKey("other", "o-1")
        // The owner answers the state of `other`, whichever tenant asks.
        every { snapshots.list(any()) } answers { flowOf(stateOf("o-1", 7, "theirs", tenantId = "other")) }
        coEvery { snapshots.state("o-1") } returns stateOf("o-1", 7, "theirs", tenantId = "other")
        val cache = cacheWith { ReadFreshness.CURRENT }
        suspend fun read(key: StateKey): OrderView? = if (batch) cache.getAll(listOf(key))[key] else cache.get(key)

        read(ours).assert().isNull()
        read(theirs).assert().isEqualTo(OrderView("theirs"))
        coVerify(exactly = if (batch) 1 else 2) { snapshots.state("o-1") }

        // Version 7 of the other tenant bars no older version of this one, and neither tenant's writes touch the other.
        writer.write(ours, OrderView("ours"), 1).assert().isTrue()
        read(ours).assert().isEqualTo(OrderView("ours"))
        read(theirs).assert().isEqualTo(OrderView("theirs"))
        writer.delete(theirs, 8).assert().isTrue()
        read(theirs).assert().isNull()
        read(ours).assert().isEqualTo(OrderView("ours"))
    }

    @ParameterizedTest
    @CsvSource("wow.query.busy, 429", "wow.unavailable, 503")
    fun `an owner with no room or a server error is unavailable though it advises no retry`(
        code: String,
        status: Int,
    ): Unit = runBlocking {
        val keys = listOf(StateKey("t", "o-1"), StateKey("t", "o-2"))
        val problem = WowProblemException(code, status, RetryAdvice.NONE, null, "Not now.")
        every { snapshots.list(any()) } throws problem
        coEvery { snapshots.state(any<String>()) } throws problem

        val loader = StateViewLoader(ORDER) { observedQueryApiOf(snapshots) }
        val cache = cacheWith { ReadFreshness.CURRENT }
        unavailable { loader.loadAll(keys) }.keys.assert().isEqualTo(keys)
        unavailable { cache.getAll(keys) }.keys.assert().isEqualTo(keys)
        coVerify(exactly = 0) { snapshots.state(any<String>()) }

        val single = unavailable { cache.get(keys.first()) }
        single.key.assert().isEqualTo(keys.first())
        single.cause.assert().isSameAs(problem)

        // The committed reads of a batch are held to the same rule.
        every { snapshots.list(any()) } returns flowOf()
        unavailable { loader.loadAll(keys) }.keys.assert().isEqualTo(keys)
    }

    @ParameterizedTest
    @ValueSource(strings = ["503", "refused"])
    fun `a batch whose missed key cannot be read names the cached key too`(mode: String): Unit = runBlocking {
        val hit = StateKey("t", "o-1")
        val miss = StateKey("t", "o-2")
        val error = if (mode == "503") {
            WowProblemException("wow.unavailable", 503, RetryAdvice.SAME_REQUEST, null, "Down.")
        } else {
            ConnectException("Connection refused")
        }
        writer.write(hit, OrderView("cached"), 1).assert().isTrue()
        every { snapshots.list(any()) } throws error
        coEvery { snapshots.state(any<String>()) } throws error

        val failure = unavailable { cacheWith { ReadFreshness.CURRENT }.getAll(listOf(hit, miss)) }
        failure.keys.assert().containsExactly(hit, miss)
        failure.key.assert().isNull()
        (failure.cause as StateViewUnavailableException).key.assert().isEqualTo(miss)
        generateSequence(failure.cause) { it.cause }.any { it === error }.assert().isTrue()
    }

    @Test
    fun `a batch of several tenants names every key when one tenant has no route`(): Unit = runBlocking {
        val routed = StateKey("t1", "o-1")
        val unrouted = StateKey("t2", "o-2")
        every { snapshots.list(any()) } returns flowOf(stateOf("o-1", 1, "routed", tenantId = "t1"))
        val noRoute = IllegalArgumentException("No aggregate of this node has a state of shop.order.")
        val served = observedQueryApiOf(snapshots).tenant("t1")
        val unserved = queriesOf { throw noRoute }
        val api = mockk<TenantQueryApi> {
            every { tenant("t1") } returns served
            every { tenant("t2") } returns unserved
        }

        val keys = listOf(routed, unrouted)
        unavailable { StateViewLoader(ORDER) { api }.loadAll(keys) }.keys.assert().isEqualTo(keys)
        val failure = unavailable {
            StateViewCaches(CoCacheFactory(reader)) { api }.of<OrderView>().getAll(keys)
        }
        failure.keys.assert().containsExactlyInAnyOrder(routed, unrouted)
        failure.key.assert().isNull()
        generateSequence(failure.cause) { it.cause }.any { it === noRoute }.assert().isTrue()
    }

    @Test
    fun `a current list refused after its first row is discarded for committed state of every key`(): Unit =
        runBlocking {
            val k1 = StateKey("t", "o-1")
            val k2 = StateKey("t", "o-2")
            val refused = WowProblemException("wow.query.invalid", 400, RetryAdvice.NONE, null, "Bad stream.")
            val api = brokenListApiOf(snapshots, stateOf("o-1", 1, "partial-1"), refused)
            coEvery { snapshots.state("o-1") } returns stateOf("o-1", 2, "committed-1")
            coEvery { snapshots.state("o-2") } returns stateOf("o-2", 3, "committed-2")

            StateViewCaches(CoCacheFactory(reader)) { api }.of<OrderView>().getAll(listOf(k1, k2)).assert().isEqualTo(
                mapOf(k1 to OrderView("committed-1"), k2 to OrderView("committed-2")),
            )
            coVerify(exactly = 1) { snapshots.state("o-1") }
            coVerify(exactly = 1) { snapshots.state("o-2") }
        }

    @Test
    fun `a current list whose owner fails after its first row is unavailable without per-key reads`(): Unit =
        runBlocking {
            val keys = listOf(StateKey("t", "o-1"), StateKey("t", "o-2"))
            val down = WowProblemException("wow.unavailable", 503, RetryAdvice.SAME_REQUEST, null, "Down.")
            val api = brokenListApiOf(snapshots, stateOf("o-1", 1, "partial-1"), down)

            val failure = unavailable { StateViewLoader(ORDER) { api }.loadAll(keys) }
            failure.keys.assert().isEqualTo(keys)
            failure.cause.assert().isSameAs(down)
            coVerify(exactly = 0) { snapshots.state(any<String>()) }
        }

    @Test
    fun `a batch of no keys reads nothing of the owner`(): Unit = runBlocking {
        val asked = AtomicInteger()
        val loader = StateViewLoader(ORDER) {
            asked.incrementAndGet()
            observedQueryApiOf(snapshots)
        }
        loader.loadAll(emptyList()).assert().isEmpty()
        asked.get().assert().isZero()
    }

    @Test
    fun `a single read whose owner store is unavailable or busy is unavailable`(): Unit = runBlocking {
        val key = StateKey("t", "o-1")
        val cache = cacheWith { ReadFreshness.CURRENT }
        for (store in listOf(StorageUnavailableException("Store down."), StorageBusyException("Pool full."))) {
            coEvery { snapshots.state("o-1") } throws store
            val failure = unavailable { cache.get(key) }
            failure.key.assert().isEqualTo(key)
            failure.cause.assert().isSameAs(store)
        }
    }

    @Test
    fun `a non-current batch whose committed fallback hits an unavailable store names every key`(): Unit = runBlocking {
        val hit = StateKey("t", "o-1")
        val miss = StateKey("t", "o-2")
        val store = StorageUnavailableException("Primary store down.")
        writer.write(hit, OrderView("cached"), 1).assert().isTrue()
        every { snapshots.list(any()) } returns flowOf(stateOf("o-2", 1, "stale-2"))
        coEvery { snapshots.state("o-2") } throws store

        val failure = unavailable { cacheWith { ReadFreshness.BEHIND }.getAll(listOf(hit, miss)) }
        failure.keys.assert().containsExactly(hit, miss)
        failure.key.assert().isNull()
        generateSequence(failure.cause) { it.cause }.any { it === store }.assert().isTrue()
    }

    /** What the owner answers in place of an order of the tenant `t`: the snapshot of an aggregate no key asks for. */
    enum class Foreign {
        TENANT,
        TYPE,
        ;

        fun rowOf(id: String): Snapshot<ObjectNode> = when (this) {
            TENANT -> stateOf(id, 7, "foreign", tenantId = "other")
            TYPE -> rawStateOf(id, 7, """{"item":"foreign"}""", type = CUSTOMER)
        }
    }

    private suspend fun unavailable(read: suspend () -> Any?): StateViewUnavailableException =
        runCatching { read() }.exceptionOrNull() as StateViewUnavailableException
}

/** One tenant's queries of [ORDER], whose snapshots are [rows]; [observed] takes the listener of a read. */
internal fun queriesOf(
    observed: (FreshnessListener) -> Unit = {},
    rows: () -> TenantSnapshotQueries<ObjectNode>,
): SubscriptionQueries = mockk {
    fun observedBy(listener: FreshnessListener): SubscriptionQueries = this@mockk.also { observed(listener) }
    every { snapshots(ORDER) } answers { rows() }
    every { observing(any()) } answers { observedBy(firstArg()) }
    every { (this@mockk as Queries).observing(any()) } answers { observedBy(firstArg()) }
}

/** Queries whose list reports [ReadFreshness.CURRENT], answers [row], and only then fails with [failure]. */
private fun brokenListApiOf(
    snapshots: TenantSnapshotQueries<ObjectNode>,
    row: Snapshot<ObjectNode>,
    failure: WowProblemException,
): TenantQueryApi {
    val listeners = mutableListOf<FreshnessListener>()
    every { snapshots.list(any()) } returns flow {
        listeners.forEach { it.read(ReadFreshness.CURRENT) }
        emit(row)
        throw failure
    }
    val queries = queriesOf({ listeners += it }) { snapshots }
    return mockk { every { tenant(any()) } returns queries }
}
