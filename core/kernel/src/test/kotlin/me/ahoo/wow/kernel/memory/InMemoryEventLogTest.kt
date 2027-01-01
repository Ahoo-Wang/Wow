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

package me.ahoo.wow.kernel.memory

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.tck.log.EventLogSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class InMemoryEventLogTest : EventLogSpec() {
    override fun createLog(context: String, partitions: Int): EventLog = InMemoryEventLog(partitions, context)

    override fun createSnapshots(context: String): SnapshotStore = InMemorySnapshotStore()

    /** Each log in memory is a store of its own, one node's: no other node appends to it. */
    override val opensOneStorePerContext: Boolean = false

    /** Its request index is keyed by type, tenant and request id. */
    override val requestKeySpansType: Boolean = true

    override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog? = null

    /** It keeps the records as they are: every stream is stored. */
    override fun refused(stream: EventStreamRecord): EventStreamRecord? = null

    /** Every aggregate type of its context is written to memory: none is refused. */
    override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog? = null

    /** Its appends read nothing from a store after they write. */
    override fun failingReadAfterWrite(context: String, partitions: Int): EventLog? = null

    /** It answers as it returns: there is no answer to lose. */
    override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog? = null

    /** It writes to memory over no connection: there is none to cut mid-write. */
    override fun disconnectingWrite(context: String, partitions: Int, disconnected: () -> Unit): EventLog? = null

    /** The log is its own store and takes no committed entry back: there is nothing below it to remove one from. */
    override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean = false

    @Test
    fun `a log of one context refuses to void a request of another's, which none of its appends could meet`() {
        val log = InMemoryEventLog(1, "shop")
        assertThrows<IllegalArgumentException> {
            runBlocking { log.voidRequest(AggregateType("bank", "account").ref("t", "a"), "r-1", null) }
        }.message.assert().contains("is not in context shop")
    }
}
