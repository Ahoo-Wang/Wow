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
 * value but one at most agrees with the others. The one that does not is configuration, checked as any other: as a
 * rule the container's own, which replaces the kubelet's (`WOW_INTERNAL_PORT=9090` for the key `wow.internal.port`),
 * while the rest of its group is still the Service's. A port whose values disagree in two places is beside the group,
 * its variables all checked; a value that fits two readings of the first port leaves out both variables that tell
 * them apart. Two values that disagree otherwise, or a group missing a variable, are no group.
 */
internal class ServiceLinks private constructor(val services: Map<String, Set<String>>) {
    /** The variables of the services' groups. */
    val variables: Set<String> = services.values.flatten().toSet()

    companion object {
        private const val HOST = "_SERVICE_HOST"
        private val LINK = Regex("""^(.+)_PORT_(\d+)_([A-Z]+)(_PROTO|_PORT|_ADDR)?$""")
        private val URL_PORT = Regex("""^[a-z]+://.+:(\d+)$""")

        /**
         * How many of a group's values may disagree with the others, the one a container set itself, and how many of
         * a port's may before it is beside the group.
         */
        private const val OWN = 1
        private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}$""")
        private val IPV6 = Regex("""^[0-9A-Fa-f:.]+$""")

        /** The complete groups among [variables], by each Service's name. */
        fun of(variables: Map<String, String>): ServiceLinks = ServiceLinks(
            variables.keys.filter { it.endsWith(HOST) }.mapNotNull { host ->
                val prefix = host.removeSuffix(HOST)
                groupOf(prefix, variables)?.let { prefix.lowercase().replace('_', '-') to it }
            }.toMap(),
        )

        /**
         * The variables of the Service whose variables start [prefix] that agree, when they make a complete group:
         * every variable there, all but [OWN] at most agreeing on one cluster IP and first port, each taken from
         * whichever variable gives it, the variable that does not agree left out. A port whose values disagree in more
         * than [OWN] place is beside the group, not of it. When two readings disagree each in [OWN] place, the
         * variables either one disagrees with are left out: both are checked.
         */
        private fun groupOf(prefix: String, variables: Map<String, String>): Set<String>? {
            val ports = variables.keys.mapNotNull { LINK.matchEntire(it) }
                .filter { it.groupValues[1] == prefix }
                .map { Port(it.groupValues[2], it.groupValues[3]) }
                .distinct()
                // A port is the Service's only with its four variables there: a lone one beside them is configuration.
                .filter { port -> port.names(prefix).all { it in variables } }
            val ips = (listOf(variables.getValue(prefix + HOST)) + ports.mapNotNull { variables[it.addr(prefix)] })
                .filter { isIp(it) }.distinct()
            val firsts = listOfNotNull(
                variables["${prefix}_SERVICE_PORT"],
                variables["${prefix}_PORT"]?.let { URL_PORT.matchEntire(it)?.groupValues?.get(1) },
            ).distinct()
            val readings = ips.flatMap { ip ->
                val linked = ports.filter { port ->
                    port.values(prefix, ip).count { (name, value) -> variables[name] != value } <= OWN
                }
                firsts.flatMap { first ->
                    linked.filter { it.number == first }.map { expected(prefix, ip, it, linked) to linked }
                }
            }.filter { (expected, _) -> expected.keys.all { it in variables } }
                .map { (expected, linked) ->
                    Reading(expected.filter { (name, value) -> variables[name] == value }.keys, expected.size, linked)
                }
                .filter { it.size - it.agreeing.size <= OWN }
            val best = readings.maxOfOrNull { it.agreeing.size } ?: return null
            val tied = readings.filter { it.agreeing.size == best }
            val agreeing = tied.map { it.agreeing }.reduce { all, one -> all intersect one }
            // A named port's variable is the group's when it names a port of the group, not one beside it.
            val named = variables.filter { (name, value) ->
                name.startsWith("${prefix}_SERVICE_PORT_") && tied.first().ports.any { it.number == value }
            }.keys
            return agreeing + named
        }

        /** A reading of a group: the variables that agree with it, how many it expects, and the ports it holds. */
        private class Reading(val agreeing: Set<String>, val size: Int, val ports: List<Port>)

        /** The variables a Service of [ports] at [ip] whose first port is [first] has, and their values. */
        private fun expected(prefix: String, ip: String, first: Port, ports: List<Port>): Map<String, String> =
            mapOf(prefix + HOST to ip, "${prefix}_SERVICE_PORT" to first.number, "${prefix}_PORT" to first.url(ip)) +
                ports.flatMap { it.values(prefix, ip) }

        private fun isIp(value: String): Boolean = IPV4.matches(value) || value.contains(':') && IPV6.matches(value)
    }

    /** A port of a Service, its [number] and its protocol as the variables' names write it ([protocol]). */
    private data class Port(val number: String, val protocol: String) {
        /** The URL the variables give it at [ip]. */
        fun url(ip: String): String {
            val host = if (ip.contains(':')) "[$ip]" else ip
            return "${protocol.lowercase()}://$host:$number"
        }

        /** The name of its variable that gives its address. */
        fun addr(prefix: String): String = "${prefix}_PORT_${number}_${protocol}_ADDR"

        /** The names of its four variables. */
        fun names(prefix: String): List<String> = values(prefix, "").map { it.first }

        /** Its four variables, and their values at [ip]. */
        fun values(prefix: String, ip: String): List<Pair<String, String>> {
            val name = "${prefix}_PORT_${number}_$protocol"
            return listOf(
                name to url(ip),
                "${name}_PROTO" to protocol.lowercase(),
                "${name}_PORT" to number,
                "${name}_ADDR" to ip,
            )
        }
    }
}
