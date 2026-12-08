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
import me.ahoo.wow.api.annotation.ExperimentalWowApi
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
    fun `a caller of another tenant holding a platform role should be refused, naming the first it holds`() {
        val roles = PlatformRoles.of("finance.admin", "catalog.admin")
        val caller = Caller.of(
            tenantId = "acme",
            subject = "mallory",
            roles = listOf("clerk", "catalog.admin", "finance.admin"),
        )
        roles.refusalOf(caller).assert().isEqualTo(
            "The caller of tenant acme holds catalog.admin, a platform role, which counts only for a caller of " +
                "tenant (platform).",
        )
        // The default tenant is another tenant than the platform's.
        roles.refusalOf(Caller.of(roles = listOf("finance.admin"))).assert()
            .isEqualTo(
                "The caller of tenant (0) holds finance.admin, a platform role, which counts only for a caller of " +
                    "tenant (platform).",
            )
    }

    @Test
    fun `a caller of the platform tenant, or one holding none of the roles, should not be refused`() {
        val roles = PlatformRoles.of("finance.admin")
        roles.refusalOf(Caller.of(tenantId = Caller.PLATFORM_TENANT, roles = listOf("finance.admin"))).assert().isNull()
        roles.refusalOf(Caller.of(tenantId = "acme", roles = listOf("finance.clerk"))).assert().isNull()
        roles.refusalOf(Caller.ANONYMOUS).assert().isNull()
        PlatformRoles.NONE.refusalOf(Caller.of(tenantId = "acme", roles = listOf("finance.admin"))).assert().isNull()
    }

    @Test
    fun `the tenant and the roles should be compared exactly, letter case and spaces included`() {
        val roles = PlatformRoles.of("stock.admin")
        listOf("(Platform)", " (platform)", "(platform) ").forEach { tenant ->
            roles.refusalOf(Caller.of(tenantId = tenant, roles = listOf("stock.admin"))).assert().describedAs(tenant)
                .isEqualTo(
                    "The caller of tenant $tenant holds stock.admin, a platform role, which counts only for a caller " +
                        "of tenant (platform).",
                )
        }
        listOf("Stock.Admin", "stock.admin ", " stock.admin").forEach { role ->
            roles.refusalOf(Caller.of(tenantId = "acme", roles = listOf(role))).assert().describedAs(role).isNull()
        }
    }

    @Test
    fun `a platform role is named`() {
        assertThrows<IllegalArgumentException> { PlatformRoles.of("catalog.admin", " ") }
    }

    @Test
    fun `PlatformRoles is stable public API without ExperimentalWowApi`() {
        PlatformRoles::class.java.isAnnotationPresent(ExperimentalWowApi::class.java).assert().isFalse()
    }
}
