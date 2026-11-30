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

package me.ahoo.wow.spring.boot.config

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.bindingForm
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.source.ConfigurationPropertyName

/**
 * [bindingForm], which the edge uses where it cannot ask Spring (the callers' and the peers' entries, #7515), against
 * Spring's own comparison of a map's entry written without brackets: two names are one entry to it exactly when their
 * binding forms are equal. It compares single unbracketed elements; its separator `/` makes `ordering.service` one
 * element, which no source gives (a dot separates a key's elements), so that row holds the rule for each character.
 */
class BindingFormTest {
    private val names = listOf(
        "ordering-service", "orderingservice", "Ordering-Service", "orderingService", "ordering_service",
        "ORDERING_SERVICE", "ordering.service", "ordering--service", "-ordering-service-", "ordering-services",
        "ordering-service2", "ordering2service", "eshop-ordering", "eshopordering", "eshop.ordering", "EshopOrdering",
        "a-b", "ab", "a_b", "A", "a", "b", "1a", "a1", "Kafka", "kafka", "Kafka", "café", "caf",
    )

    /** [name] as one element, as the binder compares a map's entry: the separator is one no name holds. */
    private fun element(name: String) = ConfigurationPropertyName.adapt(name, '/')

    @Test
    fun `two names are one entry to Spring's binding exactly when their binding forms are equal`() {
        names.forEach { first ->
            names.forEach { second ->
                (element(first) == element(second)).assert().describedAs("$first, $second")
                    .isEqualTo(bindingForm(first) == bindingForm(second))
            }
        }
        // As a variable's entry: WOW_CALLERS_ORDERINGSERVICE_COMMANDS_0 lists as wow.callers.orderingservice.
        bindingForm("ordering-service").assert().isEqualTo("orderingservice")
        bindingForm("Kafka").assert().isEqualTo("kafka")
    }

    @Test
    fun `a key of the configuration compares its entry as the element does`() {
        listOf("ordering-service", "Ordering_Service", "orderingservice").forEach { name ->
            ConfigurationPropertyName.adapt("wow.callers.$name.commands", '.').assert().describedAs(name)
                .isEqualTo(ConfigurationPropertyName.adapt("wow.callers.orderingservice.commands", '.'))
        }
    }
}
