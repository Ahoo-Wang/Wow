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

package me.ahoo.wow.api.schedule

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import java.time.Duration as JavaDuration

class ScheduleTickTest {
    @Test
    fun `origin defaults to LIVE and is part of value semantics`() {
        val live = ScheduleTick.of("acme", "daily", slot = 1, due = 1_000L)
        val replayed = ScheduleTick.of("acme", "daily", slot = 1, due = 1_000L, origin = TickOrigin.REPLAYED)
        val manual = ScheduleTick.of("acme", "daily", slot = 1, due = 1_000L, origin = TickOrigin.MANUAL)

        live.origin.assert().isEqualTo(TickOrigin.LIVE)
        live.isManual.assert().isFalse()
        live.isReplayed.assert().isFalse()

        replayed.origin.assert().isEqualTo(TickOrigin.REPLAYED)
        replayed.isManual.assert().isFalse()
        replayed.isReplayed.assert().isTrue()

        manual.origin.assert().isEqualTo(TickOrigin.MANUAL)
        manual.isManual.assert().isTrue()
        manual.isReplayed.assert().isFalse()

        live.assert().isNotEqualTo(replayed)
        live.assert().isNotEqualTo(manual)
        replayed.toString().assert().contains("origin=REPLAYED")
    }

    @Test
    fun `age measures lateness and clamps future due times to zero`() {
        val tick = ScheduleTick.of("acme", "daily", slot = 1, due = 10_000L)

        tick.age(now = 15_000L).assert().isEqualTo(5.seconds)
        tick.age(now = 10_000L).assert().isEqualTo(Duration.ZERO)
        tick.age(now = 9_000L).assert().isEqualTo(Duration.ZERO)
        tick.age().assert().isNotEqualTo(Duration.ZERO)
    }

    @Test
    fun `isStale respects maxLateness, boundary, manual exemption, and java Duration overload`() {
        val live = ScheduleTick.of("acme", "daily", slot = 1, due = 10_000L, origin = TickOrigin.LIVE)
        val replayed = ScheduleTick.of("acme", "daily", slot = 1, due = 10_000L, origin = TickOrigin.REPLAYED)
        val manual = ScheduleTick.of("acme", "daily", slot = 1, due = 10_000L, origin = TickOrigin.MANUAL)

        // Exact boundary (age == maxLateness) is fresh; 1 ms past is stale.
        live.isStale(5.minutes, now = 10_000L + 300_000L).assert().isFalse()
        live.isStale(5.minutes, now = 10_000L + 300_001L).assert().isTrue()
        replayed.isStale(5.minutes, now = 10_000L + 300_001L).assert().isTrue()

        // Manual ticks bypass freshness unless includeManual = true.
        manual.isStale(5.minutes, now = 10_000L + 900_000L).assert().isFalse()
        manual.isStale(5.minutes, now = 10_000L + 900_000L, includeManual = true).assert().isTrue()
        manual.isStale(5.minutes, now = 10_000L + 100_000L, includeManual = true).assert().isFalse()

        // Java Duration overload delegates identically.
        live.isStale(JavaDuration.ofMinutes(5), now = 10_000L + 300_001L).assert().isTrue()
        manual.isStale(JavaDuration.ofMinutes(5), now = 10_000L + 900_000L).assert().isFalse()
        manual.isStale(JavaDuration.ofMinutes(5), now = 10_000L + 900_000L, includeManual = true).assert().isTrue()
        live.isStale(JavaDuration.ofMinutes(5)).assert().isTrue()

        assertThrownBy<IllegalArgumentException> {
            live.isStale((-1).seconds, now = 10_000L)
        }
    }

