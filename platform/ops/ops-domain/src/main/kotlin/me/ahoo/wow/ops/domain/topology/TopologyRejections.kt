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

package me.ahoo.wow.ops.domain.topology

import me.ahoo.wow.api.annotation.ErrorCode

/** The codes a [Topology] aggregate rejects a sync command with. */
object TopologyRejections {
    @ErrorCode(description = "The topology payload's fields are not valid.")
    const val INVALID = "ops.topology.invalid"

    @ErrorCode(
        description = "The topology's context name does not match the aggregate id it is synced under.",
        status = 409,
    )
    const val MISMATCHED = "ops.topology.mismatched"
}
