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

package me.ahoo.wow.kernel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.Observer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

/** Settlement helpers in [Appends] rethrow [CancellationException] instead of converting it to Conflict/Unknown (#8337). */
class AppendsCancellationTest {
    private val ref = AggregateType("example", "cart").ref("tenant", "cart-1")
    private val stream = EventStreamRecord(
        ref = ref,
        version = 1,
        commandId = "cmd-1",
        requestId = "req-1",
        commandType = "example.cart.Open",
        commitTime = 1L,
        events = listOf(EventRecord("example.cart.Opened", 1, "{}")),
        scope = Scope.NONE,
    )

    private fun cancellingLog(cancel: CancellationException): EventLog = object : EventLog by InMemoryEventLog() {
        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): EventStreamRecord? = throw cancel

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = flow {
            throw cancel
        }

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = throw cancel
    }

    @Test
    fun `settleConflict, settleUnknown, and committedAt rethrow CancellationException`() = runTest {
        val cancel = CancellationException("cancelled lookup")
        val appends = Appends(cancellingLog(cancel), Observer.NONE)

        assertThrows<CancellationException> {
            appends.settled(stream, AppendOutcome.Conflict(1))
        }.assert().isSameAs(cancel)

        assertThrows<CancellationException> {
            appends.settled(stream, AppendOutcome.Unknown(IOException("timeout")))
        }.assert().isSameAs(cancel)

        assertThrows<CancellationException> {
            appends.settled(stream, AppendOutcome.AlreadyCommitted(stream))
        }.assert().isSameAs(cancel)
    }
}
