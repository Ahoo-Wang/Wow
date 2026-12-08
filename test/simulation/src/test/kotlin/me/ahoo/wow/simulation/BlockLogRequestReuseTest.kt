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

package me.ahoo.wow.simulation

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.simulation.BlockStore.Rules
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test

/**
 * #8545 on the block log, in both of its request keys, as the kernel answers through it: a request id committed on one
 * aggregate and sent on another of the type is `wow.command.request-id-reused` wherever the key meets it, across the
 * type when the store keys it ([Rules.CORRECT]), within a partition when each node keeps its claims ([Rules.NODE_CLAIMS],
 * MongoDB's shape), where another partition's aggregate commits.
 */
class BlockLogRequestReuseTest {
    data class Add(val quantity: Int)
    data class Added(val quantity: Int)

    class Cart

    private val model = aggregate<Cart>("sim_reuse", "cart") {
        initial { Cart() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.quantity)) }
        evolve<Added> { }
    }

    private fun cart(of: AggregateRef, samePartition: Boolean): AggregateRef =
        generateSequence(1) { it + 1 }.map { model.type.ref("t", "cart-$it") }.first {
            (Partitioner.partitionOf(it, PARTITIONS) == Partitioner.partitionOf(of, PARTITIONS)) == samePartition
        }

    @Test
    fun `a request id sent on another aggregate is reused where the key meets it, and commits where it does not`(): Unit =
        runBlocking {
            listOf(Rules.CORRECT, Rules.NODE_CLAIMS).forEach { rules ->
                val log = BlockLog(BlockStore(rules), 1, PARTITIONS)
                val kernel = Kernel(log, options = KernelOptions(recentRequests = 0))
                var sequence = 0
                suspend fun send(ref: AggregateRef) =
                    kernel.execute(model, Command("c-${++sequence}", "r-shared", ref, Add(1)))
                val first = model.type.ref("t", "first")
                send(first).assert().isInstanceOf(CommandOutcome.Committed::class.java)

                (send(cart(first, samePartition = true)) as CommandOutcome.Rejected).rejection.code
                    .assert().describedAs("$rules").isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
                val elsewhere = cart(first, samePartition = false)
                val outcome = send(elsewhere)
                if (rules == Rules.NODE_CLAIMS) {
                    outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
                    log.read(elsewhere).toList().size.assert().isEqualTo(1)
                } else {
                    (outcome as CommandOutcome.Rejected).rejection.code
                        .assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
                }
            }
        }

    private companion object {
        const val PARTITIONS = 4
    }
}
