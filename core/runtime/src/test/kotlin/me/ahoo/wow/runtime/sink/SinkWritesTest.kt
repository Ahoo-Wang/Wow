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

package me.ahoo.wow.runtime.sink

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.source.orderRecord
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/** The batched writes of a sink subscription (D413): a group commit of the runs of all its lanes. */
class SinkWritesTest {
    /**
     * Records each write it is given, by `id@version`; while [gate] is set, a write waits for it first. [failAll]
     * fails every write, [refusing] fails any write holding one of those records.
     */
    private class Recording : Sink {
        val writes = CopyOnWriteArrayList<List<String>>()

        @Volatile
        var gate: CompletableDeferred<Unit>? = null

        @Volatile
        var failAll: Throwable? = null

        @Volatile
        var refusing: Set<String> = emptySet()

        override suspend fun write(records: List<StateEventRecord>) {
            val names = records.map { "${it.ref.id}@${it.version}" }
            writes += names
            gate?.await()
            failAll?.let { throw it }
            names.firstOrNull { it in refusing }?.let { throw IllegalArgumentException(it) }
        }
    }

    private val sink = Recording()

    private fun run(id: String, vararg versions: Int) = versions.map { orderRecord(id, it) }

    @Test
    fun `a run with no write running is written at once, as one write`(): Unit = runBlocking {
        val writes = SinkWrites(sink, 8)
        val written = writes.write(run("a", 1, 2, 3))
        written.done.assert().isEqualTo(3)
        written.failure.assert().isNull()
        sink.writes.assert().containsExactly(listOf("a@1", "a@2", "a@3"))
        writes.write(emptyList()).done.assert().isEqualTo(0)
        sink.writes.size.assert().isEqualTo(1)
    }

    @Test
    fun `the runs arriving while a write runs are written together next, whole, at most a batch of records`(): Unit =
        runBlocking {
            val writes = SinkWrites(sink, 4)
            val gate = CompletableDeferred<Unit>().also { sink.gate = it }
            val first = async { writes.write(run("a", 1)) }
            eventually { sink.writes.size == 1 }
            val waiting = listOf(run("b", 1, 2), run("c", 1, 2), run("d", 1)).map { async { writes.write(it) } }
            eventually { writes.waiting == 3 }
            sink.gate = null
            gate.complete(Unit)
            (listOf(first) + waiting).awaitAll().map { it.done }.assert().containsExactly(1, 2, 2, 1)
            // b and c fill a batch of four; d waits for the next: a run is never split between batches.
            sink.writes.assert().containsExactly(listOf("a@1"), listOf("b@1", "b@2", "c@1", "c@2"), listOf("d@1"))
        }

    @Test
    fun `a run is not durable, and its write does not return, before the sink's write returned`(): Unit = runBlocking {
        val writes = SinkWrites(sink, 8)
        val gate = CompletableDeferred<Unit>().also { sink.gate = it }
        val written = async { writes.write(run("a", 1)) }
        eventually { sink.writes.size == 1 }
        written.isCompleted.assert().isFalse()
        gate.complete(Unit)
        written.await().done.assert().isEqualTo(1)
    }

    @Test
    fun `one refused record fails only its run, from that record`(): Unit = runBlocking {
        val writes = SinkWrites(sink, 8)
        sink.refusing = setOf("b@3")
        val gate = CompletableDeferred<Unit>().also { sink.gate = it }
        val first = async { writes.write(run("a", 1)) }
        eventually { sink.writes.size == 1 }
        val waiting = listOf(run("b", 2, 3, 4), run("c", 1)).map { async { writes.write(it) } }
        eventually { writes.waiting == 2 }
        sink.gate = null
        gate.complete(Unit)
        first.await().done.assert().isEqualTo(1)
        val (b, c) = waiting.awaitAll()
        // The batch failed: each run alone; b failed alone: record by record, so b@2 is written and b@3 fails.
        b.done.assert().isEqualTo(1)
        b.failure!!.message.assert().isEqualTo("b@3")
        c.done.assert().isEqualTo(1)
        c.failure.assert().isNull()
        sink.writes.drop(1).assert().containsExactly(
            listOf("b@2", "b@3", "b@4", "c@1"),
            listOf("b@2", "b@3", "b@4"),
            listOf("b@2"),
            listOf("b@3"),
            listOf("c@1"),
        )
    }

