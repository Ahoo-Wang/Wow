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

/**
 * The environment variables Kubernetes gives every pod of a namespace for each Service in it, unless the pod sets
 * `enableServiceLinks: false` (the kubelet's `envvars.FromServices`): for a Service `<name>` of cluster IP `<ip>`,
 * `<NAME>` its name upper-cased with its dashes as underscores, `<NAME>_SERVICE_HOST=<ip>`,
 * `<NAME>_SERVICE_PORT=<first port>`, `<NAME>_SERVICE_PORT_<PORT NAME>=<port>` for each named port,
 * `<NAME>_PORT=<proto>://<ip>:<first port>`, and for each port `<NAME>_PORT_<port>_<PROTO>=<proto>://<ip>:<port>` with
 * its `_PROTO=<proto>`, `_PORT=<port>` and `_ADDR=<ip>` (an IPv6 address in brackets within a URL).
 *
 * A Service named `wow-<group>` gives variables a Wow group's (`WOW_KAFKA_SERVICE_HOST`). They are told from a
 * setting by their names and values together: a group is one only when every variable it needs is there and every
 * value agrees with the others, so a variable of that shape whose value does not is configuration, checked as any
 * other.
 */
internal class ServiceLinks private constructor(val services: Map<String, Set<String>>) {
    /** The variables of the services' groups. */
    val variables: Set<String> = services.values.flatten().toSet()

    companion object {
        private const val HOST = "_SERVICE_HOST"
        private val LINK = Regex("""^(.+)_PORT_(\d+)_([A-Z]+)$""")
        private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}$""")
        private val IPV6 = Regex("""^[0-9A-Fa-f:.]+$""")

        /** The complete groups among [variables], by each Service's name. */
        fun of(variables: Map<String, String>): ServiceLinks = ServiceLinks(
            variables.keys.filter { it.endsWith(HOST) }.mapNotNull { host ->
                val prefix = host.removeSuffix(HOST)
                groupOf(prefix, variables)?.let { prefix.lowercase().replace('_', '-') to it }
            }.toMap(),
        )

        /** The variables of the Service whose variables start [prefix], when they make a complete group. */
        private fun groupOf(prefix: String, variables: Map<String, String>): Set<String>? {
            val ip = variables.getValue(prefix + HOST).takeIf { isIp(it) } ?: return null
            val ports = variables.keys.mapNotNull { LINK.matchEntire(it) }
                .filter { it.groupValues[1] == prefix }
                .map { Port(it.groupValues[2], it.groupValues[3]) }
                .filter { it.isLinked(prefix, ip, variables) }
            val first = variables["${prefix}_SERVICE_PORT"]
            val firstPort = ports.firstOrNull { it.number == first && variables["${prefix}_PORT"] == it.url(ip) }
                ?: return null
            val named = variables.filter { (name, value) ->
                name.startsWith("${prefix}_SERVICE_PORT_") && ports.any { it.number == value }
            }.keys
            return setOf(prefix + HOST, "${prefix}_SERVICE_PORT", "${prefix}_PORT") + named +
                ports.flatMap { it.variables(prefix) } + firstPort.variables(prefix)
        }

        private fun isIp(value: String): Boolean = IPV4.matches(value) || value.contains(':') && IPV6.matches(value)
    }

    /** A port of a Service, its [number] and its protocol as the variables' names write it ([protocol]). */
    private class Port(val number: String, val protocol: String) {
        /** The URL the variables give it at [ip]. */
        fun url(ip: String): String {
            val host = if (ip.contains(':')) "[$ip]" else ip
            return "${protocol.lowercase()}://$host:$number"
        }

        /** Its four variables. */
        fun variables(prefix: String): List<String> {
            val name = "${prefix}_PORT_${number}_$protocol"
            return listOf(name, "${name}_PROTO", "${name}_PORT", "${name}_ADDR")
        }

        /** Whether its four variables are all there and agree with [ip]. */
        fun isLinked(prefix: String, ip: String, variables: Map<String, String>): Boolean {
            val name = "${prefix}_PORT_${number}_$protocol"
            return variables[name] == url(ip) &&
                variables["${name}_PROTO"] == protocol.lowercase() &&
                variables["${name}_PORT"] == number &&
                variables["${name}_ADDR"] == ip
        }
    }
}
