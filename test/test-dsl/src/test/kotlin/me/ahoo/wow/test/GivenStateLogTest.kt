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

package me.ahoo.wow.test

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A specification's log over a given state answers a request's void, and a tail, at the versions it reads back. */
class GivenStateLogTest {
    private val ref = AggregateType("shop", "cart").ref("t", "c-1")
    private val log = GivenStateLog(InMemoryEventLog(1), StoredForm(EventCodec())).apply { offset = 3 }

    private fun stream(version: Int, requestId: String) = EventStreamRecord(
        ref = ref,
        version = version,
        commandId = "command-$requestId",
        requestId = requestId,
        commandType = "shop.cart.Act",
        commitTime = 1L,
        events = listOf(EventRecord("shop.cart.Acted", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$requestId",
    )

    @Test
    fun `a void of a committed request answers its stream at the given state's version`(): Unit = runBlocking {
        log.append(stream(4, "r-4"), null).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        (log.voidRequest(ref, "r-4", null) as EventStreamRecord).version.assert().isEqualTo(4)
    }

    @Test
    fun `a void of a request not committed holds its key, and its append meets it`(): Unit = runBlocking {
        log.voidRequest(ref, "r-5", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        log.findByRequestId(ref, "r-5").assert().isEqualTo(RequestLookup.Voided.of(null))
        log.append(stream(4, "r-5"), null).assert().isEqualTo(AppendOutcome.Voided.of(null))
    }

    @Test
    fun `readTail gives the streams and the earlier requests at the given state's versions`(): Unit = runBlocking {
        listOf(4, 5).forEach { version ->
            log.append(stream(version, "r-$version"), null).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

        val tail = log.readTail(ref, 5, 2)
        tail.streams.map { it.version }.assert().isEqualTo(listOf(5))
        tail.earlier.assert().isEqualTo(listOf(CommittedRequest.of(4, "r-4", "shop.cart.Act")))

        // From the first version after the given state, or below it, nothing came before: as read gives them.
        (1..4).forEach { from ->
            val whole = log.readTail(ref, from, 2)
            whole.streams.map { it.version }.assert().isEqualTo(listOf(4, 5))
            whole.streams.assert().isEqualTo(log.read(ref, from).toList())
            whole.earlier.assert().isEmpty()
        }
        log.readTail(ref, 6, 1).let { past ->
            past.streams.assert().isEmpty()
            past.earlier.map { it.version }.assert().isEqualTo(listOf(5))
        }
    }

    @Test
    fun `readTail refuses a version below 1 and a negative number of earlier requests`() {
        assertThrows<IllegalArgumentException> { runBlocking { log.readTail(ref, 0, 2) } }
        assertThrows<IllegalArgumentException> { runBlocking { log.readTail(ref, 1, -1) } }
    }

    @Test
    fun `accessWalks stays null so shifted-version logs never expose delegate access walks`() {
        log.accessWalks.assert().isNull()
    }
}
