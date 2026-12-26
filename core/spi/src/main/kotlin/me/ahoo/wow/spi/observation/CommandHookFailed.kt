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

package me.ahoo.wow.spi.observation

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi

/**
 * A [me.ahoo.wow.api.decide.DecideScope.onAppendFailure] compensation or
 * [me.ahoo.wow.api.decide.DecideScope.afterAppend] action registered by a decide function of [type] threw;
 * [kind] says which. Each action is tried once, and the framework's own reservation hooks do not emit it.
 */
@WowSpi
class CommandHookFailed @InternalWowApi constructor(
    val type: AggregateType,
    val kind: Kind,
) : ObservedEvent() {
    override fun fields() = listOf("type" to type, "kind" to kind)

    /**
     * Which hook failed.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Kind(val value: String) {
        /** An `onAppendFailure` compensation failed. */
        COMPENSATION("compensation"),

        /** An `afterAppend` action failed. */
        AFTER_APPEND("after-append"),
    }
}
