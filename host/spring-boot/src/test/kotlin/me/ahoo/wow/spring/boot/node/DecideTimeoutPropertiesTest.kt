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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.WowProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How long a command's decision may run (#8484): `wow.executor.decide-timeout`, 2 minutes by default, `0` for none, and
 * an aggregate type's own `wow.aggregates.[<context>.<aggregate>].decide-timeout`.
 */
class DecideTimeoutPropertiesTest {
    private fun bind(vararg properties: Pair<String, String>): WowProperties =
        Binder(MapConfigurationPropertySource(properties.toMap())).bind("wow", WowProperties::class.java)
            .orElse(null) ?: WowProperties()

    private fun WowProperties.options() = executor.options(aggregates)

    @Test
    fun `a decision should be bounded by two minutes unless set, globally or for one aggregate type`() {
        bind().options().decideTimeout.assert().isEqualTo(2.minutes)

        val set = bind(
            "wow.executor.decide-timeout" to "30s",
            "wow.aggregates.[shop.report].decide-timeout" to "10m",
        ).options()
        set.decideTimeout.assert().isEqualTo(30.seconds)
        set.decideTimeoutOf(AggregateType("shop", "report")).assert().isEqualTo(10.minutes)
        set.decideTimeoutOf(AggregateType("shop", "cart")).assert().isEqualTo(30.seconds)
        set.shortestDecideTimeout.assert().isEqualTo(30.seconds)
    }

    @Test
    fun `a zero should bound nothing`() {
        val none = bind(
            "wow.executor.decide-timeout" to "0s",
            "wow.aggregates.[shop.report].decide-timeout" to "0",
        ).options()
        none.decideTimeout.assert().isEqualTo(Duration.INFINITE)
        none.decideTimeoutOf(AggregateType("shop", "report")).assert().isEqualTo(Duration.INFINITE)
        none.shortestDecideTimeout.assert().isEqualTo(Duration.INFINITE)
    }

    @Test
    fun `a negative bound or a key that names no type should be refused under the entry's own key`() {
        val negative = bind("wow.aggregates.[shop.report].decide-timeout" to "-1s")
        assertThrows<WowConfigurationException> { negative.options() }
            .key.assert().isEqualTo("wow.aggregates.[shop.report].decide-timeout")
        val unnamed = bind("wow.aggregates.[report].decide-timeout" to "1m")
        assertThrows<WowConfigurationException> { unnamed.options() }
            .key.assert().isEqualTo("wow.aggregates.[report]")
    }
}
