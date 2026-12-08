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
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.WowProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How long an attempt runs before its partition is reported stalled (#8425): `wow.subscription.stalled-after`, 1 minute
 * by default, and apart for a subscription (`wow.subscriptions.[<context>.<name>].stalled-after`) and for a job
 * (`wow.schedules.<job>.stalled-after`).
 */
class StalledAfterPropertiesTest {
    private fun bind(vararg properties: Pair<String, String>): WowProperties =
        Binder(MapConfigurationPropertySource(properties.toMap())).bind("wow", WowProperties::class.java)
            .orElse(null) ?: WowProperties()

    @Test
    fun `the stalled-after should be a minute unless set, globally or for one subscription`() {
        val defaults = bind()
        defaults.subscription.options(defaults.subscriptions).stalledAfter.assert().isEqualTo(1.minutes)

        val set = bind(
            "wow.subscription.stalled-after" to "30s",
            "wow.subscriptions.[shop.Report.onEvent].stalled-after" to "20m",
        )
        val options = set.subscription.options(set.subscriptions)
        options.stalledAfter.assert().isEqualTo(30.seconds)
        options.stalledAfterOf(SubscriptionId("shop", "Report.onEvent")).assert().isEqualTo(20.minutes)
        options.stalledAfterOf(SubscriptionId("shop", "Mail.send")).assert().isEqualTo(30.seconds)
    }

    @Test
    fun `a stalled-after that is not positive should be refused under its own key`() {
        val one = bind("wow.subscriptions.[shop.Report.onEvent].stalled-after" to "0s")
        assertThrows<WowConfigurationException> { one.subscription.options(one.subscriptions) }
            .key.assert().isEqualTo("wow.subscriptions.[shop.Report.onEvent]")
        val job = bind("wow.schedules.nightly.stalled-after" to "0s")
        assertThrows<IllegalArgumentException> { job.schedules.getValue("nightly").options(ParkedRetrySpec()) }
            .message.assert().contains("stalled after a positive, finite time")
    }

    @Test
    fun `a job's stalled-after should be its own setting`() {
        val properties = bind("wow.schedules.nightly.stalled-after" to "45m")
        val job = properties.schedules.getValue("nightly").options(ParkedRetrySpec())
        job.stalledAfter.assert().isEqualTo(45.minutes)
        bind("wow.schedules.nightly.cron" to "0 0 1 * * *").schedules.getValue("nightly").options(ParkedRetrySpec())
            .stalledAfter.assert().isNull()
    }
}
