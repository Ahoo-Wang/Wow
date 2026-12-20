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

package me.ahoo.wow.runtime.cluster

import me.ahoo.test.asserts.assert
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * A lost gate never takes a command (#9772), wherever the loss falls against the start's last step,
 * [PartitionGate.started], which reads [PartitionGate.lost] and then writes [PartitionGate.accepting]. Every closer
 * writes the loss the same way, `lost = true, accepting = false`: a renewal round that finds the lease gone, one that
 * finds it overdue, a fence's give-up, and a start that finds the ownership fenced.
 */
class PartitionGateTest {
    /** Where the loss falls against the start's last step. */
    enum class Loss {
        BEFORE_STARTED,

        /**
         * Between started()'s read of `lost` (still false) and its write of `accepting` (true, from that read): the
         * row makes that read and that write itself, the loss placed between them.
         */
        BETWEEN_READ_AND_WRITE,
        AFTER_STARTED,
    }

    @ParameterizedTest
    @EnumSource(Loss::class)
    fun `a lost gate is not open, wherever the loss falls against its start`(loss: Loss) {
        val time = TestTimeSource()
        val gate = PartitionGate(time.markNow(), 5.seconds)

        when (loss) {
            Loss.BEFORE_STARTED -> {
                gate.lose()
                gate.started()
            }

            Loss.BETWEEN_READ_AND_WRITE -> {
                val accepting = !gate.lost
                gate.lose()
                gate.accepting = accepting
            }

            Loss.AFTER_STARTED -> {
                gate.started()
                gate.lose()
            }
        }

        gate.lost.assert().isTrue()
        gate.open.assert().isFalse()
    }

    private fun PartitionGate.lose() {
        lost = true
        accepting = false
    }
}
