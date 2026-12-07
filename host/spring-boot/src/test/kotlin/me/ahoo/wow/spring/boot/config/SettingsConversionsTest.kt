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
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.WowPropertiesConfiguration
import me.ahoo.wow.spring.boot.node.NodeService
import me.ahoo.wow.spring.boot.observability.ObservabilityAutoConfiguration
import me.ahoo.wow.spring.boot.observability.ObservabilityProperties
import me.ahoo.wow.spring.boot.query.QueryAutoConfiguration
import me.ahoo.wow.spring.boot.query.QueryProperties
import me.ahoo.wow.spring.boot.query.QueryStateProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.ConfigurationPropertiesBinding
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.convert.DurationStyle
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.convert.converter.Converter
import org.springframework.core.env.Environment
import java.time.Duration

/**
 * Which conversions read a Wow setting (#7639): Spring Boot's alone everywhere — the host's four properties beans
 * ([WowProperties], [QueryProperties], [QueryStateProperties], [ObservabilityProperties]), the conditions, the
 * environment post-processors and the key check alike. An application's `@ConfigurationPropertiesBinding` converters
 * never reach any of them.
 */
class SettingsConversionsTest {
    private val runner = ApplicationContextRunner()
        .withUserConfiguration(ApplicationConverters::class.java, HostPropertiesBeans::class.java)

    @Test
    fun `none of the four host properties classes carries ConfigurationProperties`() {
        WowPropertiesBinder.ROOTS.forEach { (type, _) ->
            type.isAnnotationPresent(ConfigurationProperties::class.java).assert()
                .describedAs("${type.simpleName} must bind through Binder.get, not @ConfigurationProperties")
                .isFalse()
        }
    }

    @Test
    fun `a value only an application's converter reads is refused by both the properties bean and the key check`() {
        runner.withPropertyValues("wow.query.unbounded-timeout=soon").run { context ->
            val startup = context.startupFailure
            startup.assert().isNotNull()
            causesOf(startup!!).any { it is BindException }.assert().isTrue()
        }
        ApplicationContextRunner()
            .withUserConfiguration(ApplicationConverters::class.java)
            .withPropertyValues("wow.query.unbounded-timeout=soon")
            .run { context ->
                val refusal = assertThrows<WowConfigurationException> {
                    ConfigurationKeys.of(javaClass.classLoader).check(context.environment)
                }
                refusal.message.assert().contains(
                    "Wow configuration values that cannot be read: wow.query.unbounded-timeout",
                    "Wow reads its settings with Spring Boot's conversions alone; an application's converters do not " +
                        "reach them.",
                )
            }
    }

    @Test
    fun `a value both conversions read differently is read Spring Boot's way by all four properties beans and every other reader`() {
        runner.withPropertyValues(
            "wow.cluster.forward-timeout=5",
            "wow.query.unbounded-timeout=5",
            "wow.query.state.min-version-wait=5",
            "wow.observability.enabled=true",
        ).run { context ->
            context.startupFailure.assert().isNull()
            // All four properties beans use Spring Boot's conversions (5 ms), ignoring the application converter (5 m).
            context.getBean(WowProperties::class.java).cluster.forwardTimeout.assert().isEqualTo(Duration.ofMillis(5))
            context.getBean(QueryProperties::class.java).unboundedTimeout.assert().isEqualTo(Duration.ofMillis(5))
            context.getBean(QueryStateProperties::class.java).minVersionWait.assert().isEqualTo(Duration.ofMillis(5))
            context.getBean(ObservabilityProperties::class.java).enabled.assert().isTrue()
            // Every other reader, the conditions, post-processors and key check, agrees.
            WowProperties.of(context.environment).cluster.forwardTimeout.assert().isEqualTo(Duration.ofMillis(5))
            ConfigurationKeys.of(javaClass.classLoader).refused(context.environment).assert().isEmpty()
        }
    }

    @Test
    fun `a custom boolean converter does not reach ObservabilityProperties either`() {
        runner.withPropertyValues("wow.observability.enabled=custom-off").run { context ->
            val startup = context.startupFailure
            startup.assert().isNotNull()
            causesOf(startup!!).any { it is BindException }.assert().isTrue()
        }
    }

    /** Wires all four properties beans through the host's own factory methods. */
    @Configuration(proxyBeanMethods = false)
    @Import(WowPropertiesConfiguration::class)
    class HostPropertiesBeans {
        @Bean
        fun wowQueryProperties(environment: Environment): QueryProperties =
            QueryAutoConfiguration().wowQueryProperties(environment)

        @Bean
        fun wowQueryStateProperties(environment: Environment): QueryStateProperties =
            NodeService().wowQueryStateProperties(environment)

        @Bean
        fun wowObservabilityProperties(environment: Environment): ObservabilityProperties =
            ObservabilityAutoConfiguration().wowObservabilityProperties(environment)
    }

    /** An application's converters: `soon` is 1m, bare numbers are minutes, `custom-off` is false. */
    @Configuration(proxyBeanMethods = false)
    class ApplicationConverters {
        @Bean
        @ConfigurationPropertiesBinding
        fun minutes(): Converter<String, Duration> = Minutes()

        @Bean
        @ConfigurationPropertiesBinding
        fun customBoolean(): Converter<String, Boolean> = CustomBoolean()
    }

    class Minutes : Converter<String, Duration> {
        override fun convert(source: String): Duration = when {
            source == "soon" -> Duration.ofMinutes(1)
            source.all(Char::isDigit) -> Duration.ofMinutes(source.toLong())
            else -> DurationStyle.detectAndParse(source)
        }
    }

    class CustomBoolean : Converter<String, Boolean> {
        override fun convert(source: String): Boolean = when (source) {
            "custom-off" -> false
            else -> source.toBooleanStrict()
        }
    }
}
