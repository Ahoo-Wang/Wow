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
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.tck.log.HooklessLogSpec
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.opentest4j.TestAbortedException
import java.lang.reflect.Proxy

/**
 * The kit's case of a write whose answer is lost: it passes a log that throws, or says the stream is committed or
 * unknown, and fails one that says anything a caller reads as "not written", or whose hook wrote or lost nothing.
 */
class LosingAnswerTest {
    /** A log that stores what it is given, when it [writes], and then answers as [answer] says, [lost] told first. */
    private class FakeLog(
        private val stored: MutableList<EventStreamRecord>,
        private val writes: Boolean = true,
        private val lost: () -> Unit = {},
        private val answer: (EventStreamRecord) -> AppendOutcome,
    ) : EventLog by unused {
        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            if (writes) stored += stream
            lost()
            return answer(stream)
        }

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
            streams.map { append(it.stream, it.transport) }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            stored.filter { it.ref == ref }.asFlow()
    }

    private fun case(writes: Boolean = true, loses: Boolean = true, answer: (EventStreamRecord) -> AppendOutcome) {
        val stored = ArrayList<EventStreamRecord>()
        val spec = object : HooklessLogSpec() {
            override fun createLog(context: String, partitions: Int): EventLog = FakeLog(stored) { error("Not used.") }

            override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog =
                FakeLog(stored, writes, if (loses) lost else ({}), answer)
        }
        spec.`a stream whose write lost its answer stands, and is never answered as not written`()
    }

    private val lost = IllegalStateException("The reply was lost.")

    @TestFactory
    fun `an answer that leaves the write open or says it is committed should pass`(): List<DynamicTest> =
        mapOf<String, (EventStreamRecord) -> AppendOutcome>(
            "Unknown" to { AppendOutcome.Unknown(lost) },
            "Committed" to { AppendOutcome.Committed(LogPosition(0, 1)) },
            "a throw" to { throw lost },
        ).map { (name, answer) -> dynamicTest(name) { case(answer = answer) } }

    @TestFactory
    fun `an answer a caller reads as not written should fail`(): List<DynamicTest> =
        mapOf<String, (EventStreamRecord) -> AppendOutcome>(
            "Unwritable" to { AppendOutcome.Unwritable(lost) },
            "Rejected" to { AppendOutcome.Rejected(lost) },
            "Conflict" to { AppendOutcome.Conflict(1) },
            "AlreadyCommitted" to { AppendOutcome.AlreadyCommitted(it) },
            "Voided" to { AppendOutcome.Voided.of(null) },
        ).map { (name, answer) ->
            dynamicTest(name) {
                assertThrows<AssertionError> { case(answer = answer) }.message.assert()
                    .contains("the outcome of a stream that stands")
            }
        }

    @Test
    fun `a hook whose write is not carried out should fail`() {
        assertThrows<Throwable> { case(writes = false) { AppendOutcome.Unknown(lost) } }
            .assert().isNotInstanceOf(TestAbortedException::class.java)
    }

    @Test
    fun `a hook that loses no answer should fail, though its write commits`() {
        assertThrows<AssertionError> { case(loses = false) { AppendOutcome.Committed(LogPosition(0, 1)) } }
            .message.assert().contains("lost the answer")
    }

    @Test
    fun `a backend without the hook should skip, naming it`() {
        val spec = object : HooklessLogSpec() {
            override fun createLog(context: String, partitions: Int): EventLog = error("Not used.")
        }
        assertThrows<TestAbortedException> {
            spec.`a stream whose write lost its answer stands, and is never answered as not written`()
        }.message.assert().contains("losingAnswer is null")
    }

    private companion object {
        /** A log whose every call fails: what the fake answers itself is all the case calls. */
        val unused: EventLog = EventLog::class.java.cast(
            Proxy.newProxyInstance(EventLog::class.java.classLoader, arrayOf(EventLog::class.java)) { _, method, _ ->
                throw UnsupportedOperationException("The fake log has no ${method.name}.")
            },
        )
    }
}
