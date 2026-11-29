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

package me.ahoo.wow.spring.boot.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** The services' platform roles, united by the host into the edge's options, and refused outside the platform tenant. */
class HostPlatformRolesTest {
    /** Two services' declarations, as two beans. */
    @Configuration(proxyBeanMethods = false)
    class Declared {
        @Bean
        fun catalogRoles(): PlatformRoles = PlatformRoles.of("catalog.admin", "catalog.viewer")

        @Bean
        fun storeRoles(): PlatformRoles = PlatformRoles.of("store.system-writer")
    }

    /** An application's own options, which the host's do not replace. */
    @Configuration(proxyBeanMethods = false)
    class OwnOptions {
        @Bean
        fun httpOptions(): WowHttpOptions = WowHttpOptions(requestFacts = setOf("X-Trace"))
    }

    private fun caller(tenant: String, role: String) = mapOf(
        DevelopmentHeaders.USER to "mallory",
        DevelopmentHeaders.TENANT to tenant,
        DevelopmentHeaders.ROLES to role,
    )

    @Test
    fun `every PlatformRoles bean should reach the edge, and a caller of another tenant holding one be refused`() {
        startHost(sources = listOf(HostTestApp::class.java, Declared::class.java)).use { host ->
            host.context.getBean(WowHttpOptions::class.java).platformRoles.names.assert()
                .containsExactlyInAnyOrder("catalog.admin", "catalog.viewer", "store.system-writer")
            val refused = host.get("/wow/openapi", caller("acme", "store.system-writer"))
            refused.status.assert().isEqualTo(403)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            refused.body!!["detail"].asString().assert().isEqualTo(
                "The caller of tenant acme holds store.system-writer, a platform role, which counts only for a " +
                    "caller of tenant (platform).",
            )
            host.get("/wow/openapi", caller(Caller.PLATFORM_TENANT, "catalog.admin")).status.assert().isEqualTo(200)
            // A role no service declared is a tenant's own.
            host.get("/wow/openapi", caller("acme", "store.shared-writer")).status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `the platform roles should join an application's own options`() {
        startHost(sources = listOf(HostTestApp::class.java, Declared::class.java, OwnOptions::class.java)).use { host ->
            val options = host.context.getBean(WowHttpOptions::class.java)
            options.requestFacts.assert().containsExactly("X-Trace")
            options.platformRoles.names.assert().contains("store.system-writer")
        }
    }
}
