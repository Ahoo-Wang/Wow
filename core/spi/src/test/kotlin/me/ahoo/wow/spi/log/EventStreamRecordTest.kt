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

package me.ahoo.wow.spi.log

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A stream record's own checks. */
class EventStreamRecordTest {
    private val ref = AggregateType("ctx", "agg").ref("tenant", "a")

    private fun stream(access: Map<String, Any?>?) = EventStreamRecord.of(
        ref,
        1,
        "command-1",
        "request-1",
        "ctx.agg.Act",
        0L,
        listOf(EventRecord.of("ctx.agg.Acted", 1, "{}")),
        Scope.NONE,
        access = access,
        appendId = "append-1",
    )

    @Test
    fun `an event's text and its stream's name the event and its revision, and nothing of its body`() {
        val event = EventRecord.of("wow.schedule.ScheduleSet", 1, """{"command":{"pin":"1234"}}""")
        val stream = EventStreamRecord.of(
            ref,
            1,
            "command-1",
            "request-1",
            "ctx.agg.Act",
            0L,
            listOf(event),
            Scope.NONE,
            appendId = "append-1",
        )

        listOf(event.toString(), stream.toString()).forEach {
            it.assert().contains("wow.schedule.ScheduleSet").doesNotContain("1234")
        }
    }

    @Test
    fun `a stamped stream's attributes hold the built-in owner and space, null when it has none`() {
        stream(null).access.assert().isNull()
        stream(mapOf("owner" to null, "space" to null)).access.assert().containsKeys("owner", "space")
        stream(mapOf("owner" to "alice", "space" to null, "region" to "east")).accessVersion.assert().isEqualTo(1)
        assertThrows<IllegalArgumentException> { stream(emptyMap()) }.message.assert().contains("owner and space")
        assertThrows<IllegalArgumentException> { stream(mapOf("owner" to "alice")) }
        assertThrows<IllegalArgumentException> { stream(mapOf("space" to "s1")) }
    }

    @Test
    fun `a reserved key's digest and the transport's content do not appear in text representations (#8125)`() {
        val scope = ReservationScope.of(ref.type, ref.tenantId, "email")
        val reserved = ReservationKey.of("email", scope.digestOf("alice.secret@example.com"))
        val released = ReservationKey.of("email", scope.digestOf("old.secret@example.com"), system = true)
        val hold = ReservationHold("h-1", ref, "r-1", version = 1, sourceAppendId = null)
        val row = ReservationRow.of(scope, ReservationRow.first(hold))
        val changes = KeyChanges.of(reserved = listOf(reserved), released = listOf(released), hold = hold.id)
        val changing = stream(null).copyWith(keyChanges = changes)
        val encoded = TransportCodec.encode(Transport.of(trace = mapOf("traceparent" to "00-secret-01")))
        val entry = LogEntry.of(LogPosition(0, 1L), changing, encoded)
        val entryNoTransport = LogEntry.of(LogPosition(0, 1L), stream(null), null)
        val append = Append.of(changing, encoded)
        val appendNoTransport = Append.of(stream(null), null)

        listOf(
            reserved.toString(),
            released.toString(),
            scope.toString(),
            row.toString(),
        ).forEach { text ->
            text.assert().doesNotContain(reserved.digest).doesNotContain(released.digest)
        }
        listOf(changes.toString(), changing.toString()).forEach { text ->
            text.assert()
                .contains("${changes.text.length} characters")
                .doesNotContain(reserved.digest)
                .doesNotContain(released.digest)
        }
        listOf(entry.toString(), append.toString()).forEach { text ->
            text.assert()
                .contains("${encoded.size} bytes")
                .doesNotContain(reserved.digest)
                .doesNotContain(released.digest)
                .doesNotContain("00-secret-01")
        }
        entryNoTransport.toString().assert().contains("transport=null")
        appendNoTransport.toString().assert().contains("transport=null")
    }
}
