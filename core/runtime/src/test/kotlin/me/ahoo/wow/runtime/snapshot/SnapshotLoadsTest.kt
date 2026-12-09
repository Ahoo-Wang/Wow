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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The loads of a snapshot subscription's entries without a view ([SnapshotLoads], #8687): read together with one
 * [SnapshotStore.loadAll], a ref once a batch, at most a batch of refs a call and at most the in-flight count of calls,
 * a failed call retried key by key.
 */
class SnapshotLoadsTest {
    private val type = AggregateType("shop", "counter")

    private fun ref(id: String) = type.ref("t", id)

    private fun snapshot(id: String) =
        SnapshotRecord(ref(id), 1, "f", """{"id":"$id"}""", firstEventTime = 0, lastEventTime = 0)

    private suspend fun stored(vararg ids: String): InMemorySnapshotStore =
        InMemorySnapshotStore().also { store -> ids.forEach { store.save(snapshot(it)) } }

    @Test
    fun `the loads waiting while a call runs should be read together with the next call`(): Unit = runBlocking {
        val store = HeldStore(stored("a", "b", "c", "d"))
        val loads = SnapshotLoads(store, maxBatch = 8, inFlight = 1)
        val first = async(Dispatchers.Default) { loads.load(ref("a")) }
        eventually { store.inFlight.get() == 1 }
        val rest = listOf("b", "c", "d").map { id -> async(Dispatchers.Default) { loads.load(ref(id)) } }
        eventually { loads.waiting == 3 }
        store.first.complete(Unit)
        store.rest.complete(Unit)
        first.await()!!.ref.assert().isEqualTo(ref("a"))
        rest.awaitAll().map { it!!.ref.id }.assert().containsExactly("b", "c", "d")
        store.calls.map { it.size }.assert().containsExactly(1, 3)
    }

    @Test
    fun `a ref asked twice in a batch should be read once, both loads ending with it`(): Unit = runBlocking {
        val store = HeldStore(stored("a", "b"))
        val loads = SnapshotLoads(store, maxBatch = 8, inFlight = 1)
        val first = async(Dispatchers.Default) { loads.load(ref("b")) }
        eventually { store.inFlight.get() == 1 }
        val twice = List(2) { async(Dispatchers.Default) { loads.load(ref("a")) } }
        eventually { loads.waiting == 2 }
        store.first.complete(Unit)
        store.rest.complete(Unit)
        first.await()
        twice.awaitAll().map { it!!.ref }.assert().containsExactly(ref("a"), ref("a"))
        store.calls.last().assert().containsExactly(ref("a"))
    }

    @Test
    fun `no more calls than the in-flight count should run at once, nor more refs than a batch`(): Unit = runBlocking {
        val ids = List(20) { "s$it" }
        val store = HeldStore(stored(*ids.toTypedArray()))
        val loads = SnapshotLoads(store, maxBatch = 3, inFlight = 2)
        val all = ids.map { id -> async(Dispatchers.Default) { loads.load(ref(id)) } }
        eventually { store.inFlight.get() == 2 && loads.waiting + store.calls.sumOf { it.size } == ids.size }
        store.first.complete(Unit)
        store.rest.complete(Unit)
        all.awaitAll().map { it!!.ref.id }.assert().containsExactlyElementsOf(ids)
        store.most.get().assert().isEqualTo(2)
        store.calls.maxOf { it.size }.assert().isEqualTo(3)
        store.calls.sumOf { it.size }.assert().isEqualTo(ids.size)
    }

    @Test
    fun `a ref the store holds no snapshot of should load as none`(): Unit = runBlocking {
        SnapshotLoads(stored("a"), maxBatch = 8, inFlight = 2).load(ref("absent")).assert().isNull()
    }

