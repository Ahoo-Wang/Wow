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

package me.ahoo.wow.runtime.health

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.accountsManifest
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** Tests [StartChecks] recording, cold-path observer filtering, and [NodeHealth] `failedChecks` detail. */
class StartChecksTest : NodeHealthFixtures() {
    @Test
    fun `StartChecks should not implement Observer directly so it cannot enter hot-path CompositeObserver`() {
        Observer::class.java.isAssignableFrom(StartChecks::class.java).assert().isFalse()
    }

    @Test
    fun `StartChecks should record exception class names only, sort entries, and clear on recovery`() {
        val checks = StartChecks()
        checks.failures.assert().isEmpty()

        checks.record(NodeStepFailed.Step.UNMODELLED_LOG_TYPES, "main", IOException("sensitive payload"))
        checks.record(NodeStepFailed.Step.SERVER_VERSION, "analytics", IllegalStateException("secret token"))
        checks.failures.keys.toList().assert().containsExactly(
            "server-version/analytics",
            "unmodelled-log-types/main",
        )
        checks.failures["server-version/analytics"].assert().isEqualTo("java.lang.IllegalStateException")
        checks.failures["unmodelled-log-types/main"].assert().isEqualTo("java.io.IOException")

        // Clearing removes only the recovered target.
        checks.clear(NodeStepFailed.Step.UNMODELLED_LOG_TYPES, "main")
        checks.failures.assert().isEqualTo(mapOf("server-version/analytics" to "java.lang.IllegalStateException"))

        // Blank and whitespace targets normalize to the step name alone and clear cleanly.
        checks.record(NodeStepFailed.Step.LEDGER_TOPIC, "", IOException("first"))
        checks.record(NodeStepFailed.Step.LEDGER_TOPIC, "   ", IllegalStateException("second"))
        checks.failures["ledger-topic"].assert().isEqualTo("java.lang.IllegalStateException")
        checks.clear(NodeStepFailed.Step.LEDGER_TOPIC, "")
        checks.failures.containsKey("ledger-topic").assert().isFalse()
    }

    @Test
    fun `StartChecks cold observer should retain start checks only and forward all events to delegate`() {
        val checks = StartChecks()
        val forwarded = CopyOnWriteArrayList<ObservedEvent>()
        val delegate = object : Observer {
            override fun observed(event: ObservedEvent) {
                forwarded += event
            }
        }
        val cold = checks.observer(delegate)

        val startEvent = NodeStepFailed.of(NodeStepFailed.Step.SERVER_VERSION, "main", IOException("boom"))
        val runtimeEvent = NodeStepFailed.of(NodeStepFailed.Step.LEASE_CLEANUP, "main", IOException("cleanup"))
        val otherEvent = ObservedEvent.ReservationLost("shop")

        cold.observed(startEvent)
        cold.observed(runtimeEvent)
        cold.observed(otherEvent)

        forwarded.assert().containsExactly(startEvent, runtimeEvent, otherEvent)
        checks.failures.assert().isEqualTo(mapOf("server-version/main" to "java.io.IOException"))
    }

    @Test
    fun `StartChecks should show a check without a target by its step, and observe no stage without a delegate`() {
        val checks = StartChecks()
        val cold = checks.observer()
        cold.observed(NodeStepFailed.of(NodeStepFailed.Step.LEDGER_TOPIC, "", IOException("boom")))
        checks.failures.assert().isEqualTo(mapOf("ledger-topic" to "java.io.IOException"))
        cold.admitting("shop", "cart", "Open", emptyMap()).assert().isSameAs(Observation.NONE)
        StartChecks.START_STEPS.map { it.value }.assert().containsExactly(
            "server-version",
            "log-catalog",
            "topic-durability",
            "ledger-topic",
            "fixed-tenants",
            "unmodelled-log-types",
        )
    }

    @Test
    fun `NodeHealth node component should expose failedChecks without changing UP status`(): Unit = runBlocking {
        val checks = StartChecks()
        val node = ServiceNode(
            NODE_SERVICE,
            "node-1",
            "node-1.internal:9090",
            listOf(account()),
            accountsManifest(BANK),
            backends,
            channel,
            options = fastNodeOptions(),
            startChecks = checks,
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
        }
        val health = health(node)
        node.start()

        // Empty: omitted from node details.
        val clean = health.health().component(NodeHealth.NODE)!!
        clean.status.assert().isEqualTo(HealthStatus.UP)
        clean.details.containsKey(NodeHealth.FAILED_CHECKS).assert().isFalse()

        // Recorded startup check failure: shown in failedChecks without changing UP or readiness status.
        checks.record(NodeStepFailed.Step.FIXED_TENANTS, "bank.account", IOException("store timeout"))
        val after = health.health().component(NodeHealth.NODE)!!
        after.status.assert().isEqualTo(HealthStatus.UP)
        health.readiness().status.assert().isEqualTo(HealthStatus.UP)
        after.details[NodeHealth.FAILED_CHECKS].assert().isEqualTo(
            mapOf("fixed-tenants/bank.account" to "java.io.IOException"),
        )
    }
}
