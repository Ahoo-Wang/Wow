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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.tck.log.EventLogSpec
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The simulation's log held to the event log's contract: each node's [SimLog] over one [SimStore] per context, so the
 * cases of several writers run with as many nodes as they ask for. Without a scheduler its seams do nothing, so this
 * holds what the log does, not how a run times it.
 */
class SimLogSpecTest : EventLogSpec() {
    private val stores = ConcurrentHashMap<String, SimStore>()
    private val nodes = AtomicInteger()

    private fun storeOf(context: String, partitions: Int): SimStore =
        stores.computeIfAbsent(context) { SimStore(partitions, context) }

    override fun createLog(context: String, partitions: Int): EventLog =
        SimLog(storeOf(context, partitions), nodes.incrementAndGet())

    override fun createSnapshots(context: String): SnapshotStore = InMemorySnapshotStore()

    @Test
    fun `a void through a node's log reaches its store, whose appends then meet it`(): Unit = runBlocking {
        val log = createLog("sim_void", 1)
        val ref = AggregateType("sim_void", "account").ref("t", "a")
        log.voidRequest(ref, "r-1", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        createLog("sim_void", 1).findByRequestId(ref, "r-1").assert().isEqualTo(RequestLookup.Voided.of(null))
    }

    /** Every log of a context writes its one store, as each node writes a shared database. */
    override val opensOneStorePerContext: Boolean = true

    override val requestKeySpansType: Boolean = true

    /** Held before its write: its sequence is taken by the write itself, so the hold leaves nothing open. */
    override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog =
        SimLog(storeOf(context, partitions), nodes.incrementAndGet(), hold = hold)

    /** It keeps the records as they are: every stream is stored. */
    override fun refused(stream: EventStreamRecord): EventStreamRecord? = null

    /** Every aggregate type of its context is written to memory: none is refused. */
    override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog? = null

    /** Its appends read nothing from a store after they write. */
    override fun failingReadAfterWrite(context: String, partitions: Int): EventLog? = null

    /** Its answers are lost by a simulation, at random, not by a hook. */
    override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog? = null

    /** Its writes fail in a simulation, at random and each whole, not by a hook: there is no connection to cut. */
    override fun disconnectingWrite(context: String, partitions: Int, disconnected: () -> Unit): EventLog? = null

    /** A [SimStore] takes no committed entry back: a simulation loses answers, never what committed. */
    override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean = false
}
