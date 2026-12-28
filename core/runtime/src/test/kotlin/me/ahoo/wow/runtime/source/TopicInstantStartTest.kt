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
package me.ahoo.wow.runtime.source

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TrimmedStart
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A subscription of another context's topic that starts at an instant (#10654): the search for it runs beside the
 * partition's other subscriptions, and one that ends at the first record retained, past records already deleted, tells
 * so, as a start from the beginning does.
 */
class TopicInstantStartTest {
    private val topics = InMemoryTopics(1).also { it.create(ORDER_TOPIC, 1) }
    private val gapless = TopicFaultSource(topics)
    private val checkpoints = InMemoryCheckpointStore()
    private val observed = CopyOnWriteArrayList<ObservedEvent>()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            observed += event
        }
    }

    /** Completes as the search may read: its reads alone say where they end. */
    private val searchable = CompletableDeferred<Unit>()
    private val source = object : PartitionedSource by gapless {
        override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
            if (until != null) {
                gapless.read(topic, partition, from, until).onStart { searchable.await() }
            } else {
                gapless.read(topic, partition, from)
            }
    }

    /** The offsets handled, by subscription: of different aggregates, so in any order. */
    private val handled = CopyOnWriteArrayList<Pair<String, Long>>()

    @AfterEach
    fun stop(): Unit = runBlocking { started.forEach { it.stop() } }

    private fun subscription(name: String, from: StartFrom = StartFrom.END) =
        Subscription(name, SubscriptionFilter("sales"), from) { entry ->
            handled += name to checkNotNull(entry.position).sequence - 1
        }

    private fun offsetsOf(name: String): List<Long> = handled.filter { it.first == name }.map { it.second }.sorted()

    private fun runtime(vararg subscriptions: Subscription, start: SubscriptionStart) = SubscriptionRuntime(
        GROUP,
        TopicEntries(ORDER_TOPIC, source, 1, observer),
        checkpoints,
        InMemoryFailureLedger(),
        subscriptions.toList(),
        testOptions().copyWith(starts = mapOf(SubscriptionId("sales", AUDIT) to start)),
        observer = observer,
    ).also { started += it }

    /** Publishes [count] records, each of an aggregate of its own, the one at offset n written at n + 1 seconds. */
    private suspend fun publish(count: Int) = repeat(count) {
        val offset = topics.offsets(ORDER_TOPIC, 0).end
        topics.publish(orderRecord("o-$offset", 1).copyWith(commitTime = (offset + 1) * 1_000))
    }

    private suspend fun checkpoint(name: String): Long? = checkpoints.loadCheckpoint(GROUP, name, 0)?.position

    private fun second(n: Long) = SubscriptionStart.At(Instant.ofEpochSecond(n))

    @Test
    fun `another subscription of the partition handles what is published while one searches for its instant`(): Unit =
        runBlocking {
            publish(5)
            val runtime = runtime(subscription(LIVE), subscription(AUDIT), start = second(4))

            withTimeout(5.seconds) {
                runtime.start(setOf(0))
                publish(1)
                eventually { offsetsOf(LIVE) == listOf(5L) }
            }

            searchable.isCompleted.assert().isFalse()
            offsetsOf(AUDIT).assert().isEmpty()
            checkpoint(AUDIT).assert().isNull()
            runtime.positions().single { it.subscription == AUDIT }.watermark.assert().isEqualTo(0L)

            searchable.complete(Unit)
            eventually { offsetsOf(AUDIT).size == 3 }
            offsetsOf(AUDIT).assert().containsExactly(3L, 4L, 5L)
            eventually { checkpoint(AUDIT) == 6L }
        }

    @Test
    fun `an instant whose records were deleted is told once, with where the start is instead`(): Unit = runBlocking {
        searchable.complete(Unit)
        publish(5)
        topics.retain(ORDER_TOPIC, 0, 3)
        val entries = TopicEntries(ORDER_TOPIC, source, 1, observer)

        LoggedEvents.of<TopicBeginnings>().use { logged ->
            // Past records retained that were written before it: nothing asked for is missing.
            entries.checkpointOf(second(5), 0).assert().isEqualTo(4L)
            logged.messages.assert().isEmpty()
            observed.assert().isEmpty()

            repeat(2) { entries.checkpointOf(second(2), 0).assert().isEqualTo(3L) }

            logged.messages.single().assert()
                .startsWith("Partition 0 of $ORDER_TOPIC is read from offset 3, ")
                .contains("1970-01-01T00:00:02Z")
                .endsWith("What they build from the topic lacks them.")
        }
        observed.assert().containsExactly(TrimmedStart(ORDER_TOPIC, 0, 3))
    }

    @Test
    fun `an empty trimmed partition warns when an instant search lands on its first retained offset`(): Unit =
        runBlocking {
            searchable.complete(Unit)
            publish(3)
            topics.retain(ORDER_TOPIC, 0, 3)
            val entries = TopicEntries(ORDER_TOPIC, source, 1, observer)

            LoggedEvents.of<TopicBeginnings>().use { logged ->
                entries.checkpointOf(second(2), 0).assert().isEqualTo(3L)
                logged.messages.single().assert()
                    .startsWith("Partition 0 of $ORDER_TOPIC is read from offset 3, ")
                    .contains("1970-01-01T00:00:02Z")
            }
            observed.assert().containsExactly(TrimmedStart(ORDER_TOPIC, 0, 3))
        }

    @Test
    fun `an undecodable first retained record still warns when no retained record before the instant was seen`(): Unit =
        runBlocking {
            searchable.complete(Unit)
            publish(3)
            topics.send(ORDER_TOPIC, listOf(TopicMessage.of("k-bad", "not-json".toByteArray(), partition = 0)))
            publish(1)
            topics.retain(ORDER_TOPIC, 0, 3)
            val entries = TopicEntries(ORDER_TOPIC, source, 1, observer)

            LoggedEvents.of<TopicBeginnings>().use { logged ->
                // Offset 3 is undecodable (passed over), offset 4 is written at 4s >= 2s -> checkpoint 4, still trimmed at 3.
                entries.checkpointOf(second(2), 0).assert().isEqualTo(4L)
                logged.messages.single().assert()
                    .startsWith("Partition 0 of $ORDER_TOPIC is read from offset 3, ")
                    .contains("1970-01-01T00:00:02Z")
            }
            observed.assert().containsExactly(
                ObservedEvent.Undecodable(ORDER_TOPIC, 0, 3, parked = false),
                TrimmedStart(ORDER_TOPIC, 0, 3),
            )
        }

    private companion object {
        const val LIVE = "Board.onOrder"
        const val AUDIT = "Audit.onOrder"
        val GROUP = testGroup("instant")
    }
}
