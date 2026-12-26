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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Two contexts on one store, as most services place them: unlike two log groups of one context, which
 * [ContextBackends] refuses there, their checkpoints are kept apart by the contexts' names (#11118).
 */
class SharedCheckpointStoreTest : ServiceNodeFixtures() {
    private val backing = InMemoryBackends(PARTITIONS)
    private val checkpoints = InMemoryCheckpointStore()
    private val projected = CopyOnWriteArrayList<String>()

    private fun bankAndLedger(name: String) = node(
        name,
        BANK,
        LEDGER,
        backends = { context -> backing.backends(context).copyWith(checkpoints = checkpoints) },
        subscriptions = { context ->
            listOf(
                Subscription(PROJECTOR, SubscriptionFilter(context.context)) { entry ->
                    projected += "${context.context}:${entry.stream.ref.id}@${entry.stream.version}"
                },
            )
        },
    )

    /** The checkpoint of [context]'s projector in the partition of the account `a-1`. */
    private suspend fun projectedTo(context: String): Long? {
        val partition = Partitioner.partitionOf(AggregateType(context, "account").ref(TENANT, "a-1"), PARTITIONS)
        return checkpoints.loadCheckpoint(
            CheckpointGroup.of(LeaseGroup.of(NODE_SERVICE, context)),
            PROJECTOR,
            partition
        )
            ?.position
    }

    @Test
    fun `one context's checkpoints leave the other's where they are`(): Unit = runBlocking {
        val first = bankAndLedger("node-a").also { it.start() }
        first.gateway.execute(deposit(BANK, id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { "bank:a-1@1" in projected }
        first.stop()
        projectedTo(BANK).assert().isEqualTo(1L)
        projectedTo(LEDGER).assert().isEqualTo(0L)

        val second = bankAndLedger("node-b").also { it.start() }
        second.gateway.execute(deposit(LEDGER, id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        second.gateway.execute(deposit(BANK, id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { projected.containsAll(listOf("ledger:a-1@1", "bank:a-1@2")) }
        projected.count { it == "bank:a-1@1" }.assert().isEqualTo(1)
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