    @Test
    fun `isSameDay compares due and now calendar dates in the requested zone`() {
        // 2026-01-01T15:30:00Z is 2026-01-01 23:30 in Asia/Shanghai;
        // 2026-01-01T16:30:00Z is 2026-01-02 00:30 in Asia/Shanghai, still 2026-01-01 in UTC.
        val due = Instant.parse("2026-01-01T15:30:00Z").toEpochMilli()
        val now = Instant.parse("2026-01-01T16:30:00Z").toEpochMilli()
        val tick = ScheduleTick.of("acme", "daily", slot = 1, due = due)

        tick.isSameDay(ZoneId.of("UTC"), now).assert().isTrue()
        tick.isSameDay(ZoneId.of("Asia/Shanghai"), now).assert().isFalse()
        tick.isSameDay(ZoneId.of("UTC")).assert().isFalse()
    }

    @Test
    fun `aggregateIds defaults to null, copies defensively, participates in value semantics, and rejects empty or blank`() {
        val unscoped = ScheduleTick.of("acme", "daily", slot = 1, due = 1_000L)
        unscoped.aggregateIds.assert().isNull()

        val source = linkedSetOf("a-1", "a-2")
        val scoped = ScheduleTick.of(
            "acme",
            "daily",
            slot = 1,
            due = 1_000L,
            origin = TickOrigin.MANUAL,
            aggregateIds = source,
        )
        source += "a-3"
        scoped.aggregateIds.assert().containsExactly("a-1", "a-2")
        scoped.assert().isNotEqualTo(
            ScheduleTick.of("acme", "daily", slot = 1, due = 1_000L, origin = TickOrigin.MANUAL),
        )
        scoped.assert().isEqualTo(
            ScheduleTick.of(
                "acme",
                "daily",
                slot = 1,
                due = 1_000L,
                origin = TickOrigin.MANUAL,
                aggregateIds = setOf("a-1", "a-2"),
            ),
        )
        scoped.toString().assert().contains("aggregateIds=[a-1, a-2]")

        assertThrownBy<IllegalArgumentException> {
            ScheduleTick.of("acme", "daily", slot = 1, due = 1_000L, aggregateIds = emptySet())
        }
        assertThrownBy<IllegalArgumentException> {
            ScheduleTick.of("acme", "daily", slot = 1, due = 1_000L, aggregateIds = setOf("a-1", "  "))
        }
    }

    @Test
    fun `ScheduleJobs encodes and decodes aggregateIds losslessly and rejects malformed encodings`() {
        val tricky = linkedSetOf("a,b", "c:d", "line1\nline2", "emoji-\uD83D\uDE80", "plain")
        val encoded = ScheduleJobs.encodeAggregateIds(tricky)
        ScheduleJobs.decodeAggregateIds(encoded).assert().containsExactlyElementsOf(tricky)

        assertThrownBy<IllegalArgumentException> { ScheduleJobs.encodeAggregateIds(emptySet()) }
        assertThrownBy<IllegalArgumentException> { ScheduleJobs.encodeAggregateIds(setOf("a", "")) }
        assertThrownBy<IllegalArgumentException> { ScheduleJobs.encodeAggregateIds(setOf("   ")) }

        ScheduleJobs.decodeAggregateIds("").assert().isNull()
        ScheduleJobs.decodeAggregateIds("abc").assert().isNull()
        ScheduleJobs.decodeAggregateIds("abc:x").assert().isNull()
        ScheduleJobs.decodeAggregateIds(":a").assert().isNull()
        ScheduleJobs.decodeAggregateIds("0:").assert().isNull()
        ScheduleJobs.decodeAggregateIds("-1:a").assert().isNull()
        ScheduleJobs.decodeAggregateIds("5:abc").assert().isNull()
        ScheduleJobs.decodeAggregateIds("${Int.MAX_VALUE}:a").assert().isNull()
        ScheduleJobs.decodeAggregateIds("2:  ").assert().isNull()
        // A valid first id does not rescue what is malformed after it.
        ScheduleJobs.decodeAggregateIds("1:ab").assert().isNull()
        ScheduleJobs.decodeAggregateIds("1:a2:b").assert().isNull()
    }
}
