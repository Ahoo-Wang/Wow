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

package me.ahoo.wow.spring.boot.node

import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.WowProperties
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * A handler's attempt has a timeout by default, the runtime's (#8425): `wow.subscription.retry.timeout` not set, or
 * set empty, is that default; `0`, globally or for one subscription, asks for none.
 */
class HandlerTimeoutPropertiesTest {
    private fun options(vararg properties: Pair<String, String>): SubscriptionOptions {
        val bound = Binder(MapConfigurationPropertySource(properties.toMap())).bind("wow", WowProperties::class.java)
            .orElse(null) ?: WowProperties()
        return bound.subscription.options(bound.subscriptions)
    }

    @Test
    fun `a timeout not set, or set empty, should be the runtime's default`() {
        val default = SubscriptionOptions().retry.timeout
        default.assert().isEqualTo(5.minutes)
        WowProperties().subscription.retry.timeout.assert().isEqualTo(java.time.Duration.ofMinutes(5))
        options().retry.timeout.assert().isEqualTo(default)
        options("wow.subscription.retry.timeout" to "").retry.timeout.assert().isEqualTo(default)
        options("wow.subscription.retry.max-attempts" to "3").retry.timeout.assert().isEqualTo(default)
    }

    @Test
    fun `properties built in code should read a timeout not set as the default, and keep none as 0`() {
        // Spring's binder leaves an empty value unset; properties built in code may hold null.
        RetryProperties().apply { timeout = null }.policy().timeout.assert().isEqualTo(5.minutes)
        val none = RetryProperties.of(RetryPolicy(timeout = Duration.INFINITE))
        none.timeout.assert().isEqualTo(java.time.Duration.ZERO)
        none.policy().timeout.assert().isEqualTo(Duration.INFINITE)
        RetryProperties.of(RetryPolicy(timeout = 5.minutes)).policy().timeout.assert().isEqualTo(5.minutes)
    }

    @Test
    fun `a timeout of 0 should ask for none, globally or for one subscription`() {
        options("wow.subscription.retry.timeout" to "0").retry.timeout.assert().isEqualTo(Duration.INFINITE)
        options("wow.subscription.retry.timeout" to "0s").retry.timeout.assert().isEqualTo(Duration.INFINITE)
        val one = options("wow.subscriptions.[shop.Report.onEvent].retry.timeout" to "0")
        one.retry.timeout.assert().isEqualTo(5.minutes)
        one.retries.assert().isEqualTo(
            mapOf(SubscriptionId("shop", "Report.onEvent") to HandlerRetry(timeout = Duration.INFINITE)),
        )
    }
}
