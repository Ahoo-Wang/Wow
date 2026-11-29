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

package me.ahoo.wow.api.caller

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import org.junit.jupiter.api.Test

class ReservedTargetsTest {
    @Test
    fun `reserved targets are a value of their targets`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val system = TargetScope.of(Caller.PLATFORM_TENANT, Scope("(system)"))
        val reserved = ReservedTargets.of(shared, system)
        reserved.targets.assert().containsExactlyInAnyOrder(shared, system)
        reserved.assert().isEqualTo(ReservedTargets.of(listOf(system, shared))).isNotEqualTo(ReservedTargets.of(shared))
        reserved.assert().isNotEqualTo(shared).isEqualTo(reserved)
        reserved.hashCode().assert().isEqualTo(ReservedTargets.of(listOf(shared, system)).hashCode())
        reserved.toString().assert().startsWith("ReservedTargets(targets=")
    }
}
