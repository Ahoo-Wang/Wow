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

package me.ahoo.wow.runtime.cluster

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Past its wait's deadline a command starts nowhere, on the suspension before the forward or the run without the lease:
 * the routes a command whose route names no owner reads again ([RouteLookup]), and the wait for another command's read
 * of them (#8827; the forward itself since #8428). The router's clock is the test's, moved past the wait's deadline
 * inside the read: a command that ran here, or was not withdrawn, could only have done so without looking at the wait
 * after the read.
 */
class RouteLookupDeadlineTest : ClusterTestCase() {
    /** The router's clock: it stands still until a read of the routes moves it. */
    private val clock = TestClock(System.currentTimeMillis())

    private val events = CopyOnWriteArrayList<ObservedEvent>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            events += event
        }
    }

    /**
     * A lease store whose reads of the routes run [reading] and then name the [owners] it gives, none by default: every
     * command of a node with no route reads them again.
     */
    private class Routes(
        private val owners: suspend (LeaseGroup) -> List<Lease> = { emptyList() },
        private val reading: suspend () -> Unit = {},
    ) : LeaseStore by InMemoryLeaseStore() {
        val reads = AtomicInteger()

        override suspend fun owners(group: LeaseGroup): List<Lease> {
            reads.incrementAndGet()
            reading()
            return owners.invoke(group)
        }
    }

    /** A wait of node-3's that ends [within] milliseconds from the router's now. */
    private fun waitOf(within: Long): WaitContext =
        WaitContext(
            "w-${cluster.nextId()}",
            Origin(CONTEXT, "node-3"),
            listOf(Hop.committed(CONTEXT)),
            clock.millis() + within,
        )

    /**
     * The router of node-3, which holds nothing and whose routes name nobody yet, reading them from [routes]; the
     * members it knows are those [membership] read, none when not given.
     */
    private fun routerOf(one: TestNode, routes: LeaseStore, membership: ServiceMembership? = null): PartitionedRouter {
        val ownership = PartitionOwnership(
            one.ownership.group,
            "node-3",
            { "node-3.internal:7070" },
            cluster.partitions,
            routes,
            cluster.options,
            membership = membership,
        )
        return PartitionedRouter(listOf(ownership), cluster.channel, cluster.options, observer, clock)
    }

    /** [command] routed by this router with [wait], run by [one]'s coordinator when it runs here. */
    private suspend fun PartitionedRouter.routed(one: TestNode, command: Command<*>, wait: WaitContext?): Settlement =
        route(one.model, command, wait) { one.coordinator.executeHere(one.model, command, wait) }

    private val lookups get() = events.filterIsInstance<ObservedEvent.RouteLookedUp>().map { it.outcome }
    private val refused get() = events.filterIsInstance<ObservedEvent.Refused>().map { it.code }

    /** [settlement] withdrew its command at its wait's deadline: not executed, and said so. */
    private fun withdrawn(settlement: Settlement) {
        settlement.committed.status.assert().isEqualTo(CommandResult.Status.FAILED)
        settlement.committed.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        settlement.committed.error!!.message.assert().contains("while the routes of", "withdrawn, not executed")
    }

    /**
     * #8827: the read hangs until the lookup's own bound ends it (on the test's virtual time), the wait's deadline
     * passed meanwhile; the routes are taken as unreadable and name no owner.
     */
    @Test
    fun `a route lookup still reading at the wait's deadline is withdrawn and runs nowhere`() {
        val one = runBlocking { cluster.start("node-1").single().also { cluster.awaitStable() } }
        val routes = Routes {
            clock.advance(1.seconds)
            awaitCancellation()
        }
        val router = routerOf(one, routes)
        val command = one.command("acc-1")
        lateinit var settlement: Settlement
        runTest { settlement = router.routed(one, command, waitOf(within = 100)) }

        one.decided.assert().isEmpty()
        withdrawn(settlement)
        routes.reads.get().assert().isEqualTo(1)
        lookups.assert().containsExactly(ObservedEvent.RouteLookedUp.Outcome.FAILED)
        refused.assert().containsExactly(ResultCodes.WAIT_TIMEOUT)
        events.filterIsInstance<ObservedEvent.ForwardFailed>().assert().isEmpty()
        cluster.events.assert().doesNotContain("append acc-1")
    }

    /** #8827: the read ends within its own bound but past the wait's deadline, naming no owner. */
    @Test
    fun `a route lookup that ends past the wait's deadline naming no owner is withdrawn and runs nowhere`(): Unit =
        runBlocking {
            val (one) = cluster.start("node-1")
            cluster.awaitStable()
            val routes = Routes { clock.advance(1.seconds) }
            val settlement = routerOf(one, routes).routed(one, one.command("acc-1"), waitOf(within = 100))

            one.decided.assert().isEmpty()
            withdrawn(settlement)
            lookups.assert().containsExactly(ObservedEvent.RouteLookedUp.Outcome.NONE)
            refused.assert().containsExactly(ResultCodes.WAIT_TIMEOUT)
            cluster.events.assert().doesNotContain("append acc-1")
        }

    /**
     * A command that waits for another command's read of the routes ([RouteLookup]'s one read at a time) and takes it,
     * the wait's deadline passed meanwhile: it is withdrawn too, as the one that read.
     */
    @Test
    fun `a command waiting for another's route lookup past its wait's deadline is withdrawn and runs nowhere`(): Unit =
        runBlocking {
            val (one) = cluster.start("node-1")
            cluster.awaitStable()
            val reading = CompletableDeferred<Unit>()
            val read = CompletableDeferred<Unit>()
            val routes = Routes {
                reading.complete(Unit)
                read.await()
            }
            val router = routerOf(one, routes)
            val first = async { router.routed(one, one.command("acc-1"), waitOf(within = 100)) }
            reading.await()
            // Runs until it waits for the first one's read: the lookup's lock, which that read holds.
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                router.routed(one, one.command("acc-2"), waitOf(within = 100))
            }
            second.isActive.assert().isTrue()
            clock.advance(1.seconds)
            read.complete(Unit)

            withdrawn(first.await())
            withdrawn(second.await())
            one.decided.assert().isEmpty()
            lookups.assert().containsExactly(
                ObservedEvent.RouteLookedUp.Outcome.NONE,
                ObservedEvent.RouteLookedUp.Outcome.NONE,
            )
            refused.assert().containsExactly(ResultCodes.WAIT_TIMEOUT, ResultCodes.WAIT_TIMEOUT)
        }

    /**
     * The routes, read past the wait's deadline, name an owner: the command is withdrawn by the lookup, never offered
     * to the owner, and answered as one whose routes were being read when its wait ended.
     */
    @Test
    fun `a route lookup that names an owner past the wait's deadline is withdrawn before the forward`(): Unit =
        runBlocking {
            val (one) = cluster.start("node-1")
            cluster.awaitStable()
            // node-3 knows node-1 as a member; the routes it reads name node-1 the owner of every partition.
            val membership = ServiceMembership(SERVICE, "node-3", { "node-3.internal:7070" }, cluster.leases)
            membership.refresh()
            val routes = Routes(owners = { cluster.leases.owners(it) }, reading = { clock.advance(1.seconds) })
            val router = routerOf(one, routes, membership)
            val settlement = router.routed(one, one.command("acc-1"), waitOf(within = 100))

            one.decided.assert().isEmpty()
            withdrawn(settlement)
            lookups.assert().containsExactly(ObservedEvent.RouteLookedUp.Outcome.OWNER)
            refused.assert().containsExactly(ResultCodes.WAIT_TIMEOUT)
            cluster.connects.assert().isEmpty()
            cluster.forwards.assert().isEmpty()
        }

    /** Control: a detached command (no wait) is bound by no deadline: it runs here once the read is cut, as before. */
    @Test
    fun `a detached command whose routes cannot be read still runs here`() {
        val one = runBlocking { cluster.start("node-1").single().also { cluster.awaitStable() } }
        val routes = Routes {
            clock.advance(1.seconds)
            awaitCancellation()
        }
        val router = routerOf(one, routes)
        val command = one.command("acc-1")
        lateinit var settlement: Settlement
        runTest { settlement = router.routed(one, command, null) }

        settlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        one.decided.assert().containsExactly(command.id)
        one.leaseHeld[command.id].assert().isEqualTo("false")
        lookups.assert().containsExactly(ObservedEvent.RouteLookedUp.Outcome.FAILED)
        refused.assert().isEmpty()
    }

    /** Control: routes read before the wait's deadline, naming no owner: the command runs here without the lease. */
    @Test
    fun `a route lookup that ends before the wait's deadline lets the command run here`(): Unit = runBlocking {
        val (one) = cluster.start("node-1")
        cluster.awaitStable()
        val routes = Routes { clock.advance(1.seconds) }
        val command = one.command("acc-1")
        val settlement = routerOf(one, routes).routed(one, command, waitOf(within = 5_000))

        settlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        one.decided.assert().containsExactly(command.id)
        one.leaseHeld[command.id].assert().isEqualTo("false")
        lookups.assert().containsExactly(ObservedEvent.RouteLookedUp.Outcome.NONE)
        refused.assert().isEmpty()
    }

    /** Control: a command that began to run before its wait's deadline is not withdrawn when the deadline passes. */
    @Test
    fun `a command whose wait ends while it runs here is not withdrawn`(): Unit = runBlocking {
        val (one) = cluster.start("node-1")
        cluster.awaitStable()
        val router = routerOf(one, Routes())
        val command = one.command("acc-1")
        val wait = waitOf(within = 100)
        val settlement = router.route(one.model, command, wait) {
            clock.advance(1.seconds)
            one.coordinator.executeHere(one.model, command, wait)
        }

        settlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        one.decided.assert().containsExactly(command.id)
        refused.assert().isEmpty()
    }
}
