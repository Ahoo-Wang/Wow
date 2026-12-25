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

package me.ahoo.wow.runtime.subscription

import me.ahoo.wow.spi.subscription.CheckpointGroup

/**
 * [group] holds no checkpoint on this store, while another service ([holders]) already holds checkpoints under the same
 * group name: starting under the new service name would make sagas and reactors re-act on old events or skip unhandled
 * ones and leave the old service's parked aggregates orphaned (#10697).
 */
internal class RenamedServiceException(
    val group: CheckpointGroup,
    val holders: Set<String>,
) : IllegalStateException(describe(group, holders)) {
    companion object {
        private fun describe(group: CheckpointGroup, holders: Set<String>): String {
            val others = holders.sorted().joinToString(", ")
            return "Subscription group ${group.display} has no checkpoint, while this store holds those of group " +
                "${group.group.name} under another service's name: $others. Checkpoints and parked aggregates are " +
                "kept under the service's name, so started as ${group.group.service} its sagas and reactors would " +
                "act on old events again or skip those not handled yet, and its parked aggregates would never be " +
                "retried. Keep the old name, in the configuration (wow.service, else spring.application.name) and in " +
                "the build (wow { service }). A new service needs a store of its own."
        }
    }
}