    @Test
    fun `a run of one record failing is its failure, written once`(): Unit = runBlocking {
        sink.refusing = setOf("a@1")
        val written = SinkWrites(sink, 8).write(run("a", 1))
        written.done.assert().isEqualTo(0)
        written.failure!!.message.assert().isEqualTo("a@1")
        sink.writes.size.assert().isEqualTo(1)
    }

    @Test
    fun `a batch failing for an unavailable sink fails every run of it, none written alone`(): Unit = runBlocking {
        val writes = SinkWrites(sink, 8)
        sink.failAll = StorageUnavailableException("down")
        val written = listOf(run("a", 1, 2), run("b", 1)).map { async { writes.write(it) } }.awaitAll()
        written.map { it.done }.assert().containsExactly(0, 0)
        written.forEach { it.failure.assert().isInstanceOf(StorageUnavailableException::class.java) }
        sink.writes.size.assert().isEqualTo(1)
    }

    @Test
    fun `a batch failing for an unavailable transport fails every run of it, none written alone`(): Unit = runBlocking {
        val writes = SinkWrites(sink, 8)
        sink.failAll = TransportUnavailableException("broker down")
        val written = listOf(run("a", 1, 2), run("b", 1)).map { async { writes.write(it) } }.awaitAll()
        written.map { it.done }.assert().containsExactly(0, 0)
        written.forEach { it.failure.assert().isInstanceOf(TransportUnavailableException::class.java) }
        sink.writes.size.assert().isEqualTo(1)
    }

