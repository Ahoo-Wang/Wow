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

package me.ahoo.wow.test.server

import me.ahoo.wow.spring.boot.WowProperties
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.CommandLinePropertySource
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import java.lang.annotation.Inherited

/**
 * Explicitly opts a Spring Boot test (`@SpringBootTest`, `@ActiveProfiles("test")`, etc.) into Wow's in-memory
 * backend and in-memory topic transport without modifying `wow.dev-profiles` in `application-test.yaml` or
 * activating the `dev` profile.
 *
 * When present on a test class (or meta-annotation / superclass / enclosing class), Spring TestContext applies
 * [WowTestInMemoryInitializer] to that test's environment alone: it admits the test's active (or default) profiles in
 * `wow.dev-profiles`, selects `wow.backend=memory` and `wow.transport=memory`, binds the internal port on a random
 * loopback port, and uses short shutdown timeouts. Tests without this annotation—and production deployments using
 * `wow-spring-boot`—keep the fail-closed `wow.dev-profiles` default (`dev`, `local`).
 *
 * Explicit test-level properties (`@SpringBootTest(properties = ...)`, `@TestPropertySource`,
 * `@DynamicPropertySource`) still take precedence over `@WowTestInMemory`.
 *
 * ```kotlin
 * @SpringBootTest(classes = [BankServer::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
 * @ActiveProfiles("test")
 * @WowTestInMemory
 * class BankServiceTest
 * ```
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Inherited
@MustBeDocumented
annotation class WowTestInMemory

/**
 * Explicit [ApplicationContextInitializer] that configures a test's Spring [ConfigurableEnvironment] for Wow's
 * in-memory mode, admitting the environment's active (or default) profiles in `wow.dev-profiles` alongside any
 * profiles already configured there.
 *
 * Applied automatically by [@WowTestInMemory][WowTestInMemory] and [wowInMemoryServer], and usable directly with
 * `SpringApplicationBuilder(...).initializers(WowTestInMemoryInitializer())` or
 * `@ContextConfiguration(initializers = [WowTestInMemoryInitializer::class])`.
 */
class WowTestInMemoryInitializer : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(applicationContext: ConfigurableApplicationContext) {
        apply(applicationContext.environment)
    }

    companion object {
        /** The name of the property source [apply] registers on the test's environment. */
        const val PROPERTY_SOURCE_NAME: String = "wowTestInMemory"

        private const val DEV_PROFILES = "wow.dev-profiles"
        private const val BACKEND = "wow.backend"
        private const val TRANSPORT = "wow.transport"
        private const val MEMORY = "memory"
        private const val INTERNAL_PORT = "wow.internal.port"
        private const val INTERNAL_HOST = "wow.internal.host"
        private const val LOOPBACK = "127.0.0.1"
        private const val DRAIN_TIMEOUT = "wow.cluster.drain-timeout"
        private const val STOP_TIMEOUT = "wow.subscription.stop-timeout"
        private const val CHECKPOINT_INTERVAL = "wow.subscription.checkpoint-interval"
        private const val INLINED_PROPERTIES = "Inlined Test Properties"

        /**
         * Registers the [PROPERTY_SOURCE_NAME] property source on [environment] with Wow's in-memory backend,
         * in-memory topic transport, ephemeral loopback internal port, short shutdown timeouts, and the environment's
         * active (or default) profiles added to `wow.dev-profiles`.
         *
         * Inserted before `systemProperties` when present (else after `commandLineArgs` or `Inlined Test Properties`)
         * so explicit test overrides (`@DynamicPropertySource`, `@SpringBootTest(properties = ...)`,
         * `@TestPropertySource`, `wowInMemoryServer(properties = ...)`) take precedence, while still overriding
         * `application.yaml` / `application-<profile>.yaml`.
         */
        @JvmStatic
        fun apply(environment: ConfigurableEnvironment) {
            val sources = environment.propertySources
            sources.remove(PROPERTY_SOURCE_NAME)
            val existing = (WowProperties.ofOrNull(environment) ?: WowProperties()).devProfiles
            val effective = environment.activeProfiles.ifEmpty { environment.defaultProfiles }.toList()
            val devProfiles = LinkedHashSet<String>(existing).apply { addAll(effective) }
            val values = mapOf<String, Any>(
                DEV_PROFILES to devProfiles.joinToString(","),
                BACKEND to MEMORY,
                TRANSPORT to MEMORY,
                INTERNAL_PORT to 0,
                INTERNAL_HOST to LOOPBACK,
                DRAIN_TIMEOUT to "1s",
                STOP_TIMEOUT to "2s",
                CHECKPOINT_INTERVAL to "100ms",
            )
            val source = MapPropertySource(PROPERTY_SOURCE_NAME, values)
            val commandLine = CommandLinePropertySource.COMMAND_LINE_PROPERTY_SOURCE_NAME
            val systemProperties = StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME
            when {
                sources.contains(systemProperties) -> sources.addBefore(systemProperties, source)
                sources.contains(commandLine) -> sources.addAfter(commandLine, source)
                sources.contains(INLINED_PROPERTIES) -> sources.addAfter(INLINED_PROPERTIES, source)
                else -> sources.addFirst(source)
            }
        }
    }
}
