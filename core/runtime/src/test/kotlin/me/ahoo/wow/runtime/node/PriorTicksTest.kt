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

package me.ahoo.wow.runtime.node

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.timer.ManualTimerClaim
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Whether a claimed slot's own tick may still be on its way, from what its tick timer records (#9014). */
class PriorTicksTest {
    private val ref = ScheduleJobModel.refOf("shop", "overlap")

    private fun claimOf(attempts: Int = 0, outcome: String? = null): ManualTimerClaim.Held {
        val loaded = Timer(
            id = "shop.schedule/(0)/overlap#tick@1",
            owner = ref,
            key = ScheduleJobs.TICK_KEY,
            version = 1,
            partition = 0,
            rule = ScheduleRule.Cron("0 0 6 * * *"),
            dueAt = 0,
            target = ref,
            commandType = ScheduleJobs.TICK_JOB,
            body = "{}",
            sourceRequestId = "req-shop.schedule/(0)/overlap#tick@1",
            sourceAppendId = "append-1",
            slot = 2,
            attempts = attempts,
            outcome = outcome,
        )
        return ManualTimerClaim.Held(loaded, loaded.copyWith(status = TimerStatus.FIRING, dueAt = 1), null)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            TimerOutcomes.COMMITTED, TimerOutcomes.DUPLICATE, TimerOutcomes.UNCHANGED, TimerOutcomes.REJECTED,
            TimerOutcomes.SENT, TimerOutcomes.EXPIRED, TimerOutcomes.SKIPPED,
        ],
    )
    fun `a slot whose last send settled is not on its way`(outcome: String) {
        PriorTicks.onItsWay(claimOf(outcome = outcome)).assert().isFalse()
    }

    @Test
    fun `a slot never sent, or with no claim, is not on its way`() {
        PriorTicks.onItsWay(claimOf()).assert().isFalse()
        PriorTicks.onItsWay(null).assert().isFalse()
    }

    @Test
    fun `a slot whose send failed is on its way, by its reason or by an attempt spent`() {
        PriorTicks.onItsWay(claimOf(outcome = "The owner did not reply in time.")).assert().isTrue()
        PriorTicks.onItsWay(claimOf(attempts = 1, outcome = TimerOutcomes.COMMITTED)).assert().isTrue()
    }
}
