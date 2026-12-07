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

package me.ahoo.wow.runtime.admission

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller

/**
 * The commands each calling service may send to this service as itself (`wow.callers.<service>.commands`, #7741):
 * shared between the internal HTTP port (`CallPermits.refusal`) and the command intake so a peer service sending a
 * command through a context's command topic meets the same permit check as on the internal port.
 */
@InternalWowApi
fun interface CommandPermits {
    /**
     * Why [caller], a service identity, may not call [command] (a simple domain command name or a `wow.*` system
     * command name) of [aggregate] in [context], or null when it may.
     */
    fun refusal(caller: Caller, context: String, aggregate: String, command: String): String?

    @InternalWowApi
    companion object {
        /** Permits every service command: used when no `wow.callers` rules are wired. */
        @JvmField
        val ALLOW_ALL: CommandPermits = CommandPermits { _, _, _, _ -> null }
    }
}
