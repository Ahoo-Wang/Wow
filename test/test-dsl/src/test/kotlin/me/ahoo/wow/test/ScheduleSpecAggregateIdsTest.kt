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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleTick
import me.ahoo.wow.api.schedule.TickOrigin
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.schedule.ScheduleJob
import org.junit.jupiter.api.Test
import java.time.Instant

class ScheduleSpecAggregateIdsTest {
    private data class CreateReport(val accountId: String)

    private val reportType = AggregateType("risk", "report")

    @Test
    fun `whenTick should forward origin and aggregateIds to the handler`() {
        val observed = ArrayList<ScheduleTick>()
        val handler = ProcessorBinding.schedule(
            processor = "RiskSaga",
            function = "scan",
            job = ScheduleJob.of("risk-scan", ScheduleRule.Cron("0 0 6 * * *"), JobScope.TENANT),
            context = "risk",
            derives = listOf(CreateReport::class.java),
        ) { tick, context ->
            observed += tick
            if (tick.aggregateIds != null) {
                context.aggregateIdsHandled()
            }
            (tick.aggregateIds ?: setOf("all")).map { id ->
                CreateReport(id).toCommandRequest { type(reportType) }
            }
        }
        val due = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()
        val scopedTick = ScheduleTick.of(
            tenantId = "t1",
            job = "risk-scan",
            slot = 1,
            due = due,
            origin = TickOrigin.MANUAL,
            aggregateIds = setOf("a-1"),
        )
        val replayedTick =
            ScheduleTick.of(tenantId = "t1", job = "risk-scan", slot = 1, due = due, origin = TickOrigin.REPLAYED)

        scheduleSpec(listOf(handler)) {
            whenTick(scopedTick) {
                expectCommands(CreateReport("a-1"))
            }
            whenTick(replayedTick) {
                expectCommands(CreateReport("all"))
            }
        }

        observed.assert().containsExactly(scopedTick, replayedTick)
    }
}
