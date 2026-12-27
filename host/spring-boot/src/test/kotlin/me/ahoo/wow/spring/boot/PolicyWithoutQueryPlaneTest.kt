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

package me.ahoo.wow.spring.boot

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.HostQueryFixtures.openAccount
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Verifies fail-closed startup when `wow.query.enabled=false` (no query plane) while an `AccessPolicy` or non-`ALLOW_ALL`
 * `ReadAuthorizer` bean is present, regardless of dev profile, CoSec gateway mode, or `ALLOW_ALL` authorizers.
 */
class PolicyWithoutQueryPlaneTest {
    private val deployed = arrayOf<Pair<String, Any>>(
        "wow.internal.host" to "0.0.0.0",
        "wow.backend" to "memory",
        NO_DEVELOPMENT,
    )

    private fun refusalOf(start: () -> Host): WowConfigurationException {
        val failure = assertThrows<Exception> { start().close() }
        return generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<WowConfigurationException>().first()
    }

    @Test
    fun `startup refuses when query plane is off and an AccessPolicy bean is registered`() {
        // Refused in dev profile
        val devRefusal = refusalOf {
            startHost(
                "spring.profiles.active" to "dev",
                "wow.query.enabled" to false,
                sources = listOf(HostTestApp::class.java, TellersReadAccounts::class.java),
            )
        }
        devRefusal.key.assert().isEqualTo("wow.query.enabled")
        devRefusal.reason.assert().contains("AccessPolicy")

        // Refused in deployed mode even with ALLOW_ALL authorizers
        val deployedRefusal = refusalOf {
            startHost(
                *deployed,
                "wow.query.enabled" to false,
                sources = listOf(
                    HostTestApp::class.java,
                    AllowAllConfig::class.java,
                    TellersReadAccounts::class.java,
                ),
            )
        }
        deployedRefusal.key.assert().isEqualTo("wow.query.enabled")
        deployedRefusal.reason.assert().contains("AccessPolicy")

        // Refused behind a CoSec gateway too
        val gatewayRefusal = refusalOf {
            startHost(
                *deployed,
                "wow.cosec.mode" to "gateway",
                "wow.query.enabled" to false,
                sources = listOf(
                    HostTestApp::class.java,
                    CallersOnly::class.java,
                    TellersReadAccounts::class.java,
                ),
            )
        }
        gatewayRefusal.key.assert().isEqualTo("wow.query.enabled")
    }

    @Test
    fun `startup refuses when query plane is off and a custom ReadAuthorizer bean is registered`() {
        // Refused in dev profile
        val devRefusal = refusalOf {
            startHost(
                "spring.profiles.active" to "dev",
                "wow.query.enabled" to false,
                sources = listOf(HostTestApp::class.java, ReadersOnly::class.java),
            )
        }
        devRefusal.key.assert().isEqualTo("wow.query.enabled")
        devRefusal.reason.assert().contains("ReadAuthorizer")

        // Refused behind a CoSec gateway too
        val gatewayRefusal = refusalOf {
            startHost(
                *deployed,
                "wow.cosec.mode" to "gateway",
                "wow.query.enabled" to false,
                sources = listOf(
                    HostTestApp::class.java,
                    CallersOnly::class.java,
                    ReadersOnly::class.java,
                ),
            )
        }
        gatewayRefusal.key.assert().isEqualTo("wow.query.enabled")

        // Refused even when ReadAuthorizer.ALLOW_ALL is also registered alongside a custom ReadAuthorizer
        val mixedRefusal = refusalOf {
            startHost(
                *deployed,
                "wow.query.enabled" to false,
                sources = listOf(
                    HostTestApp::class.java,
                    AllowAllConfig::class.java,
                    ReadersOnly::class.java,
                ),
            )
        }
        mixedRefusal.key.assert().isEqualTo("wow.query.enabled")
        mixedRefusal.reason.assert().contains("ReadAuthorizer")
    }

    @Test
    fun `control - with query plane on, AccessPolicy and ReadAuthorizer govern state and trace reads`() {
        val teller = mapOf(DevelopmentHeaders.USER to "tom", DevelopmentHeaders.ROLES to "teller")
        val eve = mapOf(DevelopmentHeaders.USER to "eve")
        startHost(
            "spring.profiles.active" to "dev",
            "wow.query.enabled" to true,
            sources = listOf(HostTestApp::class.java, TellersReadAccounts::class.java),
        ).use { host ->
            val id = host.openAccount("mona", teller)
            host.post("/bank/account/$id/deposit", """{"amount":5}""", teller).status.assert().isEqualTo(200)
            listOf("state", "state?version=1", "state?at=2100-01-01T00:00:00Z", "state/trace").forEach { path ->
                host.get("/bank/account/$id/$path", teller).status.assert().isEqualTo(200)
                host.get("/bank/account/$id/$path", eve).status.assert().isEqualTo(404)
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class CallersOnly {
        @Bean
        fun callerResolver(): CallerResolver = CallerResolver.ANONYMOUS
    }

    @Configuration(proxyBeanMethods = false)
    class AllowAllConfig {
        @Bean
        fun callerResolver(): CallerResolver = CallerResolver.ANONYMOUS

        @Bean
        fun commandAuthorizer(): CommandAuthorizer = CommandAuthorizer.ALLOW_ALL

        @Bean
        fun readAuthorizer(): ReadAuthorizer = ReadAuthorizer.ALLOW_ALL

        @Bean
        fun routeAuthorizer(): ServiceRouteAuthorizer = ServiceRouteAuthorizer.ALLOW_ALL
    }
}
