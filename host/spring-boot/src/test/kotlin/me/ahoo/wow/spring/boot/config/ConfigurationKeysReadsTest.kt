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
import me.ahoo.wow.spring.boot.node.WaitProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.PropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment
import java.net.URLClassLoader
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * What the configuration key check takes as read (#7515), against what Spring's binder does with it: a value that
 * converts to none, a key of the metadata outside `wow`, and a value at the name of settings the binder builds from the
 * keys under it.
 */
class ConfigurationKeysReadsTest {
    private val keys = ConfigurationKeys.of(javaClass.classLoader)

    /** An environment of [variables], as the operating system gives them, over the application's [files]. */
    private fun environment(
        variables: Map<String, String> = emptyMap(),
        files: Map<String, String> = emptyMap(),
    ) = MockEnvironment().apply {
        propertySources.addFirst(
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables),
        )
        propertySources.addLast(MapPropertySource("application.yaml", files))
    }

    /** The host's configuration as Spring binds it from [environment]. */
    private fun bound(environment: MockEnvironment): WowProperties =
        Binder.get(environment).bind(WowProperties.PREFIX, WowProperties::class.java).orElseGet { WowProperties() }

    @Test
    fun `a key whose value converts to no value is read, in a file and as a variable, and its default applies`() {
        // A key left blank in a file, an empty variable, a placeholder whose default is empty.
        val environment = environment(
            mapOf("WOW_WAIT_MAXTIMEOUT" to ""),
            mapOf("wow.cluster.forward-timeout" to "", "wow.ddl" to "\${DDL:}"),
        )
        val properties = bound(environment)
        properties.wait.maxTimeout.assert().isEqualTo(WaitProperties().maxTimeout)
        properties.cluster.forwardTimeout.assert().isNull()
        properties.ddl.assert().isEqualTo(WowProperties().ddl)
        keys.refused(environment).assert().isEmpty()
        // A mistyped key stays unknown, blank or not.
        keys.unknown(environment(mapOf("WOW_WAIT_MAXTIMOUT" to ""), mapOf("wow.cluster.forward-timout" to "")))
            .assert().containsExactlyInAnyOrder("WOW_WAIT_MAXTIMOUT", "wow.cluster.forward-timout")
    }

    /** A property source that records every name asked of it. */
    private class Recording : PropertySource<Any>("recording", Any()) {
        val asked = mutableListOf<String>()

        override fun getProperty(name: String): Any? {
            asked += name
            return null
        }
    }

    @Test
    fun `only the keys under wow of the metadata on the class path are bound`(@TempDir directory: Path) {
        val metadata = directory.resolve(ConfigurationKeys.METADATA).apply { parent.createDirectories() }
        val properties = listOf(
            """{"name": "server.port", "type": "java.lang.Integer"}""",
            """{"name": "spring.application.name", "type": "java.lang.String"}""",
            """{"name": "wow.acme.zone", "type": "java.lang.String"}""",
        )
        metadata.writeText("""{"properties": [${properties.joinToString()}]}""")
        val keys = ConfigurationKeys.of(URLClassLoader(arrayOf(directory.toUri().toURL()), null))
        val recording = Recording()
        val environment = environment(files = mapOf("wow.acme.zone" to "a", "server.port" to "x")).apply {
            propertySources.addFirst(recording)
        }
        keys.refused(environment).assert().isEmpty()
        recording.asked.assert().contains("wow.acme.zone")
        recording.asked.filterNot { it.startsWith("wow.") }.assert().isEmpty()
    }

    @Test
    fun `a value where settings go is refused, also when the binder builds the settings from the keys under it`() {
        // The binder builds the peer from the file's timeout and passes the variable's value over.
        val over = environment(mapOf("WOW_PEERS_ORDERING" to "http://x"), mapOf("wow.peers.ordering.timeout" to "5s"))
        bound(over).peers.getValue("ordering").let { peer ->
            peer.timeout.assert().isEqualTo(Duration.ofSeconds(5))
            peer.url.assert().isNull()
        }
        keys.refused(over).assert().containsExactly("WOW_PEERS_ORDERING")
        assertThrows<WowConfigurationException> { keys.check(over) }.message.assert()
            .contains("WOW_PEERS_ORDERING (", "a value where settings go: set the keys under wow.peers.ordering")
            .doesNotContain("Unknown Wow configuration keys")
        // A file's value beside a variable's setting, and a map's value beside its entries.
        val beside = environment(mapOf("WOW_PEERS_ORDERING_TIMEOUT" to "5s"), mapOf("wow.peers.ordering" to "http://x"))
        keys.refused(beside).assert().containsExactly("wow.peers.ordering")
        val map = environment(files = mapOf("wow.kafka.properties" to "x", "wow.kafka.properties.linger.ms" to "5"))
        keys.refused(map).assert().containsExactly("wow.kafka.properties")
        // An empty value there is none: beside a map's entries it is passed over; for settings, Spring takes their
        // defaults, so nothing reads the keys under it.
        keys.refused(environment(files = mapOf("wow.kafka.properties" to "", "wow.kafka.properties.linger.ms" to "5")))
            .assert().isEmpty()
        val empty = environment(files = mapOf("wow.peers.ordering" to "", "wow.peers.ordering.timeout" to "5s"))
        bound(empty).peers.getValue("ordering").timeout.assert().isNull()
        keys.refused(empty).assert().containsExactly("wow.peers.ordering.timeout")
        // A list's whole value under another source's elements is overridden.
        val list = environment(
            mapOf("WOW_CALLERS_BASKET_COMMANDS_0" to "shop.cart.Add"),
            mapOf("wow.callers.basket.commands" to "shop.cart.Remove"),
        )
        bound(list).callers.getValue("basket").commands.assert().containsExactly("shop.cart.Add")
        keys.refused(list).assert().isEmpty()
    }
}
