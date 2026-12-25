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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.health.HealthOptions
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.SubscriptionsHealth
import me.ahoo.wow.runtime.node.NodeSample
import me.ahoo.wow.runtime.node.subscriptionsView
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A context's command intake is met under its own group, `intake:<context>` under the incarnation of the command topic
 * it reads, wherever an operator meets it: the subscriptions view, its parked entries, the spans of its handlings and
 * the node's health, whose lag of the log does not apply to it. Its leases stay the log group's.
 */
class IntakeShownGroupTest : CommandIntakeFixtures() {
    /** The stock topic as Kafka tells it, by its incarnation. */
    private val told = object : PartitionedSource by topics {
        override suspend fun incarnation(topic: String): String = INCARNATION
    }

    @Test
    fun `the intake is shown, parked and observed under its own group, under the incarnation it reads`(): Unit =
        runBlocking {
            val handled = CopyOnWriteArrayList<CheckpointGroup>()
            val observer = object : Observer {
                override fun handling(
                    group: CheckpointGroup,
                    subscription: String,
                    context: String,
                    stream: EventStreamRecord,
                    trace: Map<String, String>,
                    topic: String?,
                ): Observation = Observation.NONE.also { if (subscription == INTAKE.name) handled += group }
            }
            val node = stockNode(source = told, observer = observer).also { it.start() }
            val broken = reserve("c-broken", BREAKING, item = "i-b")
            val ledger = stockBackends.backends(STOCK).ledger
            eventually { ledger.parked(INTAKE, broken.ref) != null }

            node.subscriptionsView(NodeSample.EMPTY, maxParked = 10).subscriptions.single { it.id == INTAKE }
                .group.assert().isEqualTo(SHOWN)
            node.parked.list(INTAKE).entries.single().group.assert().isEqualTo(SHOWN)
            handled.toSet().assert().containsExactly(SHOWN)
            // Its leases stay the log group's.
            node.context(STOCK).ownership.group.assert().isEqualTo(LeaseGroup.of(STOCK_SERVICE, STOCK))
        }

    @Test
    fun `the intake's health is apart from the log group's and has no lag of the log, however far the log runs`(): Unit =
        runBlocking {
            val node = stockNode().also { it.start() }
            val context = node.context(STOCK)
            val intake = checkNotNull(context.intake)
            eventually { intake.positions().isNotEmpty() }
            val log = context.logGroups.single().subscriptions
            // The log's heads far ahead of anything the intake read of its topic.
            val heads = (0 until PARTITIONS).associate { (log.group to it) to PartitionOffsets.of(0, 50_000) }
            val sample = NodeSample(1L, heads, emptyMap(), null, emptySet(), emptySet())
            val health = SubscriptionsHealth(HealthOptions(lagDegradedAt = 1_000), Clock.systemUTC(), {
                2L
            }, { emptyList() }, { emptyList() })
                .of(listOf(log, intake), sample)

            // The intake's, last: no lag of the log, so not degraded by it; then each group under a name of its own.
            val commands = health.components.last().component(INTAKE.name)!!
            commands.details.containsKey("lag").assert().isFalse()
            commands.status.assert().isEqualTo(HealthStatus.UP)
            health.components.map { it.name }.assert()
                .containsExactly("$STOCK_SERVICE/$STOCK", "$STOCK_SERVICE/intake:$STOCK")
        }

    private companion object {
        const val INCARNATION = "stock-incarnation"
        val SHOWN = CheckpointGroup.of(LeaseGroup.of(STOCK_SERVICE, "intake:$STOCK"), INCARNATION)
    }
}
