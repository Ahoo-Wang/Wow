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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PlatformRolesTest {
    @Test
    fun `the platform roles a caller holds are those among its roles, declarations united`() {
        val roles = PlatformRoles.of("catalog.admin") + PlatformRoles.of(listOf("store.system-writer"))
        roles.assert().isEqualTo(PlatformRoles.of("store.system-writer", "catalog.admin"))
        roles.hashCode().assert().isEqualTo(PlatformRoles.of("catalog.admin", "store.system-writer").hashCode())
        roles.assert().isNotEqualTo(PlatformRoles.NONE).isNotEqualTo("catalog.admin")
        roles.toString().assert().isEqualTo("PlatformRoles(names=[catalog.admin, store.system-writer])")
        roles.heldBy(Caller.of(roles = listOf("store.shared-writer", "store.system-writer")))
            .assert().containsExactly("store.system-writer")
        PlatformRoles.NONE.heldBy(Caller.of(roles = listOf("catalog.admin"))).assert().isEmpty()
    }

    @Test
    fun `a platform role is named`() {
        assertThrows<IllegalArgumentException> { PlatformRoles.of("catalog.admin", " ") }
    }
}
