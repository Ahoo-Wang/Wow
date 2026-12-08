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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * A request id reused on another aggregate, as the kernel answers it through the simulation's block log, in both of its
 * keys: across the type ([Rules.CORRECT]), and within a partition when each node keeps its claims ([Rules.NODE_CLAIMS],
 * MongoDB's shape).
 *
 * The same case runs on every log, each asserting what its own request key meets (#8545): the in-memory log
 * (`KernelRequestReuseTest`), PostgreSQL (`PostgresRequestReuseTest`), MongoDB (`MongoRequestReuseTest`) and the
 * simulation's block log in both of its keys (`BlockLogRequestReuseTest`).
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

    /** An aggregate of the type whose partition is, or is not, [of]'s. */
    private fun cart(of: AggregateRef, samePartition: Boolean, name: String = "cart"): AggregateRef =
        generateSequence(1) { it + 1 }.map { model.type.ref("t", "$name-$it") }.first {
            (Partitioner.partitionOf(it, PARTITIONS) == Partitioner.partitionOf(of, PARTITIONS)) == samePartition
        }

    @ParameterizedTest
    @EnumSource(Rules::class, names = ["CORRECT", "NODE_CLAIMS"])
    fun `a request id committed on one aggregate and sent on another is reused where the log's key meets it`(
        rules: Rules,
    ): Unit = runBlocking {
        val log = BlockLog(BlockStore(rules), 1, PARTITIONS)
        // A node that keeps its claims keys a request within a partition.
        val requestKeySpansType = rules != Rules.NODE_CLAIMS
        for (recentRequests in listOf(0, KernelOptions().recentRequests)) {
            // None: the lookup before deciding meets it; the default: a pure decide appends, and the key meets it.
            val kernel = Kernel(log, options = KernelOptions(recentRequests = recentRequests))
            var sequence = 0
            suspend fun send(ref: AggregateRef, assigned: Boolean = false): CommandOutcome = kernel.execute(
                model,
                Command("c-$recentRequests-${++sequence}", "r-$recentRequests", ref, Add(1), assigned = assigned),
            )
            val first = model.type.ref("t", "first-$recentRequests")
            val committed = send(first) as CommandOutcome.Committed
            // The same partition: every log's request key meets it.
            val beside = cart(first, samePartition = true, name = "cart-$recentRequests")
            (send(beside) as CommandOutcome.Rejected).rejection.code
                .assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
            log.read(beside).toList().assert().isEmpty()
            // Another partition: a key across the type meets it; MongoDB's, per partition, does not: it commits.
            val elsewhere = cart(first, samePartition = false, name = "cart-$recentRequests")
            val outcome = send(elsewhere)
            if (requestKeySpansType) {
                (outcome as CommandOutcome.Rejected).rejection.code
                    .assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
                log.read(elsewhere).toList().assert().isEmpty()
            } else {
                outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
                log.read(elsewhere).toList().size.assert().isEqualTo(1)
            }
            // A creation whose id admission chose, aimed at its request's partition: its request's commit.
            val aimed = cart(first, samePartition = true, name = "aimed-$recentRequests")
            (send(aimed, assigned = true) as CommandOutcome.AlreadyCommitted).stream
                .assert().isEqualTo(committed.stream)
        }
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
