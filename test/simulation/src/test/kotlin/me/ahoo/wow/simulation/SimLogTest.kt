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

package me.ahoo.wow.simulation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import java.io.IOException

/** What the simulation's log does beyond the event log's contract: the failures it is made to give, and how. */
class SimLogTest {
    private val ref = SimModel.TYPE.ref(SimRun.TENANT, "tank-0")

    private fun stream(version: Int, requestId: String) = EventStreamRecord(
        ref = ref,
        version = version,
        commandId = "c-$requestId",
        requestId = requestId,
        commandType = "sim.tank.Fill",
        commitTime = Sim.EPOCH,
        events = listOf(EventRecord("sim.tank.Filled", 1, """{"amount":1}""")),
        scope = Scope(),
    )

    /** What [append] gives on a log of [sim]: its outcome, or what it threw. */
    private fun appending(sim: Sim, append: suspend () -> AppendOutcome): Any? {
        var result: Any? = null
        CoroutineScope(sim.dispatcher("test")).launch {
            result = try {
                append()
            } catch (failure: IOException) {
                failure
            }
        }
        sim.scheduler.advanceUntilIdle()
        return result
    }

    @Test
    fun `a failure is injected when it, or one of its causes, is the store's`() {
        SimLog.injected(IOException("${SimLog.STORE_FAILED} append.after on node 0.")).assert().isTrue()
        SimLog.injected(IllegalStateException("wrapped", IOException("${SimLog.STORE_FAILED} read."))).assert().isTrue()
        SimLog.injected(IOException("Connection reset")).assert().isFalse()
        SimLog.injected(IllegalStateException("A defect")).assert().isFalse()
        SimLog.injected(IOException()).assert().isFalse()
    }

    @Test
    fun `a read of an aggregate is recorded as the store serves it, a read of a partition is not`() {
        val sim = Sim(Tape(intArrayOf()))
        val store = SimStore(1)
        runBlocking { store.log.append(stream(1, "r1")) }
        val log = SimLog(store, 3, sim, incarnation = 2)
        appending(sim) {
            log.head(0)
            log.readTail(ref, 1, 0)
            AppendOutcome.Unknown.of(IOException())
        }
        sim.history.all.assert().containsExactly(Read(0, 0, 3, "tank-0", "readTail", 2))
    }

    @Test
    fun `a single append calls its hold before it writes`() {
        val store = SimStore(1)
        var held = 0
        runBlocking { SimLog(store, 0, hold = { held++ }).append(stream(1, "r1")) }.assert()
            .isInstanceOf(AppendOutcome.Committed::class.java)
        held.assert().isEqualTo(1)
    }

    @Test
    fun `a failure before a write is answered unknown or unwritable, or thrown, as the run draws, and writes nothing`() {
        // No latency, no yield, the store fails (99), then the answer drawn.
        listOf(
            0 to AppendOutcome.Unknown::class.java,
            1 to AppendOutcome.Unwritable::class.java,
            2 to IOException::class.java,
        ).forEach { (drawn, answer) ->
            appends.forEach { append ->
                val sim = Sim(Tape(intArrayOf(0, 0, 99, drawn)))
                val store = SimStore(1)
                val answered = appending(sim) { append(store, sim) }
                answered.assert().isInstanceOf(answer)
                failureOf(answered)?.message.assert().startsWith(SimLog.STORE_FAILED)
                runBlocking { store.log.head(0) }.assert().isNull()
            }
        }
    }

    @Test
    fun `a failure after a write is answered unknown or thrown, as the run draws, and the stream stands`() {
        // It passes the seam before (0, 0, 0), writes, and fails (99) at the one after, then the answer drawn.
        listOf(0 to AppendOutcome.Unknown::class.java, 1 to IOException::class.java).forEach { (drawn, answer) ->
            appends.forEach { append ->
                val sim = Sim(Tape(intArrayOf(0, 0, 0, 0, 0, 99, drawn)))
                val store = SimStore(1)
                val answered = appending(sim) { append(store, sim) }
                answered.assert().isInstanceOf(answer)
                failureOf(answered)?.message.assert().startsWith(SimLog.STORE_FAILED)
                runBlocking { store.log.head(0) }.assert().isEqualTo(1L)
                sim.history.all.filterIsInstance<Commit>().map { it.commandId }.assert().containsExactly("c-r1")
                sim.history.all.filterIsInstance<Acknowledged>().assert().isEmpty()
            }
        }
    }

    /** One stream, by `append` and by `appendAll`, through a log of a run over a store. */
    private val appends: List<suspend (SimStore, Sim) -> AppendOutcome> = listOf(
        { store, sim -> SimLog(store, 0, sim).append(stream(1, "r1")) },
        { store, sim -> SimLog(store, 0, sim).appendAll(listOf(Append.of(stream(1, "r1")))).single() },
    )

    /** The failure [answered] carries, or is. */
    private fun failureOf(answered: Any?): Throwable? = when (answered) {
        is AppendOutcome.Unknown -> answered.cause
        is AppendOutcome.Unwritable -> answered.cause
        else -> answered as? Throwable
    }

    @Test
    fun `a void is a write, which a failure before leaves unwritten and one after leaves written and unanswered`() {
        // No latency, no yield, the store fails (99) before the void.
        val before = Sim(Tape(intArrayOf(0, 0, 99)))
        val untouched = SimStore(1)
        voiding(before) { SimLog(untouched, 0, before).voidRequest(ref, "r1", null) }.assert()
            .isInstanceOf(IOException::class.java)
        runBlocking { untouched.log.findByRequestId(ref, "r1") }.assert().isNull()
        // It passes the seam before (0, 0, 0), writes, and fails (99) at the one after: the void stands unanswered.
        val after = Sim(Tape(intArrayOf(0, 0, 0, 0, 0, 99)))
        val store = SimStore(1)
        voiding(
            after
        ) { SimLog(store, 0, after).voidRequest(ref, "r1", null) }.assert().isInstanceOf(IOException::class.java)
        runBlocking { store.log.findByRequestId(ref, "r1") }.assert().isEqualTo(RequestLookup.Voided.of(null))
        runBlocking { SimLog(store, 0).voidRequest(ref, "r1", null) }.assert().isEqualTo(RequestLookup.Voided.of(null))
        after.history.all.filterIsInstance<Read>().assert().isEmpty()
    }

    /** What [void] gives on a log of [sim]: what holds the key, or what it threw. */
    private fun voiding(sim: Sim, void: suspend () -> RequestLookup): Any? {
        var result: Any? = null
        CoroutineScope(sim.dispatcher("test")).launch {
            result = try {
                void()
            } catch (failure: IOException) {
                failure
            }
        }
        sim.scheduler.advanceUntilIdle()
        return result
    }

    @Test
    fun `a log that checks the version first reports a taken version before a committed request`() {
        val store = SimStore(1)
        runBlocking { store.log.append(stream(1, "r1")) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
        runBlocking { SimLog(store, 0, versionFirst = true).append(stream(1, "r1")) }.assert()
            .isInstanceOf(AppendOutcome.Conflict::class.java)
        runBlocking { SimLog(store, 0).append(stream(1, "r1")) }.assert()
            .isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
        runBlocking { SimLog(store, 0, versionFirst = true).append(stream(2, "r2")) }.assert()
            .isInstanceOf(AppendOutcome.Committed::class.java)
    }
}
