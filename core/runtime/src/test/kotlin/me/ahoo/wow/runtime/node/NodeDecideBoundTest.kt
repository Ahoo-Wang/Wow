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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.ExecutorOptions
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.Account
import me.ahoo.wow.runtime.cluster.Deposit
import me.ahoo.wow.runtime.cluster.Deposited
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.subscription.eventually
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A node bounds its commands' decisions with the watch it starts (#8484): a deposit whose decide function never
 * returns is answered `wow.command.decide-timeout` once its aggregate's bound has passed, having committed nothing, and
 * the aggregate's next command commits.
 */
class NodeDecideBoundTest {
    private val channel = LoopbackClusterChannel()
    private var node: ServiceNode? = null

    @AfterEach
    fun stop(): Unit = runBlocking {
        node?.stop()
    }

    /** The account of [BANK], whose decide function never returns for a deposit of 0. */
    private val hanging = aggregate<Account>(BANK, "account") {
        initial { Account() }
        decideSuspending<Deposit>(Creation.ALLOWED) { _, body ->
            if (body.amount == 0) awaitCancellation()
            Decision.events(Deposited(body.amount))
        }
        evolve<Deposited> { balance += it.amount }
    }

    private fun deposit(amount: Int) = ServerCommandRequest(
        context = BANK,
        aggregate = "account",
        command = "Deposit",
        body = CommandBody.of("""{"amount":$amount}"""),
        caller = Caller("t"),
        aggregateId = "a-1",
        wait = WaitPlan.COMMITTED,
    )

    /** A node of [hanging] with [executor]'s options, started (on standby when [standby] says so). */
    private suspend fun started(executor: (ExecutorOptions) -> ExecutorOptions, standby: Boolean = false): ServiceNode {
        val options = fastNodeOptions().let { it.copyWith(executor = executor(it.executor)) }
        return ServiceNode(
            NODE_SERVICE,
            "node-1",
            "node-1.internal:9090",
            listOf(hanging),
            accountsManifest(BANK),
            InMemoryBackends(),
            channel,
            options = options,
        ).also {
            node = it
            channel.bind(it.address, it.forwardHandler)
            it.start(standby)
        }
    }

    /** A hung deposit is answered as timed out, and the next one is the account's first commit. */
    private suspend fun boundsDecisions(node: ServiceNode) {
        val hung = withTimeout(WITHIN) { node.gateway.execute(deposit(0)) }
        hung.status.assert().isEqualTo(CommandResult.Status.FAILED)
        hung.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_DECIDE_TIMEOUT)
        hung.error!!.message.assert().contains("ran past their bound of $BOUND", "committed nothing")

        val next = withTimeout(WITHIN) { node.gateway.execute(deposit(1)) }
        next.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        // The hung deposit committed nothing: the next one is the account's first commit.
        next.version.assert().isEqualTo(1)
    }

    @Test
    fun `a node should answer a decision that runs past its bound as timed out, and run the next command`(): Unit =
        runBlocking {
            boundsDecisions(started({ it.copyWith(decideTimeout = BOUND) }))
        }

    @Test
    fun `an aggregate type's own bound should hold where the node bounds nothing else`(): Unit = runBlocking {
        val node = started({
            it.copyWith(decideTimeout = Duration.INFINITE, decideTimeouts = mapOf(hanging.type to BOUND))
        })
        boundsDecisions(node)
    }

    @Test
    fun `a node started on standby should bound its decisions once activated`(): Unit = runBlocking {
        val node = started({ it.copyWith(decideTimeout = BOUND) }, standby = true)
        node.activate("operator")
        eventually { !node.standby }
        boundsDecisions(node)
    }

    private companion object {
        const val BANK = "bank"
        val BOUND = 300.milliseconds

        /** Longer than the default wait, so the bound answers first only by its own doing. */
        val WITHIN = 10.seconds
    }
}
