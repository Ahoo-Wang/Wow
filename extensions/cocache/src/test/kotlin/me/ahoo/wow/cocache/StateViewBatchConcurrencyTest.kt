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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.cocache.core.CacheLayers
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.Layered
import me.ahoo.cocache.core.Locks
import me.ahoo.cocache.core.SourceLoadTimeoutException
import me.ahoo.cocache.core.VersionedCacheSpec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.policy.LoadPolicy
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.cocache.api.StateViewUnavailableException
import me.ahoo.wow.spi.read.TenantQueryApi
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.net.ConnectException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Concurrency, cancellation, load-timeout, and eviction-reload contract tests for [StateViewLoader.loadAll] and
 * [StateViewLoader.load].
 */
class StateViewBatchConcurrencyTest {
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

    @Test
    fun `a batch fallback bounds concurrent committed state reads deterministically`(): Unit = runBlocking {
        StateViewLoader.COMMITTED_READS.assert().isEqualTo(8)
        val bound = StateViewLoader.COMMITTED_READS
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val full = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            val id = firstArg<String>()
            val now = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(now, ::maxOf)
            if (now == bound) full.complete(Unit)
            try {
                release.await()
            } finally {
                inFlight.decrementAndGet()
            }
            stateOf(id, 1, "item-$id")
        }

