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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A manual run's claim of a timer ([ManualJobClaims.claim]) left by a node that stopped inside the run, found
 * lapsed by the owner of the timer's partition (#8971): a slot not due yet is put back as it was, not sent; a slot
 * already due is sent again.
 */
class ManualClaimLapseTest : TimerRunnerFixtures() {
    @Test
    fun `a lapsed manual claim of a slot not due yet is put back pending, not sent, and fires once at its time`() =
        runTimerTest {
            store.put(timer("tick", dueIn = 2.hours))
            val slotDueAt = status("tick").slotDueAt
            // The node of the manual run claims the timer and stops inside the run: nothing gives the claim back.
            val stopped = runner(loop = loop())
            stopped.manualJobs.claim(order("o-1"), "tick")
                .assert().isInstanceOf(ManualTimerClaim.Held::class.java)
            status("tick").status.assert().isEqualTo(TimerStatus.FIRING)
            val ownerLoop = loop()
            runner(loop = ownerLoop).startPartition(0)
            clock.advance(CLAIM + 1.milliseconds)
            advanceRounds(4, ownerLoop)
            fired.assert().isEmpty()
            val restored = status("tick")
            restored.status.assert().isEqualTo(TimerStatus.PENDING)
            restored.attempts.assert().isEqualTo(0)
            restored.dueAt.assert().isEqualTo(slotDueAt)
            restored.slotDueAt.assert().isEqualTo(slotDueAt)
            clock.advance(2.hours)
            awaitUntil { status("tick").status == TimerStatus.FIRED }
            advanceRounds(3, ownerLoop)
            fired.assert().containsExactly(timer("tick").id)
        }

    @Test
    fun `a lapsed manual claim of a slot already due is sent again once`() = runTimerTest {
        store.put(timer("tick", dueIn = (-1).seconds))
        val stopped = runner(loop = loop())
        stopped.manualJobs.claim(order("o-1"), "tick")
            .assert().isInstanceOf(ManualTimerClaim.Held::class.java)
        val ownerLoop = loop()
        runner(loop = ownerLoop).startPartition(0)
        advanceRounds(4, ownerLoop)
        fired.assert().isEmpty()
        clock.advance(CLAIM + 1.milliseconds)
        awaitUntil { status("tick").status == TimerStatus.FIRED }
        advanceRounds(3, ownerLoop)
        fired.assert().containsExactly(timer("tick").id)
        status("tick").attempts.assert().isEqualTo(1)
    }
}
