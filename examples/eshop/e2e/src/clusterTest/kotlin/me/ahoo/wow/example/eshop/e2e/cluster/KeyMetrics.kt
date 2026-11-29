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

package me.ahoo.wow.example.eshop.e2e.cluster

/**
 * The Wow meters the services' pods serve, as the OpenTelemetry Java agent serves them on each pod (F6,
 * services/<service>), by service and then by pod: every ready pod of every service serves some, and the ordering's
 * pods serve its command and subscription meters between them.
 *
 * Only between them: a node registers a command's timer when it decides its first command and a subscription's when
 * it handles its first entry, and it decides and subscribes only for the partitions HRW gives it among the live
 * members. A node that holds none serves neither, by design, and HRW may give a node none: beside
 * `eshop-ordering-service-799b8b69dd-q9wtg` it gives `eshop-ordering-service-799b8b69dd-6lcrq` none of the ordering's
 * 8 partitions, and the nightly run that read only the pod Kubernetes lists first, 6lcrq by name, failed on it
 * (#7279). Which pods serve them follows from the pods' names, so no single pod is asked for them.
 */
internal class KeyMetrics(private val served: Map<String, Map<String, Set<String>>>) {
    /** What the run saw, once every check passed: each service's series by pod, and the ordering's own by pod. */
    fun verdict(): String {
        served.forEach { (service, pods) -> check(pods.isNotEmpty()) { "no ready pod of $service" } }
        val silent = served.values.flatMap { pods -> pods.filterValues { it.isEmpty() }.keys }
        check(silent.isEmpty()) { "no Wow meter served by $silent" }
        val ordering = served.getValue(Deployment.ORDERING)
        val by = ORDERING_METERS.associateWith { meter -> ordering.filterValues { it.served(meter) }.keys }
        by.forEach { (meter, pods) ->
            check(pods.isNotEmpty()) {
                "no pod of the ordering serves $meter*: " +
                    ordering.entries.joinToString("; ") { (pod, series) -> "$pod ${series.sorted().take(LISTED)}" }
            }
        }
        return served.entries.joinToString("; ") { (service, pods) ->
            "$service ${pods.values.joinToString("/") { it.size.toString() }}"
        } + " Wow series by pod; the ordering's " + by.entries.joinToString(", ") { (meter, pods) ->
            "$meter* from ${pods.sorted()}"
        } + ": " + ordering.values.flatten().filter { series -> ORDERING_METERS.any(series::startsWith) }
            .distinct().sorted().take(LISTED)
    }

    companion object {
        /** The ordering's meters of its commits and its subscriptions, by the prefix of their series. */
        val ORDERING_METERS = listOf("wow_command_duration", "wow_subscription_")
        private const val LISTED = 10

        private fun Set<String>.served(meter: String): Boolean = any { it.startsWith(meter) }

        /** The names of the Wow series in [metrics], a Prometheus scrape: without their labels and values. */
        fun series(metrics: String): Set<String> = metrics.lineSequence().filter { it.startsWith("wow_") }
            .map { it.substringBefore('{').substringBefore(' ') }.toSet()
    }
}
