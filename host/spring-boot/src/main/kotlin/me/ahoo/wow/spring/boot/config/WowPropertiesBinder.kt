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

import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.http.DatasetBffProperties
import me.ahoo.wow.spring.boot.observability.ObservabilityProperties
import me.ahoo.wow.spring.boot.query.QueryProperties
import me.ahoo.wow.spring.boot.query.QueryStateProperties
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.core.env.Environment

/**
 * Binds each host properties class with [Binder.get] directly — Spring Boot's conversions alone, never an
 * application's `@ConfigurationPropertiesBinding` converters — so the properties beans, conditions, environment
 * post-processors and the configuration key check read every `wow.*` setting identically (#7639).
 *
 * Uses [Bindable.BindRestriction.NO_DIRECT_PROPERTY] so a YAML file's empty group (`wow:` or `wow: {}`) or a value at
 * the prefix itself never hides environment variables (#7663).
 */
internal object WowPropertiesBinder {
    /** Every properties class the host binds, paired with its configuration prefix. */
    val ROOTS: List<Pair<Class<*>, String>> = listOf(
        WowProperties::class.java to WowProperties.PREFIX,
        QueryProperties::class.java to QueryProperties.PREFIX,
        QueryStateProperties::class.java to QueryStateProperties.PREFIX,
        ObservabilityProperties::class.java to ObservabilityProperties.PREFIX,
        DatasetBffProperties::class.java to DatasetBffProperties.PREFIX,
    )

    fun <T : Any> bind(environment: Environment, prefix: ConfigurationPropertyName, type: Class<T>): T =
        Binder.get(environment).bindOrCreate(
            prefix.toString(),
            Bindable.of(type).withBindRestrictions(Bindable.BindRestriction.NO_DIRECT_PROPERTY),
        )
}
