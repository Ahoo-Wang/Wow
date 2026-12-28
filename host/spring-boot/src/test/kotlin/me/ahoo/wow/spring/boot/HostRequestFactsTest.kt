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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spring.boot.http.ForwardHeadersEnvironmentPostProcessor
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.PropertySource

/**
 * The default request facts of the public port as a host serves them: `remote_ip` is the connection's
 * peer address by default, since the host makes `server.request.header.forwarded.strategy` `none` unless the
 * application opts in to `web-server` behind a trusted gateway (not `framework`, under which CoSec does not start) or
 * sets the deprecated `server.forward-headers-strategy`; each fact is capped (review S-10).
 */
class HostRequestFactsTest {
    private val facts = mapOf("User-Agent" to "bank-app/1.0", "X-Forwarded-For" to "203.0.113.9")

    private fun Host.opened(headers: Map<String, String> = facts): Map<String, String> {
        post("/bank/account/open-account", """{"owner":"gina"}""", headers).status.assert().isEqualTo(200)
        return decided.headers.last()
    }

    @Test
    fun `a command records the user agent and the connection's address by default`() {
        startHost().use { host ->
            ForwardHeadersEnvironmentPostProcessor.inEffect(host.context.environment)
                .assert().isEqualTo("server.request.header.forwarded.strategy=none")
            host.context.environment.getProperty("server.forward-headers-strategy").assert().isNull()
            val headers = host.opened()
            headers["user_agent"].assert().isEqualTo("bank-app/1.0")
            headers["remote_ip"].assert().isEqualTo("127.0.0.1")
        }
    }

    @Test
    fun `a host that says web-server records the client the gateway forwarded for`() {
        startHost("server.request.header.forwarded.strategy" to "web-server").use { host ->
            ForwardHeadersEnvironmentPostProcessor.inEffect(host.context.environment)
                .assert().isEqualTo("server.request.header.forwarded.strategy=web-server")
            host.opened()["remote_ip"].assert().isEqualTo("203.0.113.9")
        }
    }

    @Test
    fun `a host that says none under the deprecated key starts, and records the connection's address`() {
        // The key through Spring Boot 4.1: the host sets the new one beside it, which Spring Boot refuses to start with.
        startHost("server.forward-headers-strategy" to "none").use { host ->
            ForwardHeadersEnvironmentPostProcessor.inEffect(host.context.environment).assert().isEqualTo(
                "server.forward-headers-strategy=none (deprecated in Spring Boot 4.2: set " +
                    "server.request.header.forwarded.strategy, where native is web-server)",
            )
            host.opened()["remote_ip"].assert().isEqualTo("127.0.0.1")
        }
    }

    @Test
    fun `a host that says native under the deprecated key records the client the gateway forwarded for`() {
        startHost("server.forward-headers-strategy" to "native").use { host ->
            host.context.environment.getProperty("server.request.header.forwarded.strategy").assert().isNull()
            host.opened()["remote_ip"].assert().isEqualTo("203.0.113.9")
        }
    }

    @Test
    fun `a fact longer than the cap is cut to it (S-10)`() {
        startHost().use { host ->
            val agent = "a".repeat(MAX_FACT_LENGTH + 100)
            host.opened(mapOf("User-Agent" to agent))["user_agent"].assert().isEqualTo(agent.take(MAX_FACT_LENGTH))
        }
    }

    @Test
    fun `a host with client facts off records neither (D267)`() {
        startHost("wow.http.client-facts.enabled" to false).use { host ->
            val headers = host.opened()
            headers.containsKey("user_agent").assert().isFalse()
            headers.containsKey("remote_ip").assert().isFalse()
        }
    }

    private fun clientAddressLog(
        vararg properties: Pair<String, Any>,
        sources: List<Class<*>> = listOf(HostTestApp::class.java, AnonymousCallers::class.java),
        onHost: (Host) -> Unit = {},
    ): ILoggingEvent {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        var logger: Logger? = null
        try {
            val context = SpringApplicationBuilder(*sources.toTypedArray())
                .properties(hostProperties + properties.toMap())
                .initializers({
                    logger = (LoggerFactory.getLogger(WowAutoConfiguration::class.java) as Logger).also {
                        it.addAppender(appender)
                    }
                })
                .run()
            Host(context).use(onHost)
        } finally {
            logger?.detachAppender(appender)
            appender.stop()
        }
        return appender.list.single { it.formattedMessage.startsWith("The public port reads the client's address") }
    }