    @Test
    fun `a single run failing with TransportUnavailableException during batch isolation stops immediately`(): Unit =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val batchingSink = object : Sink {
                var count = 0
                override suspend fun write(records: List<StateEventRecord>) {
                    count++
                    if (count == 1) {
                        gate.await()
                        return
                    }
                    require(count != 2) { "batch rejected" }
                    throw TransportUnavailableException("broker down")
                }
            }
            val w = SinkWrites(batchingSink, 8)
            val first = async { w.write(run("init", 1)) }
            eventually { batchingSink.count == 1 }
            val waiting = listOf(run("a", 1, 2), run("b", 1, 2)).map { async { w.write(it) } }
            eventually { w.waiting == 2 }
            gate.complete(Unit)
            first.await().done.assert().isEqualTo(1)
            val results = waiting.awaitAll()
            results.forEach {
                it.done.assert().isEqualTo(0)
                it.failure.assert().isInstanceOf(TransportUnavailableException::class.java)
            }
            // 1 init + 1 failed batch + 1 alone call (stops remaining runs immediately, no record-by-record fan-out).
            batchingSink.count.assert().isEqualTo(3)
        }

    @Test
    fun `a cancellation the sink met fails the runs, not the lanes waiting`(): Unit = runBlocking {
        sink.failAll = kotlinx.coroutines.CancellationException("the sink's own")
        val written = SinkWrites(sink, 8).write(run("a", 1))
        written.failure.assert().isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a batch holds at least one record`() {
        assertThrows<IllegalArgumentException> { SinkWrites(sink, 0) }
    }

    @Test
    fun `a waiting run cancelled leaves the queue, and is not written`(): Unit = runBlocking {
        val writes = SinkWrites(sink, 8)
        val gate = CompletableDeferred<Unit>().also { sink.gate = it }
        val first = async { writes.write(run("a", 1)) }
        eventually { sink.writes.size == 1 }
        val waiting = async { writes.write(run("b", 1)) }
        eventually { writes.waiting == 1 }
        waiting.cancelAndJoin()
        writes.waiting.assert().isEqualTo(0)
        sink.gate = null
        gate.complete(Unit)
        first.await().done.assert().isEqualTo(1)
        sink.writes.assert().containsExactly(listOf("a@1"))
    }

    @Test
    fun `a run written alone that meets an unavailable sink fails with it, not record by record`(): Unit =
        runBlocking {
            val writes = CopyOnWriteArrayList<List<String>>()
            val gate = CompletableDeferred<Unit>()
            val sink = Sink { records ->
                val names = records.map { "${it.ref.id}@${it.version}" }
                writes += names
                if (names == listOf("a@1")) gate.await()
                require(!(names.any { it.startsWith("b") } && names.any { it.startsWith("c") })) { "refused together" }
                if (names.all { it.startsWith("b") }) throw StorageUnavailableException("down")
            }
            val sinkWrites = SinkWrites(sink, 8)
            val first = async { sinkWrites.write(run("a", 1)) }
            eventually { writes.size == 1 }
            val together = listOf(run("b", 1, 2), run("c", 1)).map { async { sinkWrites.write(it) } }
            eventually { sinkWrites.waiting == 2 }
            gate.complete(Unit)
            first.await().done.assert().isEqualTo(1)
            val (b, c) = together.awaitAll()
            b.done.assert().isEqualTo(0)
            b.failure.assert().isInstanceOf(StorageUnavailableException::class.java)
            c.done.assert().isEqualTo(0)
            c.failure.assert().isInstanceOf(StorageUnavailableException::class.java)
            writes.assert().containsExactly(
                listOf("a@1"),
                listOf("b@1", "b@2", "c@1"),
                listOf("b@1", "b@2"),
            )
        }

    @Test
    fun `a fatal error fails every run of the batch, alone or together`(): Unit = runBlocking {
        sink.failAll = OutOfMemoryError("test")
        val writes = SinkWrites(sink, 8)
        val outcomes = listOf(run("a", 1), run("b", 1)).map { async { runCatching { writes.write(it) } } }.awaitAll()
        outcomes.forEach { result ->
            val failure = result.exceptionOrNull() ?: result.getOrThrow().also { it.done.assert().isEqualTo(0) }.failure
            failure.assert().isInstanceOf(OutOfMemoryError::class.java)
        }
        sink.writes.size.assert().isEqualTo(1)
    }

    @Test
    fun `a leader cancelled puts the runs it took back, and the next one writes them`(): Unit = runBlocking {
        val writes = SinkWrites(sink, 8)
        val gate = CompletableDeferred<Unit>().also { sink.gate = it }
        val leader = async { writes.write(run("a", 1)) }
        val waiting = async { writes.write(run("b", 1)) }
        eventually { sink.writes.size == 1 }
        sink.writes.single().assert().containsExactly("a@1", "b@1")
        sink.gate = null
        leader.cancel()
        waiting.await().done.assert().isEqualTo(1)
        sink.writes.last().assert().containsExactly("b@1")
        writes.waiting.assert().isEqualTo(0)
        gate.complete(Unit)
    }

    @Test
    fun `a leader cancelled while its batch is written run by run puts back only the runs not ended`(): Unit =
        runBlocking {
            // The three runs together fail; written alone, a's and b's succeed and c's waits for the gate.
            val gate = CompletableDeferred<Unit>()
            val writes = CopyOnWriteArrayList<List<String>>()
            val sink = Sink { records ->
                val names = records.map { "${it.ref.id}@${it.version}" }
                writes += names
                require(names.size != 3) { "refused together" }
                if (names == listOf("c@1") && !gate.isCompleted) gate.await()
            }
            val sinkWrites = SinkWrites(sink, 8)
            val leader = async { sinkWrites.write(run("a", 1)) }
            val b = async { sinkWrites.write(run("b", 1)) }
            val c = async { sinkWrites.write(run("c", 1)) }
            eventually { writes.lastOrNull() == listOf("c@1") }
            // Cancelled inside c's write alone, b's already ended: b is not the leader's own, and must not go back.
            leader.cancelAndJoin()
            b.await().done.assert().isEqualTo(1)
            gate.complete(Unit)
            withTimeout(5.seconds) { c.await() }.done.assert().isEqualTo(1)
            // b is not written again: the next leader writes c, and a write arriving afterwards is written too.
            writes.assert().containsExactly(
                listOf("a@1", "b@1", "c@1"),
                listOf("a@1"),
                listOf("b@1"),
                listOf("c@1"),
                listOf("c@1"),
            )
            withTimeout(5.seconds) { sinkWrites.write(run("d", 1)) }.done.assert().isEqualTo(1)
            writes.last().assert().containsExactly("d@1")
            sinkWrites.waiting.assert().isEqualTo(0)
        }

    @Test
    fun `a leader cancelled before its first batch leaves the queue, and the next run is written`(): Unit =
        runBlocking {
            val writes = SinkWrites(sink, 8)
            val leader = async(start = CoroutineStart.UNDISPATCHED) { writes.write(run("a", 1)) }
            writes.waiting.assert().isEqualTo(1)
            leader.cancelAndJoin()
            writes.waiting.assert().isEqualTo(0)
            withTimeout(5.seconds) { writes.write(run("b", 1)) }.done.assert().isEqualTo(1)
            sink.writes.assert().containsExactly(listOf("b@1"))
        }

    /** Holds each write call on its own gate so a test can inspect concurrent in-flight batches deterministically. */
    private class Held : Sink {
        class Call(val names: List<String>) {
            val gate = CompletableDeferred<Unit>()
        }

        val calls = CopyOnWriteArrayList<Call>()

        @Volatile
        private var open = false

        @Volatile
        var failMatching: ((List<String>) -> Throwable?)? = null

        override suspend fun write(records: List<StateEventRecord>) {
            val names = records.map { "${it.ref.id}@${it.version}" }
            val call = Call(names).also { calls += it }
            if (!open) call.gate.await()
            failMatching?.invoke(names)?.let { throw it }
        }

        fun release(index: Int) {
            calls[index].gate.complete(Unit)
        }

        fun releaseAll() {
            open = true
            calls.forEach { it.gate.complete(Unit) }
        }
    }

    @Test
    fun `multi-committer runs up to committers batches in parallel and scales up to catchUp when behind`(): Unit =
        runBlocking {
            val held = Held()
            val writes = SinkWrites(held, maxBatch = 4, committers = 4, catchUp = 8)
            // Start 4 concurrent batches (committers = 4), each of size 1 (not full, so limit stays 4).
            val initial = (1..4).map { i ->
                async { writes.write(run("a$i", 1)) }.also {
                    eventually { held.calls.size == i }
                }
            }
            // A 5th run waits because all 4 committers are busy and none took a full batch.
            val fifth = async { writes.write(run("wait", 1)) }
            eventually { writes.waiting == 1 }
            held.calls.size.assert().isEqualTo(4)

            // Queue enough runs so the next take is full (4 records) with more still waiting -> limit rises to 8.
            val backlog = (1..20).map { i -> async { writes.write(run("b$i", 1)) } }
            eventually { writes.waiting == 21 }
            // Releasing one slot triggers a full take of 4, which raises the limit from 4 to catchUp (8) and
            // cascades new leaders until 8 total writes are in flight (3 initial + 5 new = 8 in flight, 9 total calls).
            held.release(0)
            eventually { held.calls.size == 9 }
            // All 8 slots are now occupied; remaining runs wait until a slot frees.
            writes.waiting.assert().isEqualTo(1)

            // Release all in-flight writes and drain.
            held.releaseAll()
            (initial + fifth + backlog).awaitAll().forEach {
                it.done.assert().isEqualTo(1)
                it.failure.assert().isNull()
            }
            writes.waiting.assert().isEqualTo(0)
        }

    @Test
    fun `multi-committer retires back to committers after a take below retireBelow`(): Unit = runBlocking {
        val gates = CopyOnWriteArrayList<CompletableDeferred<Unit>>()
        val batches = CopyOnWriteArrayList<List<String>>()
        val hold = AtomicBoolean(true)
        val gatedSink = Sink { records ->
            val gate = CompletableDeferred<Unit>()
            gates += gate
            batches += records.map { "${it.ref.id}@${it.version}" }
            if (hold.get()) gate.await()
        }
        val writes = SinkWrites(gatedSink, maxBatch = 8, committers = 2, catchUp = 4)
        val first = async { writes.write(run("a", 1)) }
        eventually { batches.size == 1 }
        val second = async { writes.write(run("b", 1)) }
        eventually { batches.size == 2 }
        // Queue 10 runs -> releasing first takes full batch of 8 (limit rises to 4) and spawns another leader for the 2.
        val queued = (1..10).map { i -> async { writes.write(run("q$i", 1)) } }
        eventually { writes.waiting == 10 }
        gates[0].complete(Unit)
        eventually { batches.size == 4 }
        // Drain all 4 in flight.
        hold.set(false)
        gates.forEach { it.complete(Unit) }
        (listOf(first, second) + queued).awaitAll().forEach { it.failure.assert().isNull() }
        // A single-record take (size 1 < retireBelow = 2) retires limit back to committers = 2.
        writes.write(run("retire", 1)).done.assert().isEqualTo(1)

        // Re-enable gating: at most 2 concurrent writes run now, and the 3rd waits.
        val before = batches.size
        hold.set(true)
        val c1 = async { writes.write(run("c1", 1)) }
        eventually { batches.size == before + 1 }
        val c2 = async { writes.write(run("c2", 1)) }
        eventually { batches.size == before + 2 }
        val c3 = async { writes.write(run("c3", 1)) }
        eventually { writes.waiting == 1 }
        batches.size.assert().isEqualTo(before + 2)
        hold.set(false)
        gates.forEach { it.complete(Unit) }
        listOf(c1, c2, c3).awaitAll().forEach { it.done.assert().isEqualTo(1) }
    }

    @Test
    fun `multi-committer preserves strict per-aggregate order across concurrent lanes`(): Unit = runBlocking {
        val observed = CopyOnWriteArrayList<Pair<String, Int>>()
        val writes = SinkWrites(
            Sink { records ->
                records.forEach { observed += it.ref.id to it.version }
            },
            maxBatch = 16,
            committers = 4,
            catchUp = 8,
        )
        // 16 aggregate lanes, each submitting 10 sequential versions (awaiting write() before its next run).
        val lanes = (1..16).map { agg ->
            async {
                for (version in 1..10) {
                    val result = writes.write(run("agg-$agg", version))
                    result.done.assert().isEqualTo(1)
                    result.failure.assert().isNull()
                }
            }
        }
        lanes.awaitAll()
        for (agg in 1..16) {
            observed.filter { it.first == "agg-$agg" }.map { it.second }
                .assert().containsExactlyElementsOf((1..10).toList())
        }
    }

    @Test
    fun `multi-committer isolates failures and handles leader cancellation cleanly`(): Unit = runBlocking {
        val held = Held()
        val writes = SinkWrites(held, maxBatch = 8, committers = 4, catchUp = 8)
        // Batch 1 fails with TransportUnavailableException; batch 2 succeeds; batch 3 isolates a refused record.
        held.failMatching = { names ->
            when {
                names.any { it.startsWith("down@") } -> TransportUnavailableException("broker down")
                names.any { it == "bad@2" } -> IllegalArgumentException("bad@2")
                else -> null
            }
        }
        val down = async { writes.write(run("down", 1)) }
        eventually { held.calls.size == 1 }
        val ok = async { writes.write(run("ok", 1)) }
        eventually { held.calls.size == 2 }
        val bad = async { writes.write(run("bad", 1, 2, 3)) }
        eventually { held.calls.size == 3 }
        val cancellingLeader = async { writes.write(run("cancel-me", 1)) }
        eventually { held.calls.size == 4 }
        // Follower waits behind all 4 busy committers.
        val survivor = async { writes.write(run("survivor", 1)) }
        eventually { writes.waiting == 1 }

        // Release batch 0 (down), 1 (ok), 2 (bad); cancel leader 3 while in flight.
        held.releaseAll()
        cancellingLeader.cancelAndJoin()

        val downResult = down.await()
        downResult.done.assert().isEqualTo(0)
        downResult.failure.assert().isInstanceOf(TransportUnavailableException::class.java)

        val okResult = ok.await()
        okResult.done.assert().isEqualTo(1)
        okResult.failure.assert().isNull()

        val badResult = bad.await()
        badResult.done.assert().isEqualTo(1)
        badResult.failure!!.message.assert().isEqualTo("bad@2")

        val survivorResult = withTimeout(5.seconds) { survivor.await() }
        survivorResult.done.assert().isEqualTo(1)
        survivorResult.failure.assert().isNull()
        writes.waiting.assert().isEqualTo(0)
    }

    @Test
    fun `a batch failing with SinkRefusedException fails every run in one write without isolating runs or records`(): Unit =
        runBlocking {
            val writes = SinkWrites(sink, 8)
            sink.failAll = SinkRefusedException("tables are not the Sink's")
            val written = listOf(run("a", 1, 2), run("b", 1, 2)).map { async { writes.write(it) } }.awaitAll()
            written.map { it.done }.assert().containsExactly(0, 0)
            written.forEach { it.failure.assert().isInstanceOf(SinkRefusedException::class.java) }
            sink.writes.size.assert().isEqualTo(1)
        }

    @Test
    fun `a single run failing with SinkRefusedException during batch isolation stops immediately`(): Unit =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val batchingSink = object : Sink {
                var count = 0
                override suspend fun write(records: List<StateEventRecord>) {
                    count++
                    if (count == 1) {
                        gate.await()
                        return
                    }
                    require(count != 2) { "batch rejected" }
                    throw SinkRefusedException("schema drifted")
                }
            }
            val w = SinkWrites(batchingSink, 8)
            val first = async { w.write(run("init", 1)) }
            eventually { batchingSink.count == 1 }
            val waiting = listOf(run("a", 1, 2), run("b", 1, 2)).map { async { w.write(it) } }
            eventually { w.waiting == 2 }
            gate.complete(Unit)
            first.await().done.assert().isEqualTo(1)
            val results = waiting.awaitAll()
            results.forEach {
                it.done.assert().isEqualTo(0)
                it.failure.assert().isInstanceOf(SinkRefusedException::class.java)
            }
            // 1 init + 1 failed batch + 1 alone call (stops remaining runs immediately, no record-by-record fan-out).
            batchingSink.count.assert().isEqualTo(3)
        }

    @Test
    fun `SinkRefusedException remains recoverable in RuntimeFailures`() {
        RuntimeFailures.DEFAULT.classify(SinkRefusedException("table missing"), null)
            .assert().isEqualTo(FailureClass.RECOVERABLE)
    }

    @Test
    fun `a batch failing with SinkDestinationRemovedException fails every run in one write without isolating runs or records`(): Unit =
        runBlocking {
            val writes = SinkWrites(sink, 8)
            sink.failAll = SinkDestinationRemovedException("shop__order__state was removed")
            val written = listOf(run("a", 1, 2), run("b", 1, 2), run("c", 1, 2))
                .map { async { writes.write(it) } }
                .awaitAll()
            written.map { it.done }.assert().containsExactly(0, 0, 0)
            written.forEach { it.failure.assert().isInstanceOf(SinkDestinationRemovedException::class.java) }
            sink.writes.size.assert().isEqualTo(1)
            sink.writes.single().assert().containsExactly("a@1", "a@2", "b@1", "b@2", "c@1", "c@2")
        }

    @Test
    fun `a single run failing with SinkDestinationRemovedException during batch isolation stops immediately`(): Unit =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val batchingSink = object : Sink {
                var count = 0
                override suspend fun write(records: List<StateEventRecord>) {
                    count++
                    if (count == 1) {
                        gate.await()
                        return
                    }
                    require(count != 2) { "batch rejected" }
                    throw SinkDestinationRemovedException("shop__order__state was removed")
                }
            }
            val w = SinkWrites(batchingSink, 8)
            val first = async { w.write(run("init", 1)) }
            eventually { batchingSink.count == 1 }
            val waiting = listOf(run("a", 1, 2), run("b", 1, 2)).map { async { w.write(it) } }
            eventually { w.waiting == 2 }
            gate.complete(Unit)
            first.await().done.assert().isEqualTo(1)
            val results = waiting.awaitAll()
            results.forEach {
                it.done.assert().isEqualTo(0)
                it.failure.assert().isInstanceOf(SinkDestinationRemovedException::class.java)
            }
            // 1 init + 1 failed batch + 1 alone call (stops remaining runs immediately, no record-by-record fan-out).
            batchingSink.count.assert().isEqualTo(3)
        }

    @Test
    fun `SinkDestinationRemovedException is systemic in RuntimeFailures`() {
        RuntimeFailures.DEFAULT.classify(SinkDestinationRemovedException("table removed"), null)
            .assert().isEqualTo(FailureClass.SYSTEMIC)
    }

    @Test
    fun `paced sink refuses multiple committers and invalid committer counts are rejected`() {
        assertThrows<IllegalArgumentException> {
            SinkWrites(sink, maxBatch = 8, interval = 1.seconds, committers = 2)
        }
        assertThrows<IllegalArgumentException> {
            SinkWrites(sink, maxBatch = 8, interval = 1.seconds, committers = 1, catchUp = 2)
        }
        assertThrows<IllegalArgumentException> {
            SinkWrites(sink, maxBatch = 8, committers = 0)
        }
        assertThrows<IllegalArgumentException> {
            SinkWrites(sink, maxBatch = 8, committers = 4, catchUp = 2)
        }
    }

    @Test
    fun `wrapped or direct fatal errors in writeBatch, alone, or recordByRecord abort immediately even if cancelled`():
        Unit = runBlocking {
        // 1. Wrapped fatal in alone stops the batch loop without writing subsequent runs.
        val oomAlone = OutOfMemoryError("sink alone oom")
        val calls = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val aloneSink = me.ahoo.wow.spi.sink.Sink { records ->
            calls += records.map { "${it.ref.id}@${it.version}" }
            if (records.size > 1) throw IllegalStateException("split runs")
            if (records.single().ref.id == "a") throw IllegalStateException("wrapped", oomAlone)
        }
        val aloneWrites = SinkWrites(aloneSink, 8)
        val r1 = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            runCatching { aloneWrites.write(run("a", 1)) }
        }
        val r2 = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            runCatching { aloneWrites.write(run("b", 1)) }
        }
        listOf(r1.await(), r2.await()).forEach { res ->
            val failure = res.exceptionOrNull() ?: res.getOrThrow().failure
            failure.assert().isInstanceOf(OutOfMemoryError::class.java)
        }
        calls.assert().containsExactly(listOf("a@1", "b@1"), listOf("a@1"))

        // 2. Wrapped fatal in recordByRecord aborts immediately without writing the remaining records.
        val oomRecord = OutOfMemoryError("sink record oom")
        val recordCalls = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val recordSink = me.ahoo.wow.spi.sink.Sink { records ->
            recordCalls += records.map { "${it.ref.id}@${it.version}" }
            if (records.size > 1) throw IllegalStateException("split records")
            if (records.single().version == 1) throw IllegalStateException("wrapped", oomRecord)
        }
        val recordWrites = SinkWrites(recordSink, 8)
        runCatching { recordWrites.write(run("x", 1, 2)) }
            .exceptionOrNull().assert().isInstanceOf(OutOfMemoryError::class.java)
        recordCalls.assert().containsExactly(listOf("x@1", "x@2"), listOf("x@1"))

        // 3. Cancelled leader meeting OOM propagates OOM instead of CancellationException.
        val alreadyCancelled = SinkWrites(
            me.ahoo.wow.spi.sink.Sink {
                kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.cancel()
                throw OutOfMemoryError("oom while cancelled")
            },
            8,
        )
        val syncOutcome = kotlinx.coroutines.supervisorScope {
            val d = async { alreadyCancelled.write(run("e", 1)) }
            runCatching { d.await() }.exceptionOrNull()
        }
        syncOutcome.assert().isInstanceOf(OutOfMemoryError::class.java)
    }
}
