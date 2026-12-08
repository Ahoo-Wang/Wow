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

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.subscription.eventually
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * A host's own node-long work (#8435): a worker in the node's background ([me.ahoo.wow.runtime.node.ServiceNode.
 * launchWorker]), which ends when its round says so or the node stops, and whose escape is the node's ended loop; and
 * the host's parts of the readiness ([NodeHealth.readiness]), beside the node's own.
 */
class HostWorkTest : NodeHealthFixtures() {
    @Test
    fun `a worker runs its round again until the round is done, the node's liveness untouched`(): Unit = runBlocking {
        val node = node()
        val health = health(node)
        node.start()
        start(health)
        val rounds = AtomicInteger()
        val job = node.launchWorker(LOOP) { rounds.incrementAndGet() < 3 }
        job.join()
        rounds.get().assert().isEqualTo(3)
        health.liveness().status.assert().isEqualTo(HealthStatus.UP)
    }

    @Test
    fun `what escapes a round ends the worker as the node's loop, naming it, and a stop ends a worker that waits`(): Unit =
        runBlocking {
            val node = node()
            val health = health(node)
            node.start()
            start(health)
            node.launchWorker(LOOP) { throw NotImplementedError("A bug in the host's round.") }
            eventually { health.liveness().status == HealthStatus.DOWN }
            (health.liveness().details[ENDED] as Map<*, *>)["loop"].assert().isEqualTo(LOOP)
            node.fatals.isFatal.assert().isFalse()
            val waiting = node.launchWorker(LOOP) { awaitCancellation() }
            node.stop()
            waiting.isCancelled.assert().isTrue()
        }

    @Test
    fun `a host's readiness part joins the node's readiness, and one that is DOWN makes it DOWN`(): Unit = runBlocking {
        val node = node()
        var status = HealthStatus.DOWN
        val health = healthOf(node, OPTIONS) { sampler ->
            NodeHealth(node, sampler, OPTIONS, readinessParts = listOf { ComponentHealth(PART, status) })
        }
        node.start()
        start(health)
        health.readiness().component(PART)!!.status.assert().isEqualTo(HealthStatus.DOWN)
        health.readiness().status.assert().isEqualTo(HealthStatus.DOWN)
        status = HealthStatus.UP
        eventually { health.readiness().status == HealthStatus.UP }
        // A node without one reads as before: its own four parts.
        health(node).readiness().components.map { it.name }.assert().doesNotContain(PART)
    }

    private companion object {
        const val LOOP = "query indexes"
        const val PART = "queryIndexes"
    }
}
