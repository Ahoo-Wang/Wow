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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.runtime.node.TriggeredCommand
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes

/**
 * Sends a due timer's command and returns its outcome ([TimerOutcomes]): committed, already
 * committed, unchanged, rejected, or sent to another context. A technical failure throws.
 */
@InternalWowApi
fun interface TimerFirer {
    suspend fun fire(timer: Timer): String
}

/**
 * Extended [TimerFirer] returning full [TimerFireResult] details and accepting an optional single-call decision time
 * override for manual operational timer triggers.
 */
internal interface DetailedTimerFirer : TimerFirer {
    suspend fun fireDetailed(timer: Timer, effectiveNow: Long? = null, realNow: Long): TimerFireResult
}

/** Result of firing a single timer synchronously through [DetailedTimerFirer]. */
internal class TimerFireResult(
    val outcome: ObservedOutcome? = null,
    val command: TriggeredCommand,
    val failed: Throwable? = null,
)
