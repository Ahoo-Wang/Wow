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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.config.ConfigurationKeys
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.io.ByteArrayResource

/**
 * The internal port's permits as the host binds `wow.callers` (#7515): a variable writes `orderingservice`'s entry,
 * and `ordering-service` is refused until it has one of its own, which brackets keep apart from the variable's. The
 * configuration key check takes each way it is written.
 */
class CallerEntriesTest {
    private val variable = mapOf<String, Any>("WOW_CALLERS_ORDERINGSERVICE_COMMANDS_0" to "Checkout")

    private val keys = ConfigurationKeys.of(javaClass.classLoader)

    /** The permits the host gives the internal port from [yaml] and [variables], once the key check takes them. */
    private fun permitsOf(yaml: String, variables: Map<String, Any> = variable): CallPermits {
        val environment = StandardEnvironment()
        environment.propertySources.replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables),
        )
        YamlPropertySourceLoader().load("application.yaml", ByteArrayResource(yaml.toByteArray()))
            .forEach(environment.propertySources::addLast)
        keys.refused(environment).assert().describedAs(yaml).isEmpty()
        return NodeInternalPort.callPermits(WowProperties.of(environment))
    }

    private fun CallPermits.calls(service: String, command: String): Boolean =
        refusal(Caller(subject = "service:$service", service = true), "shop", "cart", command) == null

    private fun CallPermits.reads(service: String, model: String): Boolean =
        readRefusal(Caller(subject = "service:$service", service = true), model) == null

    @Test
    fun `a service with no entry of its own, beside a variable's entry under its name, is refused`() {
        val permits = permitsOf("wow:\n  http:\n    errors: {}\n")
        permits.refusal(Caller(subject = "service:ordering-service", service = true), "shop", "cart", "AddItem")
            .assert().isNotNull().contains("orderingservice", "wow.callers.ordering-service")
        permits.calls("orderingservice", "Checkout").assert().isTrue()
    }

    @Test
    fun `an entry of its own in brackets counts with no commands and no reads, apart from the variable's`() {
        listOf(
            "\"[ordering-service]\": {}",
            "\"[ordering-service]\":",
            "\"[ordering-service]\":\n      commands: []",
            "\"[ordering-service]\":\n      reads: []",
        ).forEach { entry ->
            val permits = permitsOf("wow:\n  callers:\n    $entry\n")
            permits.calls("ordering-service", "AddItem").assert().describedAs(entry).isTrue()
            permits.calls("orderingservice", "AddItem").assert().describedAs(entry).isFalse()
            permits.calls("orderingservice", "Checkout").assert().describedAs(entry).isTrue()
        }
    }

    @Test
    fun `an entry that lists nothing shuts no service out, written by a variable or in a file`() {
        listOf(
            permitsOf("wow:\n  http:\n    errors: {}\n", mapOf("WOW_CALLERS_ORDERINGSERVICE_COMMANDS" to "")),
            permitsOf("wow:\n  callers:\n    orderingservice: {}\n", emptyMap()),
        ).forEach { permits ->
            permits.calls("ordering-service", "AddItem").assert().isTrue()
            permits.reads("ordering-service", "shop.cart.snapshot").assert().isTrue()
        }
    }

    @Test
    fun `an entry in brackets with a dot and a capital lists its own calls and reads, and is the others' spelling`() {
        val permits = permitsOf(
            "wow:\n  callers:\n    \"[Ordering.Service]\":\n      commands: [Checkout]\n      reads: [shop.cart.events]\n",
            emptyMap(),
        )
        permits.calls("Ordering.Service", "Checkout").assert().isTrue()
        permits.calls("Ordering.Service", "AddItem").assert().isFalse()
        permits.reads("Ordering.Service", "shop.cart.events").assert().isTrue()
        permits.reads("Ordering.Service", "shop.cart.snapshot").assert().isFalse()
        permits.calls("ordering-service", "Checkout").assert().isFalse()
        permits.readRefusal(Caller(subject = "service:ordering-service", service = true), "shop.cart.events")
            .assert().isNotNull().contains("Ordering.Service", "wow.callers.ordering-service")
    }

    @Test
    fun `two services so named take their own entries in brackets`() {
        val permits = permitsOf(
            "wow:\n  callers:\n    \"[ordering-service]\": {}\n    \"[orderingservice]\":\n      commands: [Checkout]\n",
            emptyMap(),
        )
        permits.calls("ordering-service", "AddItem").assert().isTrue()
        permits.calls("orderingservice", "AddItem").assert().isFalse()
        permits.calls("orderingservice", "Checkout").assert().isTrue()
        permits.calls("Ordering-Service", "AddItem").assert().isFalse()
    }

    private fun warnings(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(CallPermits::class.java.name) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    @Test
    fun `a bracketed entry beside a variable sharing its binding form warns at startup`() {
        lateinit var permits: CallPermits
        val warned = warnings {
            permits = permitsOf("wow:\n  callers:\n    \"[ordering-service]\": {}\n")
        }
        warned.assert().hasSize(1)
        warned.single().assert().contains("[ordering-service, orderingservice]", "unbracketed")
        permits.calls("ordering-service", "AddItem").assert().isTrue()
        permits.calls("orderingservice", "Checkout").assert().isTrue()
        permits.calls("orderingservice", "AddItem").assert().isFalse()
    }

    @Test
    fun `distinct caller entries log no binding-form collision warning`() {
        val warned = warnings {
            permitsOf(
                "wow:\n  callers:\n    ordering-service:\n      commands: [Checkout]\n" +
                    "    billing-service:\n      commands: [Pay]\n",
                emptyMap(),
            )
        }
        warned.assert().isEmpty()
    }
}
