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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The key metrics' verdict ([KeyMetrics]) on what the pods served, in the shapes the GA end-to-end run met. No
 * cluster: the scrapes are written here.
 */
@Suppress("FunctionNaming") // detekt names test functions so only under src/test; this is src/clusterTest.
class KeyMetricsTest {
    private val gauges = setOf("wow_executor_lanes", "wow_executor_in_flight", "wow_log_append_queue_depth")
    private val decided = gauges + setOf("wow_command_duration_seconds_count", "wow_subscription_lag_seconds_count")

    private fun served(vararg ordering: Pair<String, Set<String>>) = mapOf(
        "eshop-catalog-service" to mapOf("eshop-catalog-service-a" to decided),
        Deployment.ORDERING to mapOf(*ordering),
    )

    @Test
    fun `the ordering's meters may come from a pod other than the first one listed`() {
        // #7279: HRW gave q9wtg all 8 partitions beside 6lcrq, which Kubernetes lists first and which decided nothing.
        val verdict = KeyMetrics(
            served(
                "eshop-ordering-service-799b8b69dd-6lcrq" to gauges,
                "eshop-ordering-service-799b8b69dd-q9wtg" to decided,
            )
        ).verdict()

        verdict.assert().contains("wow_command_duration* from [eshop-ordering-service-799b8b69dd-q9wtg]")
        verdict.assert().contains("wow_subscription_* from [eshop-ordering-service-799b8b69dd-q9wtg]")
        verdict.assert().contains("eshop-ordering-service 3/5 Wow series by pod")
    }

    @Test
    fun `an ordering none of whose pods decided a command fails, naming every pod`() {
        val failure = assertThrows<IllegalStateException> {
            KeyMetrics(served("ordering-a" to gauges + "wow_subscription_lag_seconds_count", "ordering-b" to gauges))
                .verdict()
        }

        failure.message.assert().startsWith("no pod of the ordering serves wow_command_duration*: ordering-a [")
        failure.message.assert().contains("; ordering-b [")
    }

    @Test
    fun `an ordering none of whose pods handled an entry fails`() {
        val failure = assertThrows<IllegalStateException> {
            KeyMetrics(served("ordering-a" to gauges + "wow_command_duration_seconds_count")).verdict()
        }

        failure.message.assert().startsWith("no pod of the ordering serves wow_subscription_*")
    }

    @Test
    fun `any pod that serves no Wow meter fails, whichever pod of its service it is`() {
        val failure = assertThrows<IllegalStateException> {
            KeyMetrics(served("ordering-a" to decided, "ordering-b" to emptySet())).verdict()
        }

        failure.message.assert().isEqualTo("no Wow meter served by [ordering-b]")
    }

    @Test
    fun `a service with no ready pod fails`() {
        val failure = assertThrows<IllegalStateException> { KeyMetrics(served()).verdict() }

        failure.message.assert().isEqualTo("no ready pod of eshop-ordering-service")
    }

    @Test
    fun `a scrape's Wow series are named without their labels and values`() {
        val scrape = """
            200 HTTP/1.1 200 OK
            # HELP wow_command_duration_seconds A command's execution by the kernel.
            # TYPE wow_command_duration_seconds histogram
            wow_command_duration_seconds_bucket{wow_context="eshop-ordering",le="0.005"} 3
            wow_command_duration_seconds_count{wow_context="eshop-ordering"} 3
            wow_executor_lanes 16
            jvm_memory_used_bytes{area="heap"} 1.0E8
        """.trimIndent()

        KeyMetrics.series(scrape).assert().containsExactlyInAnyOrder(
            "wow_command_duration_seconds_bucket",
            "wow_command_duration_seconds_count",
            "wow_executor_lanes",
        )
    }
}
