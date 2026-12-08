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

package me.ahoo.wow.mongo.log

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
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test

/**
 * #8545 on MongoDB, as the kernel answers through its log: the request key leads with the partition, so a request id
 * committed on one aggregate and sent on another of the type is answered `wow.command.request-id-reused` where the
 * two share a partition, and commits where they do not: the narrower key the log's contract states. A creation whose
 * id admission chose, aimed at its request's partition, is answered with its request's commit.
 */
class MongoRequestReuseTest {
    data class Add(val quantity: Int)
    data class Added(val quantity: Int)

    class Cart

    private val context = MongoLogFixture.newContext("reuse")
    private val model = aggregate<Cart>(context, "cart") {
        initial { Cart() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.quantity)) }
        evolve<Added> { }
    }
    private val log = MongoLogFixture.log(PARTITIONS, context, listOf("cart"))

    // No recent requests: every path reaches the log's request key or its lookup.
    private val kernel = Kernel(log, options = KernelOptions(recentRequests = 0))
    private var sequence = 0

    private suspend fun send(ref: AggregateRef, assigned: Boolean = false): CommandOutcome =
        kernel.execute(model, Command("c-${++sequence}", "r-shared", ref, Add(1), assigned = assigned))

    /** An aggregate of the type whose partition is, or is not, [of]'s. */
    private fun cart(of: AggregateRef, samePartition: Boolean): AggregateRef =
        generateSequence(1) { it + 1 }.map { model.type.ref("t", "cart-$it") }.first {
            (Partitioner.partitionOf(it, PARTITIONS) == Partitioner.partitionOf(of, PARTITIONS)) == samePartition
        }

    @Test
    fun `a request id committed on one aggregate and sent on another is reused in its partition, and commits elsewhere`():
        Unit = runBlocking {
        val first = model.type.ref("t", "first")
        val committed = send(first) as CommandOutcome.Committed
        val beside = cart(first, samePartition = true)
        (send(beside) as CommandOutcome.Rejected).rejection.code
            .assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
        log.read(beside).toList().assert().isEmpty()
        // Another partition's request key does not meet it: the narrower key, which commits there.
        val elsewhere = cart(first, samePartition = false)
        send(elsewhere).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        log.read(elsewhere).toList().size.assert().isEqualTo(1)
        // A creation whose id admission chose, aimed at its request's partition: the request's commit.
        val aimed = generateSequence(1) { it + 1 }.map { model.type.ref("t", "aimed-$it") }.first {
            Partitioner.partitionOf(it, PARTITIONS) == Partitioner.partitionOf(first, PARTITIONS)
        }
        (send(aimed, assigned = true) as CommandOutcome.AlreadyCommitted).stream.assert().isEqualTo(committed.stream)
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
