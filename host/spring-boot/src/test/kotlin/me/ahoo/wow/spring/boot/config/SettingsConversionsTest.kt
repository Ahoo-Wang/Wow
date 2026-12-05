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
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.query.QueryProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.context.properties.ConfigurationPropertiesBinding
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.convert.DurationStyle
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.convert.converter.Converter
import java.time.Duration

/**
 * Which conversions read a Wow setting (#7639): Spring Boot's alone, for the conditions, the environment
 * post-processors and the key check, which read before any bean exists; an application's converter reaches only the
 * host's `@ConfigurationProperties` beans, which Spring Boot binds with it.
 */
class SettingsConversionsTest {
    private val runner = ApplicationContextRunner().withUserConfiguration(ApplicationConverters::class.java)

    @Test
    fun `a value only an application's converter reads is refused by the key check, naming the rule`() {
        runner.withPropertyValues("wow.query.unbounded-timeout=soon").run { context ->
            context.startupFailure.assert().isNull()
            // The properties bean reads it with the application's converter.
            context.getBean(QueryProperties::class.java).unboundedTimeout.assert().isEqualTo(Duration.ofMinutes(1))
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
    fun `a value both read, differently, is read the converter's way by the properties beans alone, a known difference`() {
        runner.withPropertyValues("wow.cluster.forward-timeout=5", "wow.query.unbounded-timeout=5").run { context ->
            context.startupFailure.assert().isNull()
            // The beans: the application's converter, five minutes.
            context.getBean(WowProperties::class.java).cluster.forwardTimeout.assert().isEqualTo(Duration.ofMinutes(5))
            context.getBean(QueryProperties::class.java).unboundedTimeout.assert().isEqualTo(Duration.ofMinutes(5))
            // Every other reader, the conditions and the post-processors through WowProperties.of: Spring's, 5 ms.
            WowProperties.of(context.environment).cluster.forwardTimeout.assert().isEqualTo(Duration.ofMillis(5))
            ConfigurationKeys.of(javaClass.classLoader).refused(context.environment).assert().isEmpty()
        }
    }

    /** An application's converter of durations: `soon` is a minute, a bare number is minutes, else as Spring reads. */
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(WowProperties::class, QueryProperties::class)
    class ApplicationConverters {
        @Bean
        @ConfigurationPropertiesBinding
        fun minutes(): Converter<String, Duration> = Minutes()
    }

    class Minutes : Converter<String, Duration> {
        override fun convert(source: String): Duration = when {
            source == "soon" -> Duration.ofMinutes(1)
            source.all(Char::isDigit) -> Duration.ofMinutes(source.toLong())
            else -> DurationStyle.detectAndParse(source)
        }
    }
}
