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
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Verifies Spring Boot auto-configuration of `/wow/ops/schedules/run-job` and `/wow/ops/schedules/fire-timer` under
 * `wow.http.ops.enabled`: absent by default, registered and operationally authorized when enabled.
 */
class HostScheduleOpsTest {
    @Configuration
    open class OpsOperators {
        @Bean
        open fun operationalAuthorizer(): CommandAuthorizer =
            CommandAuthorizer.operational { _, _ -> Authorization.Allowed }
    }

    @Test
    fun `schedule ops routes should not be registered when wow http ops is disabled`() {
        val host = startHost(sources = listOf(HostTestApp::class.java, OpsOperators::class.java))
        try {
            host.context.containsBean("wowScheduleOpsRouterFunction").assert().isFalse()
            val response = host.post(
                "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}",
                """{"context":"bank","aggregate":"account","id":"a-1","key":"k"}""",
            )
            response.status.assert().isEqualTo(404)
        } finally {
            host.close()
        }
    }

    @Test
    fun `schedule ops routes should be served when wow http ops is enabled`() {
        val host = startHost(
            "wow.http.ops.enabled" to true,
            sources = listOf(HostTestApp::class.java, OpsOperators::class.java),
        )
        try {
            host.context.containsBean("wowScheduleOpsRouterFunction").assert().isTrue()
            val response = host.post(
                "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}",
                """{"context":"bank","aggregate":"account","id":"a-1","key":"k"}""",
            )
            response.status.assert().isEqualTo(200)
            response.body!!["status"].asString().assert().isEqualTo("not-found")
        } finally {
            host.close()
        }
    }
}
