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
import me.ahoo.wow.spring.boot.config.ConfigurationKeys
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.io.ByteArrayResource
import java.time.Duration

/**
 * The two readers of the host's settings agree (#7663): the bean Spring binds (`@ConfigurationProperties("wow")`) and
 * [WowProperties.of], which conditions and environment post-processors call before the beans exist. Neither reads a
 * value at `wow` itself, so a file's `wow:` with nothing after it, or `wow: {}`, hides no variable from either.
 */
class WowPropertiesReadersTest {
    /** The bean as Spring binds it, with its own binder. */
    @EnableConfigurationProperties(WowProperties::class)
    class Bound

    /**
     * Runs [read] with the bean and [WowProperties.of] over an environment of [variables], as the operating system
     * gives them, and the application's [yaml] file.
     */
    private fun readers(
        yaml: String,
        variables: Map<String, Any>,
        read: (bean: WowProperties, environment: ConfigurableEnvironment) -> Unit,
    ) {
        ApplicationContextRunner()
            .withInitializer { context ->
                val sources = context.environment.propertySources
                val name = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
                sources.replace(name, SystemEnvironmentPropertySource(name, variables))
                YamlPropertySourceLoader().load("application.yaml", ByteArrayResource(yaml.toByteArray()))
                    .forEach(sources::addLast)
            }
            .withUserConfiguration(Bound::class.java)
            .run { context -> read(context.getBean(WowProperties::class.java), context.environment) }
    }

    @Test
    fun `an empty wow in a file hides no variable from either reader, and the key check passes`() {
        listOf("wow:\n", "wow: {}\n").forEach { yaml ->
            readers(yaml, mapOf("WOW_CLUSTER_FORWARDTIMEOUT" to "7s")) { bean, environment ->
                bean.cluster.forwardTimeout.assert().describedAs(yaml).isEqualTo(Duration.ofSeconds(7))
                WowProperties.of(environment).cluster.forwardTimeout.assert().describedAs(yaml)
                    .isEqualTo(Duration.ofSeconds(7))
                WowProperties.ofOrNull(environment)?.cluster?.forwardTimeout.assert().describedAs(yaml)
                    .isEqualTo(Duration.ofSeconds(7))
                ConfigurationKeys.of(javaClass.classLoader).refused(environment).assert().describedAs(yaml).isEmpty()
            }
        }
    }

    @Test
    fun `a value at wow itself is read by neither reader, each taking the defaults`() {
        readers("wow: x\n", emptyMap()) { bean, environment ->
            bean.cluster.forwardTimeout.assert().isNull()
            WowProperties.of(environment).cluster.forwardTimeout.assert().isNull()
            WowProperties.ofOrNull(environment).assert().isNotNull()
        }
        // The variable WOW, or wow, another tool's: neither reader reads it, and the key check leaves it alone.
        listOf("WOW", "wow").forEach { variable ->
            readers("", mapOf(variable to "x")) { bean, environment ->
                bean.cluster.forwardTimeout.assert().describedAs(variable).isNull()
                WowProperties.of(environment).cluster.forwardTimeout.assert().describedAs(variable).isNull()
                WowProperties.ofOrNull(environment).assert().describedAs(variable).isNotNull()
                val refused = ConfigurationKeys.of(javaClass.classLoader).refused(environment)
                refused.assert().describedAs(variable).isEmpty()
            }
        }
    }
}
