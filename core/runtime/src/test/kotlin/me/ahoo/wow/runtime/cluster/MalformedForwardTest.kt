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

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.wait.AcceptedCommands
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * #7303 in a forward: a newer node of the service forwards a command whose body gives a property the owner's command
 * type does not have yet. The owner reads the body as a port reads one and refuses it, as the port refuses it, never
 * committing it without the property; the sender does not run it in its place.
 */
class MalformedForwardTest : ClusterTestCase() {
    /** [wire] with a body that gives the deposit's amount and a property the deposit does not have. */
    private fun newer(wire: CommandWire): CommandWire =
        wire.copyWith(body = ClusterCodec.mapper.readTree("""{"amount":5,"giftNote":"for you"}"""))

    private fun CommandResult.assertRefused() {
        status.assert().isEqualTo(CommandResult.Status.REJECTED)
        // As admission: the request id was not looked up, so it says nothing of an earlier attempt (#10749).
        hop.assert().isEqualTo(Hop.accepted(CONTEXT))
        error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        error!!.message.assert().isEqualTo("The body is not a bank.account.Deposit.")
        error!!.violations.assert()
            .containsExactly(Violation.of("giftNote", "unknown-property", "Not a property of its type."))
        version.assert().isNull()
    }

    @Test
    fun `the owner answers a body its command type does not read with the port's refusal, and runs nothing`(): Unit =
        runBlocking {
            val (owner) = cluster.start("node-1")
            cluster.awaitStable()
            val endpoint = ForwardEndpoint(owner.coordinator, listOf(owner.model), listOf(owner.ownership))
            val command = owner.command("acc-1")
            val later = System.currentTimeMillis() + 10_000
            val forward = ForwardCommand(command = newer(ClusterCodec.wire(owner.model, command)), deadline = later)

            val reply = endpoint.forward(forward)

            reply.refused.assert().isNull()
            reply.result!!.assertRefused()
            reply.result!!.commandId.assert().isEqualTo(command.id)
            reply.result!!.function.name.assert().isEqualTo("Deposit")
            reply.reached.assert().isEmpty()
            owner.decided.assert().isEmpty()
        }

    @Test
    fun `the owner refuses a forward whose command or caller its own type refuses, and runs nothing (#8089)`(): Unit =
        runBlocking {
            val (owner) = cluster.start("node-1")
            cluster.awaitStable()
            val endpoint = ForwardEndpoint(owner.coordinator, listOf(owner.model), listOf(owner.ownership))
            val wire = ClusterCodec.wire(owner.model, owner.command("acc-1"))
            val later = System.currentTimeMillis() + 10_000
            // Command's own rules, and its caller's, which the codec does not restate.
            val refused = mapOf(
                wire.copyWith(requestId = "") to "A command needs a request id.",
                wire.copyWith(expectedVersion = -1) to "An expected version is never negative.",
                wire.copyWith(caller = CallerWire(tenantId = " ")) to "A caller's tenant is not blank.",
            )
            // No result can name a command with a blank id: the forward is refused as one the owner could not read.
            endpoint.forward(ForwardCommand(command = wire.copyWith(id = ""), deadline = later)).refused.assert()
                .isEqualTo(Refusal.MALFORMED)
            refused.forEach { (command, message) ->
                val reply = endpoint.forward(ForwardCommand(command = command, deadline = later))

                reply.refused.assert().isNull()
                val result = reply.result!!
                result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                result.error!!.message.assert().isEqualTo(message)
            }
            owner.decided.assert().isEmpty()
        }

    @Test
    fun `the sender's settlement is the owner's refusal, and it does not run the command in the owner's place`(): Unit =
        runBlocking {
            val (one, two) = cluster.start("node-1", "node-2")
            cluster.awaitStable()
            val id = (0 until 64).map { "acc-$it" }.first { ownerOf(it) == "node-2" }
            val owner = ForwardEndpoint(two.coordinator, listOf(two.model), listOf(two.ownership))
            // node-1 is the newer node: its body has the property, which node-2's command type does not have yet.
            val router = PartitionedRouter(
                listOf(one.ownership),
                { _, request -> owner.forward(request.copy(command = newer(request.command))) },
                cluster.options,
            )
            val command = one.command(id)

            val settlement = router.route(one.model, command, null) {
                one.coordinator.executeHere(one.model, command, null)
            }

            settlement.committed.assertRefused()
            settlement.failed.assert().isTrue()
            settlement.rejection.assert().isNull()
            one.decided.assert().isEmpty()
            two.decided.assert().isEmpty()
        }

