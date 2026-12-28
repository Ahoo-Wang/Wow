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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.ExecutorOptions
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * How long a row waits for every lost partition's acquisition to be asked: a bound, so a renewal that loses the
 * partitions over more than one round fails the row instead of hanging the build.
 */
private val ASKED_WITHIN = 30.seconds

/**
 * The node's liveness: a kernel stuck while the stores answer, a dispatcher or drivers that do not tick, and a reconcile
 * that finishes no step fail it; a slow store that answers or a reconcile that keeps finishing steps does not.
 */
class NodeLivenessTest : NodeHealthFixtures() {
    @Test
    fun `a kernel stuck while the stores answer should fail the liveness`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val node = node(account(gate), fastNodeOptions().copyWith(executor = ExecutorOptions(maxInFlight = 1)))
        val health = health(node, HealthOptions(storeDownAfter = Duration.ZERO, stallTimeout = 100.milliseconds))
        node.start()
        start(health)
        coroutineScope {
            val stuck = async { node.gateway.execute(deposit("a-1")) }
            eventually { node.context(BANK).executor.commandsInFlight == 1 }
            // One command in flight fills a bound of one.
            health.health().status(NodeHealth.EXECUTOR).assert().isEqualTo(HealthStatus.DEGRADED)
            eventually { progressMillis(health) >= health.options.stallTimeout.inWholeMilliseconds }
            health.sample()
            val liveness = health.liveness()
            liveness.status.assert().isEqualTo(HealthStatus.DOWN)
            (liveness.details["stalls"] as List<*>).assert().contains(NodeHealth.STALLED_KERNEL)
            gate.complete(Unit)
            stuck.await()
        }
        health.liveness().status.assert().isEqualTo(HealthStatus.UP)
    }

    @Test
    fun `a stuck start fails the liveness past the stall timeout, and is fenced past the reconcile timeout`(): Unit =
        runBlocking {
            // Every acquisition waits on a call that never returns: the start's first reconcile finishes no step.
            val released = CompletableDeferred<Unit>()
            val hung = object : LeaseStore by leases {
                override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
                    released.await()
                    return leases.acquire(group, partition, owner, ttl)
                }
            }
            val time = TestTimeSource()
            val options = ServiceNodeOptions(
                cluster = fastOptions(drainTimeout = 1.seconds, reconcileTimeout = 2.seconds),
                subscription = testOptions(),
            )
            val node = node(options = options, backends = backendsOn(hung), timeSource = time)
            val health = health(node, HealthOptions(stallTimeout = 500.milliseconds))
            val starting = launch { node.start() }
            try {
                eventually { node.state == ServiceNode.State.STARTING && node.context(BANK).ownership.stalledFor != null }
                // An ordinary start, the stall timeout not past yet, is live.
                health.liveness().status.assert().isEqualTo(HealthStatus.UP)
                time += 500.milliseconds
                val liveness = health.liveness()
                liveness.status.assert().isEqualTo(HealthStatus.DOWN)
                liveness.details["stalled"].assert().isEqualTo(NodeHealth.STALLED_RECONCILE)
                liveness.details["stalls"].assert().isEqualTo(listOf(NodeHealth.STALLED_RECONCILE))
                liveness.details["group"].assert().isEqualTo(node.context(BANK).ownership.group.display)
                ((liveness.details["stalledMillis"] as Long) >= 500).assert().isTrue()
                // Past the reconcile timeout the fence falls on the start's group too, and the readiness says so.
                fun group() = health.readiness().component(NodeHealth.OWNERSHIP)!!.components.single()
                group().details.containsKey("fenced").assert().isFalse()
                time += 1_501.milliseconds
                eventually(timeout = 10.seconds) { group().details["fenced"] == true }
            } finally {
                released.complete(Unit)
                starting.join()
            }
            // The steps finish once the call returns: the start completes, and the node is live again.
            node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)
        }

    @Test
    fun `a lease store that fails during the start is no stall, the start failing with its error and the liveness up`(): Unit =
        runBlocking {
            val failing = object : LeaseStore by leases {
                override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? =
                    throw StorageUnavailableException("The lease store is down.")
            }
            val node = node(backends = backendsOn(failing))
            val health = health(node, HealthOptions(stallTimeout = 500.milliseconds))
            // An acquisition that fails is a step: the first reconcile ends, failed, and so does the start.
            assertThrows<StorageUnavailableException> { node.start() }
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)
            node.context(BANK).ownership.stalledFor.assert().isNull()
        }

    /** The fixture's backends with their leases on [store]. */
    private fun backendsOn(store: LeaseStore) = BackendFactory {
        ContextBackends(
            log = log,
            checkpoints = InMemoryCheckpointStore(),
            leases = store,
            ledger = InMemoryFailureLedger(),
            snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
        )
    }

    /**
     * The liveness of a running node whose dispatcher and drivers are threads of their own, each held for 400 ms by
     * [hold] (given the dispatcher's and the drivers' executors), against a stall timeout of 100 ms: the stalls it
     * listed once down with stalls that satisfy [listed], before it was up again.
     */
    private suspend fun stallsWhile(
        listed: (List<*>) -> Boolean = { true },
        hold: (ExecutorService, ExecutorService) -> Unit,
    ): List<*> {
        val node = node()
        node.start()
        val dispatcher = Executors.newSingleThreadExecutor()
        val drivers = Executors.newSingleThreadExecutor()
        try {
            val options = HealthOptions(stallTimeout = 100.milliseconds)
            val health = healthOf(node, options) {
                NodeHealth(node, it, options, dispatcher.asCoroutineDispatcher(), drivers.asCoroutineDispatcher())
            }
            start(health)
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)
            hold(dispatcher, drivers)
            var stalls: List<*> = emptyList<Any>()
            eventually {
                val liveness = health.liveness()
                stalls = liveness.details["stalls"] as? List<*> ?: emptyList<Any>()
                liveness.status == HealthStatus.DOWN && liveness.details["stalled"] == stalls.first() && listed(stalls)
            }
            eventually { health.liveness().status == HealthStatus.UP }
            health.liveness().details.containsKey("stalls").assert().isFalse()
            return stalls
        } finally {
            dispatcher.shutdownNow()
            drivers.shutdownNow()
        }
    }

    @Test
    fun `a dispatcher that does not tick should fail the liveness, the drivers ticking on`(): Unit = runBlocking {
        stallsWhile { dispatcher, _ -> dispatcher.execute { Thread.sleep(HOLD_MILLIS) } }
            .assert().containsExactly(NodeHealth.STALLED_DISPATCHER)
    }

    @Test
    fun `drivers that run nothing should fail the liveness, as a wedged virtual-thread executor does`(): Unit =
        runBlocking {
            // The one driver thread runs nothing else: no store call of the node would return either.
            stallsWhile { _, drivers -> drivers.execute { Thread.sleep(HOLD_MILLIS) } }
                .assert().containsExactly(NodeHealth.STALLED_DRIVERS)
        }

    @Test
    fun `a dispatcher and drivers stalled at once should both be listed, the dispatcher first`(): Unit = runBlocking {
        // Each held for 400 ms against 100: a liveness while both are held lists both, in its fixed order.
        stallsWhile({ it.size == 2 }) { dispatcher, drivers ->
            dispatcher.execute { Thread.sleep(HOLD_MILLIS) }
            drivers.execute { Thread.sleep(HOLD_MILLIS) }
        }.assert().containsExactly(NodeHealth.STALLED_DISPATCHER, NodeHealth.STALLED_DRIVERS)
    }

    /** Only the renewal round's wake starts a reconcile, once every lost gate is marked (#8475, #11340). */
    private fun reconcileOnWakeOptions() = fastNodeOptions().copyWith(
        cluster = ClusterOptions(
            leaseTtl = 10.seconds,
            renewInterval = 50.milliseconds,
            memberTtl = 10.seconds,
            heartbeatInterval = 100.milliseconds,
            reconcileInterval = 1.minutes,
            routeRefreshInterval = 100.milliseconds,
            forwardTimeout = 1.seconds,
            drainTimeout = 5.seconds,
            leaseParallelism = PARTITIONS,
        ),
    )

    @Test
    fun `a reconcile that does not end should fail the liveness, naming its group, until it ends`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val asked = List(PARTITIONS) { CompletableDeferred<Unit>() }
            val gate = CompletableDeferred<Unit>()
            val gating = AtomicBoolean()
            val node = node(
                options = reconcileOnWakeOptions(),
                backends = backendsOn(steppedLeases(gating, asked, List(PARTITIONS) { gate })),
                timeSource = time,
            )
            val health = health(node, HealthOptions(storeDownAfter = 1.minutes, stallTimeout = 300.milliseconds))
            node.start()
            start(health)
            val ownership = node.context(BANK).ownership
            eventually { ownership.owned.size == PARTITIONS && ownership.reconcilingFor == null }
            try {
                // The partitions are lost, and acquiring them again never returns: a store call on wedged drivers.
                gating.set(true)
                leases.losing = true
                // Wait for every lost partition to finish drop() (and its progressed() step) before advancing time.
                withTimeout(ASKED_WITHIN) { asked.awaitAll() }
                leases.losing = false
                health.liveness().status.assert().isEqualTo(HealthStatus.UP)
                time += 300.milliseconds
                val liveness = health.liveness()
                liveness.status.assert().isEqualTo(HealthStatus.DOWN)
                (liveness.details["stalls"] as List<*>).assert().contains(NodeHealth.STALLED_RECONCILE)
                liveness.details["group"].assert().isEqualTo(ownership.group.display)
                ((liveness.details["reconcilingMillis"] as Long) >= 300).assert().isTrue()
            } finally {
                gating.set(false)
                gate.complete(Unit)
            }
            eventually { ownership.owned.size == PARTITIONS }
            eventually { health.liveness().status == HealthStatus.UP }
        }

    @Test
    fun `a reconcile waiting on a slow store that answers should leave the node live`(): Unit = runBlocking {
        val time = TestTimeSource()
        val node = node(timeSource = time)
        val health = health(node, HealthOptions(storeDownAfter = 1.minutes, stallTimeout = 5.seconds))
        node.start()
        start(health)
        val ownership = node.context(BANK).ownership
        eventually { ownership.owned.size == PARTITIONS }
        // The partitions are lost, and a reconcile acquires them again from a store that takes a while to answer.
        val answer = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        leases.acquiring = answer
        leases.asked = asked
        leases.losing = true
        asked.await()
        leases.losing = false
        // That reconcile waits on the store now, well inside the stall timeout: the node stays live throughout, until the
        // ownership has been reconciling for the slow store's time.
        time += SLOW_STORE
        (ownership.reconcilingFor!! >= SLOW_STORE).assert().isTrue()
        health.liveness().status.assert().isEqualTo(HealthStatus.UP)
        // The store answers: the reconcile ends with the partitions back, and the node is still live.
        leases.acquiring = null
        answer.complete(Unit)
        eventually { ownership.owned.size == PARTITIONS && ownership.reconcilingFor == null }
        health.liveness().status.assert().isEqualTo(HealthStatus.UP)
    }

    @Test
    fun `a reconcile that keeps finishing steps past the stall timeout stays live, failing only if a step stalls`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val asked = List(PARTITIONS) { CompletableDeferred<Unit>() }
            val release = List(PARTITIONS) { CompletableDeferred<Unit>() }
            val gating = AtomicBoolean()
            val node = node(
                options = reconcileOnWakeOptions(),
                backends = backendsOn(steppedLeases(gating, asked, release)),
                timeSource = time,
            )
            val stallTimeout = 800.milliseconds
            val health = health(node, HealthOptions(storeDownAfter = 1.minutes, stallTimeout = stallTimeout))
            node.start()
            start(health)
            val ownership = node.context(BANK).ownership
            eventually { ownership.owned.size == PARTITIONS && ownership.reconcilingFor == null }
            try {
                gating.set(true)
                leases.losing = true
                // Wait for every lost partition to finish drop() (and its progressed() step) before advancing time,
                // so no concurrent drop() resets stalledFor after the clock moves.
                withTimeout(ASKED_WITHIN) { asked.awaitAll() }
                leases.losing = false
                ownership.owned.assert().isEmpty()
                repeat(PARTITIONS - 1) { index ->
                    time += 300.milliseconds
                    (ownership.stalledFor!! >= 300.milliseconds).assert().isTrue()
                    health.liveness().status.assert().isEqualTo(HealthStatus.UP)
                    release[index].complete(Unit)
                    // Wait until this acquisition opens its gate and finishes progressed(), resetting stalledFor.
                    eventually { ownership.owned.size == index + 1 && ownership.stalledFor == Duration.ZERO }
                }
                // Three steps of 300 ms ran in one reconcile (> 800 ms total), while the last acquisition is still held.
                (ownership.reconcilingFor!! >= stallTimeout).assert().isTrue()
                health.liveness().status.assert().isEqualTo(HealthStatus.UP)
                // Holding this last step without finishing it for the stall timeout fails liveness.
                time += stallTimeout
                val stalled = health.liveness()
                stalled.status.assert().isEqualTo(HealthStatus.DOWN)
                (stalled.details["stalls"] as List<*>).assert().contains(NodeHealth.STALLED_RECONCILE)
                stalled.details["group"].assert().isEqualTo(ownership.group.display)
                ((stalled.details["reconcilingMillis"] as Long) >= stallTimeout.inWholeMilliseconds).assert().isTrue()
            } finally {
                gating.set(false)
                release.forEach { it.complete(Unit) }
            }
            eventually { ownership.owned.size == PARTITIONS && ownership.reconcilingFor == null }
            eventually { health.liveness().status == HealthStatus.UP }
        }

    private fun steppedLeases(
        gating: AtomicBoolean,
        asked: List<CompletableDeferred<Unit>>,
        release: List<CompletableDeferred<Unit>>,
    ): LeaseStore {
        val step = AtomicInteger()
        return object : LeaseStore by leases {
            override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
                if (gating.get()) {
                    val index = step.getAndIncrement()
                    if (index < asked.size) {
                        asked[index].complete(Unit)
                        release[index].await()
                    }
                }
                return leases.acquire(group, partition, owner, ttl)
            }
        }
    }
}
