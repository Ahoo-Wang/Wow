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

import ch.qos.logback.classic.Level
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** Verifies [TopicEntries] surfaces undecodable records passed over during start-at-instant search. */
class TopicEntriesInstantSearchTest {
    @Test
    fun `start-at-instant search should observe Undecodable without leaking payload secrets`(): Unit = runBlocking {
        val topics = InMemoryTopics(1).also { it.create(ORDER_TOPIC, 1) }
        val secret = "super-secret-card-99887766"
        topics.send(ORDER_TOPIC, listOf(TopicMessage.of("k-bad", "corrupt-$secret".toByteArray(), partition = 0)))
        topics.publish(orderRecord("o-1", 1).copyWith(commitTime = 2_000L))
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        }
        val entries = TopicEntries(ORDER_TOPIC, topics, 1, observer)

        LoggedEvents.of<TopicEntries>().use { logged ->
            entries.checkpointOf(SubscriptionStart.At(Instant.ofEpochSecond(2)), 0).assert().isEqualTo(1L)
            val warns = logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
            warns.any { "offset 0" in it && ORDER_TOPIC in it }.assert().isTrue()
            logged.events.forEach { event ->
                event.formattedMessage.assert().doesNotContain(secret)
                event.throwableProxy?.message.orEmpty().assert().doesNotContain(secret)
            }
        }
        observed.assert().containsExactly(ObservedEvent.Undecodable(ORDER_TOPIC, 0, 0L, parked = false))
    }

    @Test
    fun `start-at-instant search should observe every undecodable record, and warn of the first and of how many`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(1).also { it.create(ORDER_TOPIC, 1) }
            val secret = "super-secret-card-55443322"
            topics.send(
                ORDER_TOPIC,
                List(UNDECODABLE) { TopicMessage.of("k-$it", "corrupt-$it-$secret".toByteArray(), partition = 0) },
            )
            topics.publish(orderRecord("o-1", 1).copyWith(commitTime = 2_000L))
            val observed = CopyOnWriteArrayList<ObservedEvent>()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    observed += event
                }
            }
            val entries = TopicEntries(ORDER_TOPIC, topics, 1, observer)

            LoggedEvents.of<TopicEntries>().use { logged ->
                entries.checkpointOf(SubscriptionStart.At(Instant.ofEpochSecond(2)), 0)
                    .assert().isEqualTo(UNDECODABLE.toLong())

                val warns = logged.events.filter { it.level == Level.WARN }
                warns.assert().hasSize(2)
                warns.first().formattedMessage.assert().contains("offset 0 of partition 0 of $ORDER_TOPIC")
                warns.first().throwableProxy.assert().isNotNull()
                warns.last().formattedMessage.assert()
                    .startsWith("Passed over $UNDECODABLE undecodable records in partition 0 of $ORDER_TOPIC ")
                logged.events.forEach { event ->
                    event.formattedMessage.assert().doesNotContain(secret)
                    event.throwableProxy?.message.orEmpty().assert().doesNotContain(secret)
                }
            }
            observed.assert().isEqualTo(
                List(UNDECODABLE) { ObservedEvent.Undecodable(ORDER_TOPIC, 0, it.toLong(), parked = false) },
            )
        }

    private companion object {
        const val UNDECODABLE = 5
    }
}
