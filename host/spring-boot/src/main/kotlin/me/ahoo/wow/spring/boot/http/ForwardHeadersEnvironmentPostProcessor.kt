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

package me.ahoo.wow.spring.boot.http

import io.github.oshai.kotlinlogging.KLogger
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.Environment
import org.springframework.core.env.MapPropertySource

/**
 * Controls how the public port reads forwarded headers: the host sets Spring Boot's
 * `server.request.header.forwarded.strategy` to `none` by default so a directly reached node (no gateway, a
 * port-forward, or a misrouted Service) records the connection peer address in `remote_ip` and cannot have client
 * `X-Forwarded-For` spoofed into event streams. Services behind a trusted gateway that overwrites `X-Forwarded-For`
 * opt in with `server.request.header.forwarded.strategy=web-server` (not `framework`: CoSec does not start under
 * Spring's forwarded-header transformer, which the client address cannot be read safely through, CoSec's `PIP-16`;
 * under `web-server` CoSec reads `X-Forwarded-For` itself, one proxy deep by default).
 *
 * Whatever the application sets wins under either key: Spring Boot 4.2's `server.request.header.forwarded.strategy`,
 * or the deprecated `server.forward-headers-strategy` it replaces (`native` is `web-server`), in any spelling Spring
 * binds, an environment variable's too, and from a `@PropertySource` ([ForwardHeadersDefaultInitializer]). The host
 * then sets neither, since Spring Boot does not start with both. The host logs the strategy in effect when it starts
 * ([inEffect]).
 */
internal class ForwardHeadersEnvironmentPostProcessor : EnvironmentPostProcessor {
    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        if (set(environment).isNotEmpty()) {
            return
        }
        environment.propertySources.addLast(MapPropertySource(SOURCE, mapOf(STRATEGY to DEFAULT)))
    }

    companion object {
        /** Spring Boot 4.2's key for how the server reads the forwarded headers. */
        const val STRATEGY: String = "server.request.header.forwarded.strategy"

        /** The key [STRATEGY] replaces, deprecated in Spring Boot 4.2, which still reads it. */
        const val DEPRECATED_STRATEGY: String = "server.forward-headers-strategy"
        const val DEFAULT: String = "none"
        const val SOURCE: String = "wowForwardHeaders"

        /** The keys of the strategy [environment] sets, as `key=value`, the deprecated one last. */
        fun set(environment: Environment): List<String> {
            val binder = Binder.get(environment)
            return listOf(STRATEGY, DEPRECATED_STRATEGY).mapNotNull { key ->
                binder.bind(key, String::class.java).orElse(null)?.let { "$key=$it" }
            }
        }

        /**
         * The strategy in effect, as `key=value`: the application's, under the key it set, or the host's default.
         * A deprecated key says so, and names the key that replaces it.
         */
        fun inEffect(environment: Environment): String = set(environment).joinToString(", ").let { strategy ->
            if (strategy.startsWith(DEPRECATED_STRATEGY)) {
                "$strategy (deprecated in Spring Boot 4.2: set $STRATEGY, where native is web-server)"
            } else {
                strategy
            }
        }

        /**
         * Whether [environment] relies on the host's default `none` strategy: the [SOURCE] property source is present
         * and no higher-precedence property source before it binds [STRATEGY] or [DEPRECATED_STRATEGY].
         */
        fun isDefault(environment: Environment): Boolean {
            if (environment !is ConfigurableEnvironment || !environment.propertySources.contains(SOURCE)) {
                return false
            }
            val higherPrecedence = environment.propertySources.takeWhile { it.name != SOURCE }
            val binder = Binder(ConfigurationPropertySources.from(higherPrecedence))
            return listOf(STRATEGY, DEPRECATED_STRATEGY).none { key ->
                binder.bind(key, String::class.java).orElse(null) != null
            }
        }

        /**
         * Logs to [logger] how the public port reads client addresses ([clientAddressNotice]): at `WARN` when a node
         * outside [development] records them under the host's default, at `INFO` otherwise.
         */
        fun logClientAddressNotice(
            logger: KLogger,
            environment: Environment,
            development: DevelopmentMode,
            clientFactsEnabled: Boolean,
        ) {
            val warnDefault = !development.active && clientFactsEnabled && isDefault(environment)
            val notice = clientAddressNotice(environment, warnDefault, clientFactsEnabled)
            if (warnDefault) {
                logger.warn { notice }
            } else {
                logger.info { notice }
            }
        }

        /**
         * Startup log line summarizing how the public port reads client addresses under [environment]. With client
         * facts off no event records an address, but CoSec still reads `X-Forwarded-For` under `web-server`: the
         * gateway must overwrite it all the same.
         */
        fun clientAddressNotice(
            environment: Environment,
            warnDefault: Boolean = false,
            clientFactsEnabled: Boolean = true,
        ): String {
            val strategy = inEffect(environment)
            return when {
                warnDefault ->
                    "The public port reads the client's address with the host's default $strategy " +
                        "(connection peer address; behind a gateway this permanently records the gateway's address " +
                        "in the event log): set $STRATEGY=web-server behind a trusted gateway that overwrites " +
                        "X-Forwarded-For, or set $STRATEGY=none explicitly for a directly reached service."

                !strategy.contains("=none", ignoreCase = true) ->
                    "The public port reads the client's address with $strategy: " +
                        "the gateway in front of it must overwrite X-Forwarded-For."

                clientFactsEnabled ->
                    "The public port reads the client's address with $strategy (connection peer address; set " +
                        "$STRATEGY=web-server behind a trusted gateway)."

                else ->
                    "The public port reads the client's address with $strategy (connection peer address; " +
                        "client facts disabled by wow.http.client-facts.enabled=false)."
            }
        }
    }
}

/**
 * Ranks the host's default strategy below the application's `@PropertySource`s, which Spring adds behind every source
 * already there as it processes the configuration classes: takes the default out of the environment before that, and
 * puts it back after it, before any bean is created, unless a source sets either key by then.
 *
 * Taking it out only afterwards is too late: in the same step Spring Boot's condition on its forwarded-header
 * transformer reads the strategy, and refuses to start when both keys are set. That condition treats an unset strategy
 * as it does `none`.
 */
internal class ForwardHeadersDefaultInitializer : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(applicationContext: ConfigurableApplicationContext) {
        val environment = applicationContext.environment
        val default = environment.propertySources.remove(ForwardHeadersEnvironmentPostProcessor.SOURCE) ?: return
        applicationContext.addBeanFactoryPostProcessor {
            if (ForwardHeadersEnvironmentPostProcessor.set(environment).isEmpty()) {
                environment.propertySources.addLast(default)
            }
        }
    }
}
