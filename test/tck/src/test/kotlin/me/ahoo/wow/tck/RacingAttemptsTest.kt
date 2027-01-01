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

package me.ahoo.wow.tck

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.tck.log.EventLogSpec
import me.ahoo.wow.tck.log.HooklessLogSpec
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Proxy

/**
 * The kit's cases of attempts that race for one request: they pass a log whose duplicates name the append that
 * committed, and fail one whose duplicates name the attempt it refused, or neither, which a kernel would take for its
 * own commit or for another's.
 */
class RacingAttemptsTest {
    /** A log that commits the first stream of a request, and answers each later one with what [answer] makes of both. */
    private class FakeLog(
        private val answer: (winner: EventStreamRecord, refused: EventStreamRecord) -> EventStreamRecord,
    ) : EventLog by unused {
        private val committed = ArrayList<EventStreamRecord>()

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val winner = committed.firstOrNull { it.requestId == stream.requestId }
            if (winner != null) return AppendOutcome.AlreadyCommitted(answer(winner, stream))
            committed += stream
            return AppendOutcome.Committed(LogPosition(0, committed.size.toLong()))
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            committed.filter { it.ref == ref && it.version in fromVersion..toVersion }.asFlow()
    }

    private val cases = mapOf<String, EventLogSpec.() -> Unit>(
        "one version" to {
            `concurrent appends of one request at one version commit once, the others are duplicates`()
        },
        "several aggregates" to {
            `concurrent appends of one request to several aggregates of a partition commit once, the others are duplicates`()
        },
    )

    private fun (EventLogSpec.() -> Unit).against(
        answer: (winner: EventStreamRecord, refused: EventStreamRecord) -> EventStreamRecord,
    ) {
        val spec = object : HooklessLogSpec() {
            override fun createLog(context: String, partitions: Int): EventLog = FakeLog(answer)
        }
        this(spec)
    }

    @TestFactory
    fun `duplicates that name the append that committed should pass`(): List<DynamicTest> =
        cases.map { (name, case) -> dynamicTest(name) { case.against { winner, _ -> winner } } }

    @TestFactory
    fun `duplicates that name another append should fail`(): List<DynamicTest> = cases.flatMap { (name, case) ->
        listOf(
            dynamicTest("$name, the refused attempt's") {
                assertThrows<AssertionError> {
                    case.against { winner, refused -> winner.copyWith(appendId = refused.appendId) }
                }.message.assert().contains("the append that committed")
            },
            dynamicTest("$name, one no attempt names") {
                assertThrows<AssertionError> {
                    case.against { winner, _ -> winner.copyWith(appendId = "append-of-none") }
                }.message.assert().contains("the append that committed")
            },
        )
    }

    private companion object {
        /** A log whose every call fails: what the fake answers itself is all the cases call. */
        val unused: EventLog = EventLog::class.java.cast(
            Proxy.newProxyInstance(EventLog::class.java.classLoader, arrayOf(EventLog::class.java)) { _, method, _ ->
                throw UnsupportedOperationException("The fake log has no ${method.name}.")
            },
        )
    }
}
