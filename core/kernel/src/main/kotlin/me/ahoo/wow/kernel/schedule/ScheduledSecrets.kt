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

package me.ahoo.wow.kernel.schedule

import me.ahoo.wow.spi.json.CommandBodyJson

/**
 * Why a schedule refuses its command: it holds a write-only value that is not null ([CommandBodyJson.writeOnlyPaths]),
 * which the event log would hold for good and every Sink would copy. A decide function's or a processor's schedule is
 * refused as its code's mistake ([me.ahoo.wow.kernel.EventCodec.commandBody]); a `wow.schedule.SetSchedule` from
 * another node or context as a rejection of its sender's ([me.ahoo.wow.kernel.KernelLifecycle]).
 */
internal object ScheduledSecrets {
    /** Why [command], of the command type [type], cannot be scheduled; null when it holds no write-only value. */
    fun problemOf(type: String, command: Any): String? {
        val paths = CommandBodyJson.writeOnlyPaths(command)
        if (paths.isEmpty()) return null
        return "$type is scheduled holding a write-only value at ${paths.joinToString()}: a schedule stores its " +
            "command in the event log for good, and every Sink copies it. Schedule a command that names the secret by " +
            "a reference, or, if the value must travel, drop its write-only mark: it is then stored, and @Sensitive " +
            "masks it where it is read."
    }
}
