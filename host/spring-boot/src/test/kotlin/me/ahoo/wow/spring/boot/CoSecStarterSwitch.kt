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

import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata
import org.springframework.context.EnvironmentAware
import org.springframework.core.env.Environment

/**
 * CoSec's starter is on the tests' class path for the tests that run the real CoSec, which set [PROPERTY]. Its
 * auto-configurations stay out of every other context of these tests, as in an application that has wow-cosec and
 * CoSec's WebFlux module alone. Listed in the tests' `META-INF/spring.factories`.
 */
class CoSecStarterSwitch : AutoConfigurationImportFilter, EnvironmentAware {
    private var on = false

    override fun setEnvironment(environment: Environment) {
        on = environment.getProperty(PROPERTY).toBoolean()
    }

    override fun match(
        autoConfigurationClasses: Array<out String?>,
        autoConfigurationMetadata: AutoConfigurationMetadata,
    ): BooleanArray = BooleanArray(autoConfigurationClasses.size) { index ->
        on || autoConfigurationClasses[index]?.startsWith(STARTER_PACKAGE) != true
    }

    companion object {
        const val PROPERTY: String = "test.cosec.starter"
        private const val STARTER_PACKAGE = "me.ahoo.cosec.spring.boot."
    }
}