    /**
     * What [sender] answers `accepted` and runs apart from its caller, each forward going through [forward]: retried for
     * a short while, then recorded in the cluster's ledger.
     */
    private fun accepting(sender: TestNode, forward: suspend (ForwardCommand) -> ForwardReply) = WaitCoordinator(
        sender.coordinator.executor,
        WaitRegistry(),
        SubscriptionDirectory.NONE,
        SignalSender.NONE,
        Origin(SERVICE, sender.name),
        router = PartitionedRouter(listOf(sender.ownership), { _, request -> forward(request) }, cluster.options),
        accepted = AcceptedCommands(
            CONTEXT,
            { SkipLedger(cluster.ledger, cluster.partitions) },
            options = AcceptedCommands.Options(
                retryWindow = 200.milliseconds,
                initialBackoff = 5.milliseconds,
                maxBackoff = 20.milliseconds,
            ),
        ),
    )

    @Test
    fun `a command answered at accepted is retried, then parked, when its owner cannot read its body`(): Unit =
        runBlocking {
            cluster = TestCluster(leaseClock = FROZEN_LEASES)
            val (one, two) = cluster.start("node-1", "node-2")
            cluster.awaitStable()
            val id = (0 until 64).map { "acc-$it" }.first { ownerOf(it) == "node-2" }
            val owner = ForwardEndpoint(two.coordinator, listOf(two.model), listOf(two.ownership))
            val forwards = AtomicInteger()
            val sender = accepting(one) {
                forwards.incrementAndGet()
                owner.forward(it.copy(command = newer(it.command)))
            }
            val command = one.command(id, wait = WaitPlan.ACCEPTED)

            // It ends once the command, which runs apart from its caller, is through.
            val answer = coroutineScope { sender.accept(one.model, command, this) }

            answer.hop.assert().isEqualTo(Hop.accepted(CONTEXT))
            answer.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            forwards.get().assert().isGreaterThan(1)
            val parked = cluster.ledger.parked(SubscriptionId(CONTEXT, AcceptedCommands.SUBSCRIPTION), command.ref)!!
            parked.skipOnly.assert().isTrue()
            parked.reason.assert()
                .contains(command.id, command.requestId)
                .contains(FrameworkCodes.COMMAND_UNKNOWN, FrameworkCodes.COMMAND_MALFORMED)
                .doesNotContain("giftNote", "for you", "The body is not")
            one.decided.assert().isEmpty()
            two.decided.assert().isEmpty()
        }

    @Test
    fun `a command answered at accepted commits once when its owner reads its body by the time it is retried`(): Unit =
        runBlocking {
            cluster = TestCluster(leaseClock = FROZEN_LEASES)
            val (one, two) = cluster.start("node-1", "node-2")
            cluster.awaitStable()
            val id = (0 until 64).map { "acc-$it" }.first { ownerOf(it) == "node-2" }
            val owner = ForwardEndpoint(two.coordinator, listOf(two.model), listOf(two.ownership))
            val forwards = AtomicInteger()
            // The owner is upgraded after it refused the first forward.
            val sender = accepting(one) {
                owner.forward(if (forwards.incrementAndGet() == 1) it.copy(command = newer(it.command)) else it)
            }
            val command = one.command(id, wait = WaitPlan.ACCEPTED)

            coroutineScope { sender.accept(one.model, command, this) }

            forwards.get().assert().isEqualTo(2)
            two.decided.assert().containsExactly(command.id)
            cluster.events.filter { it == "append $id" }.assert().hasSize(1)
            cluster.ledger.parked(SubscriptionId(CONTEXT, AcceptedCommands.SUBSCRIPTION), command.ref).assert().isNull()
        }
}