        val api = observedQueryApiOf(snapshots) { ReadFreshness.BEHIND }
        val keys = (1..(bound * 6)).map { StateKey("t", "o-$it") }
        val load = async { StateViewLoader(ORDER) { api }.loadAll(keys) }
        withTimeout(10.seconds) { full.await() }
        maxInFlight.get().assert().isEqualTo(bound)
        release.complete(Unit)
        load.await().keys.assert().containsExactlyInAnyOrderElementsOf(keys)
        maxInFlight.get().assert().isEqualTo(bound)
    }

    @Test
    fun `batches of one cache that overlap share the bound on committed state reads`(): Unit = runBlocking {
        val bound = StateViewLoader.COMMITTED_READS
        val batches = listOf("a", "b").map { batch -> (1..(bound * 3)).map { StateKey("t", "$batch-$it") } }
        val listed = AtomicInteger()
        val bothListed = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } answers {
            if (listed.incrementAndGet() == batches.size) bothListed.complete(Unit)
            flowOf()
        }
        // The reads are answered in rounds of as many as the bound, so each round has that many in flight at once; the
        // first round waits for both batches to be listed, so neither is over before the other begins.
        val rounds = List(batches.size * 3) { CompletableDeferred<Unit>() }
        val started = AtomicInteger()
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            val id = firstArg<String>()
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            val before = started.getAndIncrement()
            val round = rounds[before / bound]
            if (before % bound == bound - 1) round.complete(Unit)
            try {
                bothListed.await()
                round.await()
            } finally {
                inFlight.decrementAndGet()
            }
            stateOf(id, 1, "item-$id")
        }

        val cache = cacheWith { ReadFreshness.BEHIND }
        val reads = batches.map { keys -> async(Dispatchers.Default) { cache.getAll(keys) } }
        withTimeout(10.seconds) { reads.awaitAll() }.map { it.keys }.assert().isEqualTo(batches.map { it.toSet() })
        started.get().assert().isEqualTo(batches.sumOf { it.size })
        maxInFlight.get().assert().isEqualTo(bound)
    }

    @Test
    fun `keys evicted while a batch loads them are read again within the same bound`(): Unit = runBlocking {
        val bound = StateViewLoader.COMMITTED_READS
        val keys = (1..(bound + 4)).map { StateKey("t", "o-$it") }
        val reads = ConcurrentHashMap<String, Int>()
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val batchInFlight = CompletableDeferred<Unit>()
        val reloadsInFlight = CompletableDeferred<Unit>()
        val releaseBatch = CompletableDeferred<Unit>()
        val releaseReloads = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            val id = firstArg<String>()
            val ofBatch = reads.merge(id, 1, Int::plus) == 1
            val now = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(now, ::maxOf)
            if (now == bound) (if (ofBatch) batchInFlight else reloadsInFlight).complete(Unit)
            try {
                (if (ofBatch) releaseBatch else releaseReloads).await()
            } finally {
                inFlight.decrementAndGet()
            }
            stateOf(id, 1, "item-$id")
        }
        // The batch asks for the queries twice, for its list and for its states; each key read again asks once.
        val asked = AtomicInteger()
        val allAsked = CompletableDeferred<Unit>()
        val api = observedQueryApiOf(snapshots) { ReadFreshness.BEHIND }
        val cache = StateViewCaches(CoCacheFactory(reader)) {
            if (asked.incrementAndGet() == 2 + keys.size) allAsked.complete(Unit)
            api
        }.of<OrderView>()

        val batch = async { cache.getAll(keys) }
        withTimeout(10.seconds) { batchInFlight.await() }
        // The other node evicts what this one is loading.
        keys.forEach { writer.evict(it) }
        // Undispatched, each of these has joined the loads in flight once it is started. It takes what they load for
        // older than the eviction, and reads its keys again one by one, each batch another key first.
        val overlapping = keys.indices.map { first ->
            async(start = CoroutineStart.UNDISPATCHED) { cache.getAll(keys.drop(first) + keys.take(first)) }
        }
        releaseBatch.complete(Unit)
        // Every key is being read again and none is answered yet: as many as the bound are in flight, the rest wait.
        withTimeout(10.seconds) { allAsked.await() }
        withTimeout(10.seconds) { reloadsInFlight.await() }
        releaseReloads.complete(Unit)

        val views = keys.associateWith { OrderView("item-${it.id}") }
        withTimeout(10.seconds) { (overlapping + batch).awaitAll() }.forEach { it.assert().isEqualTo(views) }
        reads.filterValues { it > 1 }.keys.assert().containsExactlyInAnyOrderElementsOf(keys.map { it.id })
        maxInFlight.get().assert().isEqualTo(bound)
    }

    @Test
    fun `a batch past the cache's load timeout is unavailable and reads no queued key`(): Unit = runBlocking {
        val bound = StateViewLoader.COMMITTED_READS
        val started = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            val id = firstArg<String>()
            started.incrementAndGet()
            release.await()
            stateOf(id, 1, "item-$id")
        }
        // The mocks' first calls may take longer than the timeout: a batch without one makes them.
        coEvery { snapshots.state(match<String> { it.startsWith("warm-") }) } returns null
        val api = observedQueryApiOf(snapshots) { ReadFreshness.BEHIND }
        StateViewLoader(ORDER) { api }.loadAll(listOf(StateKey("t", "warm-1"), StateKey("t", "warm-2")))

        val loading = CompletableDeferred<Job>()
        every { snapshots.list(any()) } returns flow<Snapshot<ObjectNode>> {
            loading.complete(currentCoroutineContext().job)
        }
        val timeout = object : CacheLayers {
            override fun <K : Any, V : Any> apply(
                spec: VersionedCacheSpec<K, V>,
                locks: Locks,
            ): Layered<VersionedCacheSpec<K, V>> = CacheLayers.NONE.apply(
                spec.toBuilder().policy { load = LoadPolicy(timeout = Duration.ofMillis(150)) }.build(),
                locks,
            )
        }
        val cache = StateViewCaches(CoCacheFactory(reader, timeout)) { api }.of<OrderView>()
        val keys = (1..(bound * 3)).map { StateKey("t", "o-$it") }
        unavailable { cache.getAll(keys) }.keys.assert().isEqualTo(keys)

        // The load may begin only after its caller gave up. Its own timeout ends it, and every read it started with it:
        // nothing has released them yet, and no one is left to go on after. How many it started is up to the machine.
        withTimeout(10.seconds) { loading.await().join() }
        release.complete(Unit)
        started.get().assert().isLessThanOrEqualTo(bound)
    }

    @Test
    fun `a batch past its own load timeout cancels its reads in flight and starts no queued one`(): Unit = runBlocking {
        val bound = StateViewLoader.COMMITTED_READS
        val started = AtomicInteger()
        val cancelled = AtomicInteger()
        val workers = ConcurrentHashMap.newKeySet<Job>()
        val allInFlight = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            val id = firstArg<String>()
            workers += currentCoroutineContext().job
            if (started.incrementAndGet() == bound) allInFlight.complete(Unit)
            try {
                release.await()
            } catch (ce: CancellationException) {
                cancelled.incrementAndGet()
                throw ce
            }
            stateOf(id, 1, "item-$id")
        }

        val api = observedQueryApiOf(snapshots) { ReadFreshness.BEHIND }
        val keys = (1..(bound * 3)).map { StateKey("t", "o-$it") }
        // On this one thread the timeout, however late it is, comes after the workers, which are queued before it: they
        // are all in flight when it ends them, on a slow machine too.
        val load = async {
            runCatching { StateViewLoader(ORDER, { Duration.ofMillis(400) }) { api }.loadAll(keys) }
        }
        withTimeout(10.seconds) { allInFlight.await() }
        val failure = withTimeout(10.seconds) { load.await() }.exceptionOrNull()
        failure.assert().isInstanceOf(SourceLoadTimeoutException::class.java)
        withTimeout(10.seconds) { workers.toList().joinAll() }
        release.complete(Unit)
        cancelled.get().assert().isEqualTo(bound)
        started.get().assert().isEqualTo(bound)
    }

    @Test
    fun `a committed fallback failure cancels in-flight siblings and skips queued keys`(): Unit = runBlocking {
        val bound = StateViewLoader.COMMITTED_READS
        val started = ConcurrentHashMap.newKeySet<String>()
        val cancelled = AtomicInteger()
        val allInFlight = CompletableDeferred<Unit>()
        val failOne = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            val id = firstArg<String>()
            started.add(id)
            if (started.size == bound) allInFlight.complete(Unit)
            if (id == "o-1") {
                failOne.await()
                throw ConnectException("Owner dropped")
            }
            try {
                CompletableDeferred<Unit>().await()
                error("unreachable")
            } catch (ce: CancellationException) {
                cancelled.incrementAndGet()
                throw ce
            }
        }

        val api = observedQueryApiOf(snapshots) { ReadFreshness.BEHIND }
        val keys = (1..(bound * 4)).map { StateKey("t", "o-$it") }
        val loader = async(Dispatchers.Default) {
            runCatching { StateViewLoader(ORDER) { api }.loadAll(keys) }.exceptionOrNull()
        }
        withTimeout(10.seconds) { allInFlight.await() }
        failOne.complete(Unit)
        val failure = withTimeout(10.seconds) { loader.await() } as StateViewUnavailableException
        failure.keys.assert().containsExactlyInAnyOrderElementsOf(keys)
        cancelled.get().assert().isEqualTo(bound - 1)
        started.size.assert().isEqualTo(bound)
    }

    @Test
    fun `cancelling the batch loader cancels every in-flight committed read`(): Unit = runBlocking {
        val bound = StateViewLoader.COMMITTED_READS
        val started = AtomicInteger()
        val cancelled = AtomicInteger()
        val allInFlight = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            if (started.incrementAndGet() == bound) allInFlight.complete(Unit)
            try {
                CompletableDeferred<Unit>().await()
                error("unreachable")
            } catch (ce: CancellationException) {
                cancelled.incrementAndGet()
                throw ce
            }
        }

        val api = observedQueryApiOf(snapshots) { ReadFreshness.BEHIND }
        val keys = (1..(bound * 3)).map { StateKey("t", "o-$it") }
        val job = launch(Dispatchers.Default) { StateViewLoader(ORDER) { api }.loadAll(keys) }
        withTimeout(10.seconds) { allInFlight.await() }
        job.cancel()
        withTimeout(10.seconds) { job.join() }
        cancelled.get().assert().isEqualTo(bound)
        started.get().assert().isEqualTo(bound)
    }

    @Test
    fun `an owner write wins over an in-flight batch fallback returning an older version`(): Unit = runBlocking {
        val key = StateKey("t", "o-1")
        val loading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state("o-1") } coAnswers {
            loading.complete(Unit)
            release.await()
            stateOf("o-1", 1, "stale")
        }

        val cache = cacheWith { ReadFreshness.BEHIND }
        val batch = async { cache.getAll(listOf(key)) }
        withTimeout(10.seconds) { loading.await() }
        writer.write(key, OrderView("fresh"), 5).assert().isTrue()
        release.complete(Unit)
        batch.await()

        cache.get(key).assert().isEqualTo(OrderView("fresh"))
        runtimeOn(backend).use { other ->
            StateViewCaches(CoCacheFactory(other)) { observedQueryApiOf(snapshots) }.of<OrderView>().get(key)
                .assert().isEqualTo(OrderView("fresh"))
        }
    }

    @Test
    fun `a committed read that cancels itself fails the batch and cancels in-flight siblings`(): Unit = runBlocking {
        val bound = StateViewLoader.COMMITTED_READS
        val started = ConcurrentHashMap.newKeySet<String>()
        val cancelled = AtomicInteger()
        val allInFlight = CompletableDeferred<Unit>()
        val cancelOne = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            val id = firstArg<String>()
            started.add(id)
            if (started.size == bound) allInFlight.complete(Unit)
            if (id == "o-1") {
                cancelOne.await()
                throw CancellationException("The owner's read gave up.")
            }
            try {
                CompletableDeferred<Unit>().await()
                error("unreachable")
            } catch (ce: CancellationException) {
                cancelled.incrementAndGet()
                throw ce
            }
        }

        val api = observedQueryApiOf(snapshots) { ReadFreshness.BEHIND }
        val keys = (1..(bound * 4)).map { StateKey("t", "o-$it") }
        val loader = async(Dispatchers.Default) {
            runCatching { StateViewLoader(ORDER) { api }.loadAll(keys) }
        }
        withTimeout(10.seconds) { allInFlight.await() }
        cancelOne.complete(Unit)
        val failure = withTimeout(10.seconds) { loader.await() }.exceptionOrNull()
        failure.assert().isInstanceOf(CancellationException::class.java)
        failure!!.message.assert().isEqualTo("The owner's read gave up.")
        cancelled.get().assert().isEqualTo(bound - 1)
        started.size.assert().isEqualTo(bound)
    }

    @Test
    fun `a committed read that cancels itself at once lets no sibling take a queued key`(): Unit = runBlocking {
        // One thread: the siblings are queued behind the read that gives up, and would drain every key left.
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            val id = firstArg<String>()
            if (id == "o-1") throw CancellationException("gave up")
            stateOf(id, 1, "item-$id")
        }

        val keys = (1..(StateViewLoader.COMMITTED_READS * 4)).map { StateKey("t", "o-$it") }
        val failure = runCatching {
            StateViewLoader(ORDER) { observedQueryApiOf(snapshots) }.loadAll(keys)
        }.exceptionOrNull()
        failure.assert().isInstanceOf(CancellationException::class.java)
        failure!!.message.assert().isEqualTo("gave up")
        coVerify(exactly = 1) { snapshots.state(any<String>()) }
    }

    @Test
    fun `a load past its own timeout while it waits for the bound never reads its key`(): Unit = runBlocking {
        val bound = StateViewLoader.COMMITTED_READS
        val started = AtomicInteger()
        val full = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            val id = firstArg<String>()
            if (started.incrementAndGet() == bound) full.complete(Unit)
            release.await()
            stateOf(id, 1, "item-$id")
        }

        val api = observedQueryApiOf(snapshots) { ReadFreshness.BEHIND }
        // Asked as each load starts: the batch has all the time it needs, the single load next to none.
        var timeout = LoadPolicy.DEFAULT_TIMEOUT
        val loader = StateViewLoader(ORDER, { timeout }) { api }
        val keys = (1..bound).map { StateKey("t", "o-$it") }
        val batch = async { loader.loadAll(keys) }
        withTimeout(10.seconds) { full.await() }
        timeout = Duration.ofMillis(50)
        val queued = StateKey("t", "o-${bound + 1}")
        val failure = withTimeout(10.seconds) { runCatching { loader.load(queued) } }.exceptionOrNull()
        failure.assert().isInstanceOf(SourceLoadTimeoutException::class.java)

        release.complete(Unit)
        withTimeout(10.seconds) { batch.await() }.keys.assert().containsExactlyInAnyOrderElementsOf(keys)
        coVerify(exactly = 0) { snapshots.state(queued.id) }
        started.get().assert().isEqualTo(bound)
    }

    @Test
    fun `a single load waits while a batch holds the whole bound and starts once one read ends`(): Unit = runBlocking {
        val bound = StateViewLoader.COMMITTED_READS
        val keys = (1..bound).map { StateKey("t", "o-$it") }
        val single = StateKey("t", "single")
        val releases = (keys + single).associate { it.id to CompletableDeferred<Unit>() }
        val started = ConcurrentHashMap.newKeySet<String>()
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val full = CompletableDeferred<Unit>()
        val singleStarted = CompletableDeferred<Unit>()
        every { snapshots.list(any()) } returns flowOf()
        coEvery { snapshots.state(any<String>()) } coAnswers {
            val id = firstArg<String>()
            started.add(id)
            val now = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(now, ::maxOf)
            if (id == single.id) singleStarted.complete(Unit) else if (now == bound) full.complete(Unit)
            try {
                releases.getValue(id).await()
            } finally {
                inFlight.decrementAndGet()
            }
            stateOf(id, 1, "item-$id")
        }

        val api = observedQueryApiOf(snapshots) { ReadFreshness.BEHIND }
        val loader = StateViewLoader(ORDER) { api }
        val batch = async { loader.loadAll(keys) }
        withTimeout(10.seconds) { full.await() }
        // Undispatched, the load has run as far as it can once it is started: to its wait for the bound.
        val load = async(start = CoroutineStart.UNDISPATCHED) { loader.load(single) }
        load.isActive.assert().isTrue()
        (single.id in started).assert().isFalse()

        releases.getValue(keys.first().id).complete(Unit)
        withTimeout(10.seconds) { singleStarted.await() }
        inFlight.get().assert().isEqualTo(bound)
        releases.values.forEach { it.complete(Unit) }
        withTimeout(10.seconds) { load.await() }!!.version.assert().isEqualTo(1L)
        withTimeout(10.seconds) { batch.await() }.keys.assert().containsExactlyInAnyOrderElementsOf(keys)
        maxInFlight.get().assert().isEqualTo(bound)
    }

    @Test
    fun `a batch cancelled as a current list answers its whole chunk lists no further chunk`(): Unit = runBlocking {
        val keys = (1..(StateViewLoader.MAX_BATCH + 1)).map { StateKey("t", "o-$it") }
        val current = queriesOf({ it.read(ReadFreshness.CURRENT) }) { snapshots }
        val api = mockk<TenantQueryApi> { every { tenant(any()) } returns current }
        val load = launch(start = CoroutineStart.LAZY) { StateViewLoader(ORDER) { api }.loadAll(keys) }
        every { snapshots.list(any()) } returns flow {
            keys.take(StateViewLoader.MAX_BATCH).forEach { emit(stateOf(it.id, 1, "listed-${it.id}")) }
            // After the last row, so the list itself ends as if nothing had happened.
            load.cancel()
        }

        withTimeout(10.seconds) { load.join() }
        load.isCancelled.assert().isTrue()
        coVerify(exactly = 1) { snapshots.list(any()) }
        coVerify(exactly = 0) { snapshots.state(any<String>()) }
    }

    private suspend fun unavailable(read: suspend () -> Any?): StateViewUnavailableException =
        runCatching { read() }.exceptionOrNull() as StateViewUnavailableException
}
