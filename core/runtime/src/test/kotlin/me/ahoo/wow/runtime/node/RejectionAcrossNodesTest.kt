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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.cluster.Account
import me.ahoo.wow.runtime.cluster.Deposit
import me.ahoo.wow.runtime.cluster.Deposited
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * #7288 across nodes, the reporter's shape: node-1 takes a command whose partition node-2 owns, node-2 rejects it with
 * an event, and the default wait waits for the snapshot, which node-2's snapshot subscription signals to node-1. The
 * caller is answered with the rejection whichever reaches node-1 first: node-2's reply, or the snapshot's signal. The
 * order is held on the test's side: node-2's reply waits for node-1 to have taken the signal, or node-2's snapshot
 * store holds the hop until the answer is in.
 */
class RejectionAcrossNodesTest : ServiceNodeFixtures() {
    private val inMemory = InMemoryBackends(partitions = PARTITIONS)
    private val stored = InMemorySnapshotStore()

    /** While not null, the snapshot store's writes wait for it, once they completed [holding]. */
    @Volatile
    private var held: CompletableDeferred<Unit>? = null
    private val holding = CompletableDeferred<Unit>()
    private val snapshots = object : SnapshotStore by stored {
        override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
            hold()
            return stored.save(snapshot)
        }

        override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
            hold()
            return stored.saveAll(snapshots)
        }

        private suspend fun hold() {
            held?.let {
                holding.complete(Unit)
                it.await()
            }
        }
    }
    private val backends =
        BackendFactory { inMemory.backends(it).copyWith(snapshots = SnapshotTargets.single(snapshots)) }

    @AfterEach
    fun release() {
        held?.complete(Unit)
    }

    /** The account of [context], whose deposit of a negative amount is rejected with an event. */
    private fun refusing(context: String): AggregateModel<Account> = aggregate<Account>(context, "account") {
        initial { Account() }
        decide<Deposit>(Creation.ALLOWED) { _, body ->
            if (body.amount < 0) {
                Decision.reject(REFUSED, "A deposit adds money.", events = listOf(Deposited(0)))
            } else {
                Decision.events(Deposited(body.amount))
            }
        }
        evolve<Deposited> { balance += it.amount }
    }

    /** node-1 and node-2, and an account created through node-1 whose partition node-2 owns. */
    private suspend fun accountOfNodeTwo(): Pair<ServiceNode, String> {
        val one = node("node-1", backends = backends, model = ::refusing)
        val two = node("node-2", backends = backends, model = ::refusing)
        one.start()
        two.start()
        val names = listOf("node-1", "node-2")
        eventually(15.seconds) {
            one.context(BANK).ownership.routes.owners.mapValues { it.value.node } == Hrw.assignment(names, PARTITIONS)
        }
        val id = (0 until 64).map { "acc-$it" }.first {
            Hrw.owner(
                Partitioner.partitionOf(AggregateType(BANK, "account").ref(TENANT, it), PARTITIONS),
                names,
                PARTITIONS,
            ) == "node-2"
        }
        one.gateway.execute(deposit(id = id)).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        return one to id
    }

    private fun CommandResult.assertRejection(id: String) {
        status.assert().isEqualTo(CommandResult.Status.REJECTED)
        error!!.code.assert().isEqualTo(REFUSED)
        hop.assert().isEqualTo(Hop.committed(BANK))
        function.assert().isEqualTo(FunctionInfo(FunctionKind.COMMAND, BANK, "account", "Deposit"))
        ref.id.assert().isEqualTo(id)
        version.assert().isEqualTo(2)
        results.assert().isEmpty()
    }

    @Test
    fun `the rejection is answered when the snapshot's signal reaches node-1 before node-2's reply`(): Unit =
        runBlocking {
            val (one, id) = accountOfNodeTwo()
            val signalled = CompletableDeferred<CommandResult>()
            replyGate = CompletableDeferred<Unit>().also { gate ->
                signalTaken = {
                    if (it.result.ref.id == id) {
                        signalled.complete(it.result)
                        gate.complete(Unit)
                    }
                }
            }

            val answer = withTimeout(10.seconds) {
                one.gateway.execute(deposit(id = id, amount = -1, wait = WaitPlan.DEFAULT))
            }
            answer.assertRejection(id)
            signalled.await().copyWith(signalTime = answer.signalTime).assert().isEqualTo(answer)
        }

    @Test
    fun `the rejection is answered when node-2's reply reaches node-1 before the snapshot's signal`(): Unit =
        runBlocking {
            val (one, id) = accountOfNodeTwo()
            val signalled = CompletableDeferred<CommandResult>()
            signalTaken = { if (it.result.ref.id == id) signalled.complete(it.result) }
            held = CompletableDeferred()

            val answer = withTimeout(10.seconds) {
                one.gateway.execute(deposit(id = id, amount = -1, wait = WaitPlan.DEFAULT))
            }
            answer.assertRejection(id)
            // The snapshot reached the rejection's stream and is held: its signal comes after the answer, to no wait.
            withTimeout(10.seconds) { holding.await() }
            signalled.isCompleted.assert().isFalse()
            held!!.complete(Unit)
            withTimeout(10.seconds) { signalled.await() }.copyWith(signalTime = answer.signalTime)
                .assert().isEqualTo(answer)
            one.waits.size.assert().isEqualTo(0)
        }

    private companion object {
        const val PARTITIONS = 16
        const val REFUSED = "bank.account.refused"
    }
}
