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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.WowProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment

/**
 * The variables Kubernetes gives a pod for each Service of its namespace (`enableServiceLinks`, on by default), as
 * the kubelet writes them (`envvars.FromServices`), against the configuration key check (#7515): a Service named
 * `wow-<group>` gives variables named for a Wow group, which nothing reads.
 */
class ServiceLinksTest {
    private val keys = ConfigurationKeys.of(javaClass.classLoader)

    private fun environment(variables: Map<String, String>) = MockEnvironment().apply {
        propertySources.addFirst(
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables),
        )
    }

    /** The variables of a Service [name] of cluster IP [ip], whose first port is the first of [ports]. */
    private fun service(name: String, ip: String, vararg ports: Port): Map<String, String> {
        val prefix = name.uppercase().replace('-', '_')
        val host = if (ip.contains(':')) "[$ip]" else ip
        val first = ports.first()
        return buildMap {
            put("${prefix}_SERVICE_HOST", ip)
            put("${prefix}_SERVICE_PORT", "${first.number}")
            put("${prefix}_PORT", "${first.protocol.lowercase()}://$host:${first.number}")
            ports.forEach { port ->
                port.name?.let { put("${prefix}_SERVICE_PORT_${it.uppercase().replace('-', '_')}", "${port.number}") }
                val link = "${prefix}_PORT_${port.number}_${port.protocol}"
                put(link, "${port.protocol.lowercase()}://$host:${port.number}")
                put("${link}_PROTO", port.protocol.lowercase())
                put("${link}_PORT", "${port.number}")
                put("${link}_ADDR", ip)
            }
        }
    }

    private class Port(val number: Int, val protocol: String = "TCP", val name: String? = null)

    @Test
    fun `a Service's variables of one port, of several, named, of UDP or on IPv6 are left alone, and logged once`() {
        val variables = service("wow-kafka", "10.96.0.12", Port(9092, name = "broker"), Port(9093, name = "controller")) +
            service("wow-cosec", "fd00:10:96::a", Port(8080)) +
            service("wow-clickhouse-native", "10.96.0.13", Port(9000), Port(8123, "UDP", "http-dns"))
        val environment = environment(variables)
        val logger = LoggerFactory.getLogger(ConfigurationKeys::class.java) as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            keys.check(environment)
        } finally {
            logger.detachAppender(lines)
        }
        keys.unknown(environment).assert().isEmpty()
        val logged = lines.list.map { it.formattedMessage }.filter { it.contains("Kubernetes") }
        logged.assert().hasSize(1)
        logged.single().assert().contains(
            "wow-kafka",
            "wow-cosec",
            "wow-clickhouse-native",
            "WOW_KAFKA_PORT_9093_TCP_ADDR"
        )
    }

    @Test
    fun `a Service's group is told whatever order its variables come in`() {
        val links = service("wow-kafka", "10.96.0.12", Port(9092), Port(9093))
        // The environment lists the second port's variables first: the first port is still the one _SERVICE_PORT says.
        val reordered = LinkedHashMap(links.filterKeys { it.contains("9093") }).apply { putAll(links) }
        reordered.keys.first().assert().contains("9093")
        ServiceLinks.of(reordered).variables.assert().isEqualTo(links.keys)
        keys.unknown(environment(reordered)).assert().isEmpty()
    }

    @Test
    fun `a Service named wow gives variables under the group service and under none, all left alone`() {
        val environment = environment(service("wow", "10.96.0.5", Port(9090)))
        Binder.get(environment).bind(WowProperties.PREFIX, WowProperties::class.java).orElse(null)?.service.assert()
            .isNull()
        keys.unknown(environment).assert().isEmpty()
    }

    @Test
    fun `a variable of a link's shape whose value does not agree is configuration, its group the rest`() {
        val links = service("wow-kafka", "10.96.0.12", Port(9092))
        // A bare port where the kubelet writes a URL, a link to another port, an address where it writes the cluster IP:
        // the container's own value, its group still the Service's.
        listOf(
            "WOW_KAFKA_PORT" to "9092",
            "WOW_KAFKA_PORT_9092_TCP" to "tcp://10.96.0.12:9093",
            "WOW_KAFKA_PORT_9092_TCP_PORT" to "9093",
            "WOW_KAFKA_PORT_9092_TCP_ADDR" to "10.96.0.13",
        ).forEach { own ->
            val variables = links + own
            ServiceLinks.of(variables).variables.assert().isEqualTo(links.keys - own.first)
            keys.unknown(environment(variables)).assert().containsExactly(own.first)
        }
        val disagreeing = listOf(
            // Two values that do not agree.
            links + ("WOW_KAFKA_PORT" to "9092") + ("WOW_KAFKA_PORT_9092_TCP_ADDR" to "10.96.0.13"),
            // Every value agreeing, around a host that is no IP address though it holds a colon, or a host name.
            service("wow-kafka", "kafka:local", Port(9092)),
            links.mapValues { (_, value) -> value.replace("10.96.0.12", "kafka.local") },
        )
        disagreeing.forEach { variables ->
            ServiceLinks.of(variables).variables.assert().isEmpty()
            keys.unknown(environment(variables)).assert().containsExactlyInAnyOrderElementsOf(variables.keys)
        }
        // A group without one of its link variables is no group either, nor a lone _SERVICE_HOST.
        val incomplete = links - "WOW_KAFKA_PORT_9092_TCP_PROTO"
        keys.unknown(environment(incomplete)).assert().containsExactlyInAnyOrderElementsOf(incomplete.keys)
        val lone = mapOf("WOW_KAFKA_SERVICE_HOST" to "10.96.0.12")
        ServiceLinks.of(lone).variables.assert().isEmpty()
        keys.unknown(environment(lone)).assert().containsExactly("WOW_KAFKA_SERVICE_HOST")
        // A variable of the shape beside a complete group is checked alone, a named port of no port's number too.
        val beside = links + ("WOW_KAFKA_PORT_9093_TCP" to "tcp://10.96.0.12:9093")
        keys.unknown(environment(beside)).assert().containsExactly("WOW_KAFKA_PORT_9093_TCP")
        val named = links + ("WOW_KAFKA_SERVICE_PORT_ADMIN" to "9999")
        keys.unknown(environment(named)).assert().containsExactly("WOW_KAFKA_SERVICE_PORT_ADMIN")
    }

    @Test
    fun `a group should be read whatever its ports, a port beside it left out and one missing variable no group`() {
        // Two ports of one number, of two protocols, the second listed first: the first port is the one _PORT names.
        val both = service("wow-kafka", "10.96.0.12", Port(9092, "UDP"), Port(9092))
        val reordered = LinkedHashMap(both.filterKeys { it.contains("_TCP") }).apply { putAll(both) }
        ServiceLinks.of(reordered).variables.assert().isEqualTo(both.keys)
        val own = reordered + ("WOW_KAFKA_SERVICE_HOST" to "10.0.0.9")
        ServiceLinks.of(own).variables.assert().isEqualTo(both.keys - "WOW_KAFKA_SERVICE_HOST")
        // A port written beside the group, its values another address's: checked, the group still the Service's.
        val links = service("wow-kafka", "10.96.0.12", Port(9092))
        val beside = mapOf(
            "WOW_KAFKA_PORT_9093_TCP" to "tcp://10.0.0.1:9093",
            "WOW_KAFKA_PORT_9093_TCP_PROTO" to "tcp",
            "WOW_KAFKA_PORT_9093_TCP_PORT" to "9093",
            "WOW_KAFKA_PORT_9093_TCP_ADDR" to "10.0.0.1",
        )
        ServiceLinks.of(links + beside).variables.assert().isEqualTo(links.keys)
        keys.unknown(environment(links + beside)).assert().containsExactlyInAnyOrderElementsOf(beside.keys)
        // A named port's variable naming the port beside: checked, not the group's.
        val namedBeside = links + beside + ("WOW_KAFKA_SERVICE_PORT_ADMIN" to "9093")
        ServiceLinks.of(namedBeside).variables.assert().isEqualTo(links.keys)
        // Two of the container's values in one port that is not the first: that port is beside the group.
        val two = service("wow-kafka", "10.96.0.12", Port(9092), Port(9093, "UDP"))
        val twoOwn = two + ("WOW_KAFKA_PORT_9093_UDP_PROTO" to "tcp") + ("WOW_KAFKA_PORT_9093_UDP_PORT" to "9092")
        ServiceLinks.of(twoOwn).variables.assert().isEqualTo(two.keys.filterNot { it.contains("9093") }.toSet())
        // A group missing _SERVICE_PORT or _PORT is no group, whatever else agrees.
        listOf("WOW_KAFKA_SERVICE_PORT", "WOW_KAFKA_PORT").forEach { missing ->
            ServiceLinks.of(links - missing).variables.assert().isEmpty()
        }
        // On IPv6, the container's own _PORT.
        val cosec = service("wow-cosec", "fd00:10:96::a", Port(8080))
        val ownPort = cosec + ("WOW_COSEC_PORT" to "8080")
        ServiceLinks.of(ownPort).variables.assert().isEqualTo(cosec.keys - "WOW_COSEC_PORT")
    }

    /** A [value] the container set itself for the Service's variable [name], the Service's variables [checked] then. */
    class Own(
        private val label: String,
        val name: String,
        val value: String,
        val checked: Set<String> = setOf(name),
        val unknown: Set<String> = setOf(name),
    ) {
        override fun toString(): String = "$label the container sets $name"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("own")
    fun `a Service's group whose variable the container set itself should be the rest of it`(own: Own) {
        val (name, value) = own.name to own.value
        val links = service("wow-internal", "10.96.0.5", Port(9090, name = "internal"), Port(9091, "UDP"))
        val variables = links + (name to value)
        ServiceLinks.of(variables).variables.assert().isEqualTo(links.keys - own.checked)
        val environment = environment(variables)
        if (own.checked == setOf("WOW_INTERNAL_PORT")) {
            // The key wow.internal.port, its value one it takes: nothing to refuse.
            keys.unknown(environment).assert().isEmpty()
            keys.refused(environment).assert().isEmpty()
            keys.check(environment)
        } else {
            keys.unknown(environment).assert().containsExactlyInAnyOrderElementsOf(own.unknown)
        }
        if ("WOW_INTERNAL_PORT" !in own.checked) {
            // The kubelet's WOW_INTERNAL_PORT, still the Service's, is refused naming the Service.
            keys.refused(environment).assert().contains("WOW_INTERNAL_PORT")
            assertThrows<WowConfigurationException> { keys.check(environment) }.message.assert()
                .contains("WOW_INTERNAL_PORT (${ConfigurationKeys.serviceLink("wow-internal")})")
        }
    }

    @Test
    fun `a Service whose variable Spring reads as a key refuses the start, naming the Service's way out`() {
        val variables = service("wow-internal", "10.96.0.5", Port(9090))
        val environment = environment(variables)
        // Spring reads WOW_INTERNAL_PORT as wow.internal.port, and cannot convert the URL.
        assertThrows<BindException> {
            Binder.get(environment).bind(WowProperties.PREFIX, WowProperties::class.java)
        }.message.assert().contains("wow.internal.port")
        keys.unknown(environment).assert().isEmpty()
        keys.refused(environment).assert().containsExactly("WOW_INTERNAL_PORT")
        val failure = assertThrows<WowConfigurationException> { keys.check(environment) }
        val note = ConfigurationKeys.serviceLink("wow-internal")
        failure.message.assert()
            .contains("Wow configuration keys read wrongly: WOW_INTERNAL_PORT ($note).")
            .doesNotContain("Unknown Wow configuration keys")
        failure.message.assert().contains("enableServiceLinks: false")
    }

    companion object {
        /** Each of a Service's variables in turn, with a value the container set itself. */
        @JvmStatic
        fun own(): List<Own> = listOf(
            Own("#7638", "WOW_INTERNAL_PORT", "9090"),
            Own("#7638", "WOW_INTERNAL_SERVICE_HOST", "10.0.0.9"),
            Own("#7638", "WOW_INTERNAL_SERVICE_PORT", "9999"),
            Own("a named port:", "WOW_INTERNAL_SERVICE_PORT_INTERNAL", "9999"),
            Own("#7638", "WOW_INTERNAL_PORT_9090_TCP", "tcp://10.96.0.5:9091"),
            Own("#7638", "WOW_INTERNAL_PORT_9090_TCP_PROTO", "udp"),
            Own("#7638", "WOW_INTERNAL_PORT_9090_TCP_PORT", "9091"),
            Own("#7638", "WOW_INTERNAL_PORT_9090_TCP_ADDR", "10.96.0.13"),
            Own("#7638", "WOW_INTERNAL_PORT_9091_UDP", "udp://10.96.0.5:9090"),
            Own("#7638", "WOW_INTERNAL_PORT_9091_UDP_ADDR", "10.96.0.13"),
            Own("#7638", "WOW_INTERNAL_PORT_9091_UDP_PROTO", "tcp"),
            Own("#7638", "WOW_INTERNAL_PORT_9091_UDP_PORT", "9090"),
            // Another port's number: two readings, each disagreeing in one place, so neither variable is left alone.
            Own(
                "a tie on the first port:",
                "WOW_INTERNAL_SERVICE_PORT",
                "9091",
                setOf("WOW_INTERNAL_SERVICE_PORT", "WOW_INTERNAL_PORT"),
            ),
            Own(
                "a tie on the first port:",
                "WOW_INTERNAL_PORT",
                "udp://10.96.0.5:9091",
                setOf("WOW_INTERNAL_SERVICE_PORT", "WOW_INTERNAL_PORT"),
                setOf("WOW_INTERNAL_SERVICE_PORT"),
            ),

        )
    }
}
