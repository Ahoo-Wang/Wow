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

package me.ahoo.wow.runtime.timer

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

class TimerRuleReadingTest : TimerRunnerFixtures() {
    private val orderType = AggregateType("shop", "order")

    private fun sampleTimer(rule: ScheduleRule, dueAt: Long, key: String = "key"): Timer = Timer.of(
        id = "shop.order/t/o-1#$key@1",
        owner = order("o-1"),
        key = key,
        version = 1,
        partition = 0,
        rule = rule,
        dueAt = dueAt,
        target = order("o-1"),
        commandType = "shop.order.CancelOrder",
        body = "{}",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    @Test
    fun `slotsOf marks far-past due times expired without signed subtraction overflow`() {
        val reading = TimerRuleReading(TimerLoop(TimerOptions(expiresAfter = 7.days)))
        val now = Instant.now().toEpochMilli()

        val thirtyDaysLate = reading.slotsOf(
            sampleTimer(
                ScheduleRule.at(Instant.ofEpochMilli(now - 30.days.inWholeMilliseconds)),
                now - 30.days.inWholeMilliseconds,
            ),
            now,
        )
        thirtyDaysLate.expired.assert().describedAs("30 days late").isTrue()
        thirtyDaysLate.overdue.assert().isEqualTo(30.days)

        val exactBoundary = reading.slotsOf(
            sampleTimer(
                ScheduleRule.at(Instant.ofEpochMilli(now - 7.days.inWholeMilliseconds)),
                now - 7.days.inWholeMilliseconds,
            ),
            now,
        )
        exactBoundary.expired.assert().describedAs("exactly 7 days late").isFalse()
        exactBoundary.overdue.assert().isEqualTo(7.days)

        val oneDayLate = reading.slotsOf(
            sampleTimer(
                ScheduleRule.at(Instant.ofEpochMilli(now - 1.days.inWholeMilliseconds)),
                now - 1.days.inWholeMilliseconds,
            ),
            now,
        )
        oneDayLate.expired.assert().describedAs("1 day late").isFalse()
        oneDayLate.overdue.assert().isEqualTo(1.days)

        val ancient = reading.slotsOf(sampleTimer(ScheduleRule.at(Instant.MIN), Long.MIN_VALUE), now)
        ancient.expired.assert().describedAs("due at Long.MIN_VALUE").isTrue()
        ancient.overdue.assert().isEqualTo(Duration.INFINITE)

        val epochOverflow = reading.slotsOf(sampleTimer(ScheduleRule.at(Instant.MIN), Long.MIN_VALUE), 0L)
        epochOverflow.expired.assert().describedAs("due at Long.MIN_VALUE at epoch").isTrue()
        epochOverflow.overdue.assert().isEqualTo(Duration.INFINITE)

        val farFuture = reading.slotsOf(sampleTimer(ScheduleRule.at(Instant.MAX), Long.MAX_VALUE), Long.MIN_VALUE)
        farFuture.expired.assert().describedAs("due at Long.MAX_VALUE when now is Long.MIN_VALUE").isFalse()
        farFuture.overdue.assert().isEqualTo(Duration.ZERO)

        val noExpiry = TimerRuleReading(TimerLoop(TimerOptions(expiresAfter = null)))
        noExpiry.slotsOf(sampleTimer(ScheduleRule.at(Instant.MIN), Long.MIN_VALUE), now)
            .expired.assert().describedAs("no expiry configured").isFalse()

        val preservedExpiry = reading.slotsOf(
            sampleTimer(ScheduleRule.at(Instant.ofEpochMilli(now)), dueAt = now)
                .copyWith(expireFrom = now - 30.days.inWholeMilliseconds),
            now,
        )
        preservedExpiry.expired.assert().describedAs("expireFrom overrides retry dueAt").isTrue()
        preservedExpiry.overdue.assert().isEqualTo(30.days)
    }

    @Test
    fun `overdueMillis saturates across signed 64-bit extremes`() {
        TimerRuleReading.overdueMillis(now = 1_000L, dueAt = 1_000L).assert().isEqualTo(0L)
        TimerRuleReading.overdueMillis(now = -1_000L, dueAt = Long.MAX_VALUE).assert().isEqualTo(0L)
        TimerRuleReading.overdueMillis(now = 0L, dueAt = Long.MIN_VALUE + 1).assert().isEqualTo(Long.MAX_VALUE)
        TimerRuleReading.overdueMillis(now = 0L, dueAt = Long.MIN_VALUE).assert().isEqualTo(Long.MAX_VALUE)
        TimerRuleReading.overdueMillis(now = Long.MAX_VALUE, dueAt = -1L).assert().isEqualTo(Long.MAX_VALUE)
        TimerRuleReading.overdueMillis(now = Long.MAX_VALUE, dueAt = Long.MIN_VALUE).assert().isEqualTo(Long.MAX_VALUE)
        TimerRuleReading.overdueMillis(now = -500L, dueAt = -1_000L).assert().isEqualTo(500L)
    }

    @Test
    fun `runner cancels an Instant MIN timer as EXPIRED and logs a non-negative overdue duration`() = runTimerTest {
        val logger = LoggerFactory.getLogger(TimerRunner::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val ancient = Timer.of(
                id = "${orderType.context}.${orderType.name}/t/o-1#ancient@1",
                owner = order("o-1"),
                key = "ancient",
                version = 1,
                partition = 0,
                rule = ScheduleRule.at(Instant.MIN),
                dueAt = Long.MIN_VALUE,
                target = order("o-1"),
                commandType = "shop.order.CancelOrder",
                body = "{}",
                sourceRequestId = "req-1",
                sourceAppendId = "append-1",
            )
            store.put(ancient)
            runner(expiresAfter = 7.days).startPartition(0)
            awaitUntil { status("ancient").status != TimerStatus.PENDING }
            status("ancient").status.assert().isEqualTo(TimerStatus.CANCELLED)
            status("ancient").outcome.assert().isEqualTo(TimerOutcomes.EXPIRED)
            fired.assert().isEmpty()
            val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            warnings.assert().anyMatch { it.contains("was due Infinity ago; it expired.") }
        } finally {
            logger.detachAppender(appender)
        }
    }
}