    @Configuration(proxyBeanMethods = false)
    @PropertySource("classpath:forward-headers-web-server.properties")
    class WebServerPropertySource

    @Configuration(proxyBeanMethods = false)
    @PropertySource("classpath:forward-headers-none.properties")
    class NonePropertySource

    @Configuration(proxyBeanMethods = false)
    @PropertySource("classpath:forward-headers-deprecated.properties")
    class DeprecatedPropertySource

    /**
     * The startup line of a deployed host whose strategy [source]'s `@PropertySource` alone sets, once the host has
     * been seen to run by [strategy] and to record [remoteIp].
     */
    private fun propertySourceLog(source: Class<*>, strategy: String, remoteIp: String): ILoggingEvent =
        clientAddressLog(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            sources = listOf(HostTestApp::class.java, AnonymousCallers::class.java, source),
        ) { host ->
            ForwardHeadersEnvironmentPostProcessor.inEffect(host.context.environment).assert().startsWith(strategy)
            host.opened()["remote_ip"].assert().isEqualTo(remoteIp)
        }

    @Test
    fun `outside development, the host's default forwarded-header strategy logs a WARN (#10494)`() {
        val event = clientAddressLog(NO_DEVELOPMENT, "wow.backend" to "memory")
        event.level.assert().isEqualTo(Level.WARN)
        event.formattedMessage.assert().contains(
            "host's default",
            "server.request.header.forwarded.strategy=none",
            "server.request.header.forwarded.strategy=web-server",
            "server.request.header.forwarded.strategy=none explicitly",
        )
    }

    @Test
    fun `a PropertySource that says web-server wins over the host's default (#10494)`() {
        val event = propertySourceLog(
            WebServerPropertySource::class.java,
            strategy = "server.request.header.forwarded.strategy=web-server",
            remoteIp = "203.0.113.9",
        )
        event.level.assert().isEqualTo(Level.INFO)
        event.formattedMessage.assert().contains("must overwrite X-Forwarded-For")
    }

    @Test
    fun `a PropertySource that says none is explicit, and logs INFO (#10494)`() {
        val event = propertySourceLog(
            NonePropertySource::class.java,
            strategy = "server.request.header.forwarded.strategy=none",
            remoteIp = "127.0.0.1",
        )
        event.level.assert().isEqualTo(Level.INFO)
        event.formattedMessage.contains("host's default").assert().isFalse()
    }

    @Test
    fun `a PropertySource that sets the deprecated key starts, and wins over the host's default (#10494)`() {
        // Spring Boot reads both keys while it processes the configuration classes, and refuses to start with both.
        val event = propertySourceLog(
            DeprecatedPropertySource::class.java,
            strategy = "server.forward-headers-strategy=native (deprecated",
            remoteIp = "203.0.113.9",
        )
        event.level.assert().isEqualTo(Level.INFO)
        event.formattedMessage.assert().contains("must overwrite X-Forwarded-For")
    }

    @Test
    fun `with client facts off, web-server still says the gateway must overwrite the header (#10494)`() {
        val event = clientAddressLog(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            "wow.http.client-facts.enabled" to false,
            "server.request.header.forwarded.strategy" to "web-server",
        )
        event.level.assert().isEqualTo(Level.INFO)
        event.formattedMessage.assert().contains("must overwrite X-Forwarded-For")
    }

    @Test
    fun `explicit strategy, client facts off, or development profile logs INFO instead of WARN (#10494)`() {
        clientAddressLog(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            "server.request.header.forwarded.strategy" to "web-server",
        ).level.assert().isEqualTo(Level.INFO)

        clientAddressLog(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            "server.request.header.forwarded.strategy" to "none",
        ).level.assert().isEqualTo(Level.INFO)

        clientAddressLog(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            "server.forward-headers-strategy" to "none",
        ).level.assert().isEqualTo(Level.INFO)

        clientAddressLog(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            "wow.http.client-facts.enabled" to false,
        ).also { event ->
            event.level.assert().isEqualTo(Level.INFO)
            event.formattedMessage.assert().contains(
                "connection peer address; client facts disabled by wow.http.client-facts.enabled=false",
            )
            event.formattedMessage.contains("permanently records").assert().isFalse()
        }

        clientAddressLog(sources = listOf(HostTestApp::class.java))
            .level.assert().isEqualTo(Level.INFO)
    }
}

/** The cap of a request fact, `RequestHeaders.MAX_FACT_LENGTH` of the edge. */
private const val MAX_FACT_LENGTH = 512
