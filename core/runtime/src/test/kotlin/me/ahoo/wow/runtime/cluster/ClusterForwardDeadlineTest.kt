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

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.wait.ExecutionDeadline
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * #10422: when `wow.cluster.forward-timeout` is unset (`null`), a forward follows its command's wait deadline (or
 * inherited [ExecutionDeadline]), and falls back to `wow.wait.default-timeout` only when the command has neither; an
 * explicit `forwardTimeout` still caps every forward.
 */
class ClusterForwardDeadlineTest : ClusterTestCase() {
    @Test
    fun `an unset forward timeout follows the caller wait past the default wait and bounds waitless commands by defaultWait`():
        Unit = runBlocking {
        val (one) = cluster.start("node-1", "node-2")
        cluster.awaitStable()
        val id = (0 until 64).map { "acc-$it" }.first { ownerOf(it) == "node-2" }

        val defaultWait = 120.milliseconds
        val grace = 80.milliseconds
        val ownerReplyDelay = 300.milliseconds // Past defaultWait + grace (200ms), well within caller's 1.5s wait.
        val slowChannel = object : ClusterChannel {
            override val answerGrace: Duration = grace

            override suspend fun forward(address: String, request: ForwardCommand): ForwardReply {
                delay(ownerReplyDelay)
                return cluster.channel.forward(address, request)
            }
        }
        val unsetRouter = PartitionedRouter(
            listOf(one.ownership),
            slowChannel,
            fastOptions(forwardTimeout = null),
            defaultWait = defaultWait,
        )

        // Waited command: owner answers past defaultWait + grace and before the wait ends -> commit succeeds.
        val waited = unsetRouter.routeOn(one, one.command(id), one.waitOf(1_500.milliseconds))
        waited.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        // Wait-less command with inherited ExecutionDeadline: follows ExecutionDeadline -> commit succeeds.
        val inherited = withContext(ExecutionDeadline(System.currentTimeMillis() + 1_500L)) {
            unsetRouter.routeOn(one, one.command(id), null)
        }
        inherited.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        // Wait-less command without ExecutionDeadline: ends at defaultWait + grace -> wow.command.unknown.
        val waitless = unsetRouter.routeOn(one, one.command(id), null)
        waitless.committed.status.assert().isEqualTo(CommandResult.Status.FAILED)
        waitless.committed.error!!.code.assert().isEqualTo(ResultCodes.UNKNOWN)

        // Explicit forwardTimeout set: caps even a waited command -> wow.command.unknown past cap + grace.
        val cappedRouter = PartitionedRouter(
            listOf(one.ownership),
            slowChannel,
            fastOptions(forwardTimeout = defaultWait),
            defaultWait = 5.seconds,
        )
        val capped = cappedRouter.routeOn(one, one.command(id), one.waitOf(1_500.milliseconds))
        capped.committed.status.assert().isEqualTo(CommandResult.Status.FAILED)
        capped.committed.error!!.code.assert().isEqualTo(ResultCodes.UNKNOWN)
    }

    @Test
    fun `forward deadline matches caller wait, ExecutionDeadline, defaultWait, or explicit cap`(): Unit = runBlocking {
        val (one) = cluster.start("node-1", "node-2")
        cluster.awaitStable()
        val id = (0 until 64).map { "acc-$it" }.first { ownerOf(it) == "node-2" }

        val now = 1_000_000L
        val clock = clockOf { now }
        val seenDeadline = AtomicLong()
        val channel = ClusterChannel { address, request ->
            seenDeadline.set(request.deadline)
            cluster.channel.forward(address, request)
        }
        val unset = PartitionedRouter(
            listOf(one.ownership),
            channel,
            ClusterOptions(),
            clock = clock,
            defaultWait = 12.seconds,
        )

        unset.routeOn(one, one.command(id), one.waitOf(30.seconds, now))
        seenDeadline.get().assert().isEqualTo(now + 30.seconds.inWholeMilliseconds)

        withContext(ExecutionDeadline(now + 45.seconds.inWholeMilliseconds)) {
            unset.routeOn(one, one.command(id), null)
        }
        seenDeadline.get().assert().isEqualTo(now + 45.seconds.inWholeMilliseconds)

        unset.routeOn(one, one.command(id), null)
        seenDeadline.get().assert().isEqualTo(now + 12.seconds.inWholeMilliseconds)

        val capped = PartitionedRouter(
            listOf(one.ownership),
            channel,
            fastOptions(forwardTimeout = 5.seconds),
            clock = clock,
            defaultWait = 12.seconds,
        )
        capped.routeOn(one, one.command(id), one.waitOf(30.seconds, now))
        seenDeadline.get().assert().isEqualTo(now + 5.seconds.inWholeMilliseconds)

        capped.routeOn(one, one.command(id), one.waitOf(2.seconds, now))
        seenDeadline.get().assert().isEqualTo(now + 2.seconds.inWholeMilliseconds)

        capped.routeOn(one, one.command(id), null)
        seenDeadline.get().assert().isEqualTo(now + 5.seconds.inWholeMilliseconds)

        assertThrows<IllegalArgumentException> {
            PartitionedRouter(listOf(one.ownership), channel, ClusterOptions(), defaultWait = Duration.ZERO)
        }
    }

    private suspend fun PartitionedRouter.routeOn(node: TestNode, command: Command<*>, wait: WaitContext?): Settlement =
        route(node.model, command, wait) { node.coordinator.executeHere(node.model, command, wait) }

    private fun TestNode.waitOf(within: Duration, now: Long = System.currentTimeMillis()): WaitContext =
        WaitContext(
            "w-${cluster.nextId()}",
            Origin("bank", name),
            listOf(Hop.committed(CONTEXT)),
            now + within.inWholeMilliseconds,
        )
}
