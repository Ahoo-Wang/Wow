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

package me.ahoo.wow.runtime.source

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.subscription.PassedOverMessage
import me.ahoo.wow.runtime.subscription.RetiredOnly
import me.ahoo.wow.runtime.subscription.UndecodableMessage
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The append a commit names ([me.ahoo.wow.spi.log.EventStreamRecord.appendId]) where a subscription reads another
 * context's topic: the publisher's own, never one given here. What stands for no commit names none, so no log takes it
 * for one.
 */
class PublishedAppendIdentityTest {
    private val position = LogPosition(0, 1)

    @Test
    fun `the stream of a published record names the append of its commit, with events or without`() {
        val record = orderRecord("o-1", 2)
        val read = EnvelopeCodec.stateEventOf(EnvelopeCodec.placed(record, 1).value)
        TopicEntries.streamOf(read).appendId.assert().isEqualTo(record.appendId)
        RetiredOnly.streamOf(read.copyWith(events = emptyList())).appendId.assert().isEqualTo(record.appendId)
    }

    @Test
    fun `the stream of a message that is no commit names no append, and a log refuses it`(): Unit = runBlocking {
        val log = InMemoryEventLog(1)
        listOf(
            UndecodableMessage.entryOf(order("o-1"), position, IllegalStateException("malformed")).stream,
            PassedOverMessage.entryOf(position, leaderEpoch = null).stream,
        ).forEach { stream ->
            stream.appendId.assert().isEmpty()
            assertThrows<IllegalArgumentException> { log.append(stream) }.message.assert().contains("appendId")
        }
    }
}
