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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.TraceContext
import org.junit.jupiter.api.Test
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * Passive mismatch routing hints ([RoutingHintSlot]) on [PartitionedRouter]'s cross-node forwarding slow path and
 * propagation across [me.ahoo.wow.runtime.wait.WaitCoordinator] and [me.ahoo.wow.runtime.wait.CommittedWaitFastPath].
 */
class RoutingHintSlotTest : ClusterTestCase() {
    @Test
    fun `record formats valid hints and ignores malformed context, slot, modulus, or ownerNode values`() {
        val slot = RoutingHintSlot()
        slot.value.assert().isNull()

        // Invalid slot bounds.
        slot.record("shop", -1, 64, "node-2")
        slot.record("shop", Partitioner.SLOTS, 64, "node-2")
        // Invalid modulus (non-positive, non-power-of-two, above SLOTS).
        slot.record("shop", 10, 0, "node-2")
        slot.record("shop", 10, -4, "node-2")
        slot.record("shop", 10, 3, "node-2")
        slot.record("shop", 10, Partitioner.SLOTS * 2, "node-2")
        // Invalid context or ownerNode (empty, whitespace, CR/LF, semicolon, equals, control char, non-ASCII, > 256).
        listOf(
            "",
            "node 2",
            "node\t2",
            "node\r\nX-Evil: 1",
            "node\n2",
            "node;o=evil",
            "node=2",
            "node\u0000",
            "node\u007F",
            "node-中文",
            "n".repeat(257),
        ).forEach { bad ->
            slot.record("shop", 10, 64, bad)
            slot.record(bad, 10, 64, "node-2")
        }
        slot.value.assert().isNull()

        // Valid values, including max-length 256-char visible ASCII tokens.
        val maxToken = "n".repeat(256)
        slot.record(maxToken, 0, 1, maxToken)
        slot.value.assert().isEqualTo("c=$maxToken;s=0;m=1;o=$maxToken")

        slot.record("ordering", Partitioner.SLOTS - 1, Partitioner.SLOTS, "pod-order-2.svc:7070")
        slot.value.assert()
            .isEqualTo("c=ordering;s=${Partitioner.SLOTS - 1};m=${Partitioner.SLOTS};o=pod-order-2.svc:7070")
    }

    @Test
    fun `executionExtras returns trace context directly without slot and preserves both when installed`() {
        EmptyCoroutineContext.executionExtras().assert().isSameAs(EmptyCoroutineContext)

        val trace = object : TraceContext() {
            override val fields: Map<String, String> =
                mapOf("traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
        }
        trace.executionExtras().assert().isSameAs(trace)

        val hint = RoutingHintSlot()
        hint.executionExtras()[RoutingHintSlot].assert().isSameAs(hint)

        val combined = (trace + hint).executionExtras()
        combined[RoutingHintSlot].assert().isSameAs(hint)
        combined[TraceContext].assert().isSameAs(trace)
    }

    @Test
    fun `local partition hits leave RoutingHintSlot empty for COMMITTED and HANDLED waits`(): Unit = runBlocking {
        val (one) = cluster.start("node-1", "node-2")
        cluster.awaitStable()
        val localId = (0 until 128).map { "acc-$it" }.first { ownerOf(it) == "node-1" }

        val committedHint = RoutingHintSlot()
        val committed = withContext(committedHint) { one.deposit(localId, wait = WaitPlan.COMMITTED) }
        committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        committedHint.value.assert().isNull()

        val handledHint = RoutingHintSlot()
        val handled = withContext(handledHint) { one.deposit(localId, wait = WaitPlan.of(Hop.handled(PROJECTOR))) }
        handled.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        handledHint.value.assert().isNull()
    }

    @Test
    fun `forwarded COMMITTED and HANDLED waits record exact slot, modulus, and authoritative owner`(): Unit =
        runBlocking {
            val (one) = cluster.start("node-1", "node-2")
            cluster.awaitStable()
            val remoteId = (0 until 128).map { "acc-$it" }.first { ownerOf(it) == "node-2" }
            val expectedSlot = Partitioner.slotOf(TestNode.ref(remoteId))
            val expectedHint = "c=$CONTEXT;s=$expectedSlot;m=${cluster.partitions};o=node-2"

            // COMMITTED-only goes through CommittedWaitFastPath.settleCommittedOnly.
            val committedHint = RoutingHintSlot()
            val committed = withContext(committedHint) { one.deposit(remoteId, wait = WaitPlan.COMMITTED) }
            committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            committedHint.value.assert().isEqualTo(expectedHint)

            // Multi-hop (HANDLED/SNAPSHOT) goes through WaitCoordinator.settle.
            val handledHint = RoutingHintSlot()
            val handled = withContext(handledHint) { one.deposit(remoteId, wait = WaitPlan.of(Hop.handled(PROJECTOR))) }
            handled.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            handled.hop.assert().isEqualTo(Hop.handled(PROJECTOR, CONTEXT))
            handledHint.value.assert().isEqualTo(expectedHint)
        }

    @Test
    fun `ACCEPTED-only detached execution does not populate RoutingHintSlot`(): Unit = runBlocking {
        val (one) = cluster.start("node-1", "node-2")
        cluster.awaitStable()
        val remoteId = (0 until 128).map { "acc-$it" }.first { ownerOf(it) == "node-2" }

        val detached = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hint = RoutingHintSlot()
            val accepted = withContext(hint) {
                one.coordinator.accept(one.model, one.command(remoteId, wait = WaitPlan.ACCEPTED), detached)
            }
            accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            accepted.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            hint.value.assert().isNull()
        } finally {
            detached.cancel()
        }
    }

    @Test
    fun `refused or timed-out forwards do not populate RoutingHintSlot`(): Unit = runBlocking {
        val (one) = cluster.start("node-1", "node-2")
        cluster.awaitStable()
        val remoteId = (0 until 128).map { "acc-$it" }.first { ownerOf(it) == "node-2" }

        // Peer refuses NOT_OWNER -> degrades to local execution, must NOT emit a hint pointing at peer.
        val refusingRouter = PartitionedRouter(
            listOf(one.ownership),
            { _, _ -> ForwardReply.refused(Refusal.NOT_OWNER) },
        )
        val refusedHint = RoutingHintSlot()
        val refusedCmd = one.command(remoteId)
        val refusedSettlement = withContext(refusedHint) {
            refusingRouter.route(one.model, refusedCmd, null) {
                one.coordinator.executeHere(one.model, refusedCmd, null)
            }
        }
        refusedSettlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        refusedHint.value.assert().isNull()

        // Peer times out -> UNKNOWN outcome, must NOT emit a hint pointing at the unresponsive peer.
        val stalled = CompletableDeferred<ForwardReply>()
        val hangingChannel = object : ClusterChannel {
            override val answerGrace get() = 10.milliseconds
            override suspend fun forward(address: String, request: ForwardCommand): ForwardReply = stalled.await()
        }
        val timingOutRouter = PartitionedRouter(
            listOf(one.ownership),
            hangingChannel,
            ClusterOptions(forwardTimeout = 25.milliseconds),
        )
        val timeoutHint = RoutingHintSlot()
        val timeoutCmd = one.command(remoteId)
        val timeoutSettlement = withContext(timeoutHint) {
            timingOutRouter.route(one.model, timeoutCmd, null) {
                one.coordinator.executeHere(one.model, timeoutCmd, null)
            }
        }
        timeoutSettlement.committed.error?.code.assert().isEqualTo(ResultCodes.UNKNOWN)
        timeoutHint.value.assert().isNull()
    }
}
