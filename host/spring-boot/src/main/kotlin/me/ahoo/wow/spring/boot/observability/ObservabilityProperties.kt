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

package me.ahoo.wow.spring.boot.observability

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spring.boot.config.WowPropertiesBinder
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.core.env.Environment

/**
 * Observability's configuration, `wow.observability.*`, read when wow-observability is on the classpath
 * ([ObservabilityAutoConfiguration]).
 */
@InternalWowApi
class ObservabilityProperties {
    /** Whether the node is traced and measured. */
    var enabled: Boolean = true

    @InternalWowApi
    companion object {
        const val PREFIX: String = "wow.observability"

        private val ROOT: ConfigurationPropertyName = ConfigurationPropertyName.of(PREFIX)

        /**
         * The `wow.observability.*` settings [environment] gives, bound with Spring Boot's conversions alone
         * ([WowPropertiesBinder]).
         */
        fun of(environment: Environment): ObservabilityProperties =
            WowPropertiesBinder.bind(environment, ROOT, ObservabilityProperties::class.java)
    }
}
