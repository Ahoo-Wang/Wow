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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.CoveringCheckpoints
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

/** Verifies [PartitionRestarts.haltBeforeRestart] emits [NodeStepFailed] with [NodeStepFailed.Step.PARTITION_HALT]. */
@OptIn(ExperimentalCoroutinesApi::class)
class PartitionRestartsStepFailureTest {
    @Test
    fun `haltBeforeRestart failure should observe PARTITION_HALT with exception class name only`() = runTest {
        val secret = "secret-checkpoint-dsn-4321"
        val log = InMemoryEventLog(partitions = 1)
        val baseCheckpoints = InMemoryCheckpointStore()
        val currentLife = AtomicReference("life-1")
        val saveCalls = AtomicInteger(0)
        val covering = object : CoveringCheckpoints {
            override suspend fun life(): String = currentLife.get()

            override suspend fun saveAll(
                life: String,
                group: CheckpointGroup,
                checkpoints: List<Checkpoint>,
            ): Boolean {
                if (life != currentLife.get()) {
                    if (saveCalls.incrementAndGet() >= 2) {
                        throw StorageUnavailableException("halt-save-down: $secret")
                    }
                    return false
                }
                baseCheckpoints.saveAll(group, checkpoints)
                return true
            }
        }
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        }
        val group = testGroup("orders")
        val slowGate = CompletableDeferred<Unit>()
        val runtime = SubscriptionRuntime(
            group,
            log,
            baseCheckpoints,
            InMemoryFailureLedger(),
            listOf(
                Subscription("fast", SubscriptionFilter("shop")) {},
                Subscription("slow", SubscriptionFilter("shop")) { if (it.version == 2) slowGate.await() },
            ),
            SubscriptionOptions(checkpointInterval = 100.milliseconds),
            context = StandardTestDispatcher(testScheduler),
            observer = observer,
            covering = covering,
        )
        try {
            runtime.start(setOf(0))
            val appender = Appender(log)
            appender.append("o-1")
            advanceTimeBy(150.milliseconds)

            currentLife.set("life-2")
            appender.append("o-1")
            runCurrent()
            advanceTimeBy(120.milliseconds)
            slowGate.complete(Unit)
            advanceTimeBy(500.milliseconds)

            runtime.partitions.assert().containsExactly(0)
            val failures = observed.filterIsInstance<NodeStepFailed>()
            failures.assert().containsExactly(
                NodeStepFailed(
                    NodeStepFailed.Step.PARTITION_HALT,
                    group.display,
                    StorageUnavailableException::class.java.name,
                ),
            )
            failures.single().toString().assert().doesNotContain(secret)
        } finally {
            slowGate.complete(Unit)
            runtime.stop()
        }
    }
}