    @Test
    fun `a call that fails should be retried key by key, so a failure lands on its own key`(): Unit = runBlocking {
        val bad = IllegalStateException("bad document")
        val base = stored("a", "b", "c")
        val store = object : SnapshotStore by base {
            override suspend fun loadAll(refs: Collection<AggregateRef>) = throw IllegalStateException("one bad")

            override suspend fun load(ref: AggregateRef): SnapshotRecord? =
                if (ref.id == "b") throw bad else snapshot(ref.id)
        }
        val gate = HeldStore(store)
        val loads = SnapshotLoads(gate, maxBatch = 8, inFlight = 1)
        val first = async(Dispatchers.Default) { runCatching { loads.load(ref("a")) } }
        eventually { gate.inFlight.get() == 1 }
        val rest = listOf("b", "c").map { id -> async(Dispatchers.Default) { runCatching { loads.load(ref(id)) } } }
        eventually { loads.waiting == 2 }
        gate.release()
        first.await().getOrNull()!!.ref.assert().isEqualTo(ref("a"))
        val (b, c) = rest.awaitAll()
        b.exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java).hasMessage(bad.message)
        c.getOrNull()!!.ref.assert().isEqualTo(ref("c"))
    }

    @Test
    fun `a store failing every key alone should be tried for three keys, the rest of the batch failing untried`(): Unit =
        runBlocking {
            val alone = AtomicInteger()
            val base = stored(*List(10) { "s$it" }.toTypedArray())
            val failing = object : SnapshotStore by base {
                override suspend fun loadAll(refs: Collection<AggregateRef>) = throw IllegalStateException("store slow")

                override suspend fun load(ref: AggregateRef): SnapshotRecord? {
                    alone.incrementAndGet()
                    throw IllegalStateException("store slow")
                }
            }
            val gate = HeldStore(failing)
            val loads = SnapshotLoads(gate, maxBatch = 16, inFlight = 1)
            val first = async(Dispatchers.Default) { runCatching { loads.load(ref("s0")) } }
            eventually { gate.inFlight.get() == 1 }
            val rest = (1 until 10).map { async(Dispatchers.Default) { runCatching { loads.load(ref("s$it")) } } }
            eventually { loads.waiting == 9 }
            gate.release()
            (listOf(first.await()) + rest.awaitAll()).all { it.isFailure }.assert().isTrue()
            // One alone for the first batch's single key, three for the batch of nine: the rest fail untried.
            alone.get().assert().isEqualTo(1 + SnapshotLoads.FAILED_IN_A_ROW)
        }

    @Test
    fun `a store unavailable should fail every load of the call at once, none retried`(): Unit = runBlocking {
        val unavailable = StorageUnavailableException("down")
        val alone = AtomicInteger()
        val store = object : SnapshotStore by InMemorySnapshotStore() {
            override suspend fun loadAll(refs: Collection<AggregateRef>) = throw unavailable

            override suspend fun load(ref: AggregateRef): SnapshotRecord? = null.also { alone.incrementAndGet() }
        }
        runCatching { SnapshotLoads(store, maxBatch = 8, inFlight = 2).load(ref("a")) }.exceptionOrNull()
            .assert().isInstanceOf(StorageUnavailableException::class.java).hasMessage(unavailable.message)
        alone.get().assert().isZero()
    }

    @Test
    fun `a cancellation the store met should fail the loads, never cancel the waiting lanes`(): Unit = runBlocking {
        val store = object : SnapshotStore by InMemorySnapshotStore() {
            override suspend fun loadAll(refs: Collection<AggregateRef>) = throw CancellationException("the driver's")

            override suspend fun load(ref: AggregateRef): SnapshotRecord? = throw CancellationException("the driver's")
        }
        val outcome = async(Dispatchers.Default) { runCatching { SnapshotLoads(store, 8, 1).load(ref("a")) } }.await()
        // A CancellationException is an IllegalStateException too: the failure is exactly the store's, not one.
        outcome.exceptionOrNull().assert().isExactlyInstanceOf(IllegalStateException::class.java)
            .hasRootCauseInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `each call should count its loads and itself once the counts are read`(): Unit = runBlocking {
        val counts = SnapshotWriteCounts()
        val store = HeldStore(stored("a", "b", "c"))
        val loads = SnapshotLoads(store, maxBatch = 8, inFlight = 1, counts = { counts })
        val first = async(Dispatchers.Default) { loads.load(ref("a")) }
        eventually { store.inFlight.get() == 1 }
        val rest = listOf("b", "c").map { id -> async(Dispatchers.Default) { loads.load(ref(id)) } }
        eventually { loads.waiting == 2 }
        store.release()
        first.await()
        rest.awaitAll()
        listOf(counts.loads, counts.loadCalls).assert().containsExactly(3L, 2L)
    }

    @Test
    fun `a load whose caller is cancelled while it waits should leave, the others read`(): Unit = runBlocking {
        val store = HeldStore(stored("a", "b", "c"))
        val loads = SnapshotLoads(store, maxBatch = 8, inFlight = 1)
        val first = async(Dispatchers.Default) { loads.load(ref("a")) }
        eventually { store.inFlight.get() == 1 }
        val gone = async(Dispatchers.Default) { loads.load(ref("b")) }
        val kept = async(Dispatchers.Default) { loads.load(ref("c")) }
        eventually { loads.waiting == 2 }
        gone.cancel()
        eventually { loads.waiting == 1 }
        store.release()
        first.await()
        kept.await()!!.ref.assert().isEqualTo(ref("c"))
        store.calls.last().assert().containsExactly(ref("c"))
    }

    /**
     * Holds its first call until [first] and every later one until [rest], recording each call's refs, the calls in
     * flight and the most at once.
     */
    private class HeldStore(private val delegate: SnapshotStore) : SnapshotStore by delegate {
        val first = CompletableDeferred<Unit>()
        val rest = CompletableDeferred<Unit>()
        val inFlight = AtomicInteger()
        val most = AtomicInteger()
        val calls = CopyOnWriteArrayList<List<AggregateRef>>()
        private val count = AtomicInteger()

        fun release() {
            first.complete(Unit)
            rest.complete(Unit)
        }

        override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> {
            val gate = if (count.getAndIncrement() == 0) first else rest
            calls += refs.toList()
            most.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            try {
                gate.await()
                return delegate.loadAll(refs)
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }
}
