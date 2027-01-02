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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.PassedOverMessage
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.runtime.subscription.UndecodableMessage
import me.ahoo.wow.runtime.subscription.text
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TrimmedStart
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.SourceSignal
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Focused unit tests for [TopicEntryCursor] covering `positioned`, `tail`, and `undecodable` transitions. */
class TopicEntryCursorTest {
    private val topic = "wow.sales.order.state"
    private val ref = AggregateType("sales", "order").ref("t", "o-1")
    private val logger = KotlinLogging.logger {}

    private fun cursor(
        signals: List<SourceSignal> = emptyList(),
        observed: MutableList<ObservedEvent> = CopyOnWriteArrayList(),
        seenPositions: MutableList<ReadPosition> = CopyOnWriteArrayList(),
        incarnationOf: () -> String? = { "inc-1" },
        kindLabel: String = "state event",
    ): TopicEntryCursor {
        val topics = InMemoryTopics(1).also { it.create(topic, 1) }
        val source = object : PartitionedSource by topics {
            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> {
                seenPositions += from
                return flow { signals.forEach { emit(it) } }
            }
        }
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        }
        val beginnings = TopicBeginnings(topic, source, observer, EnvelopeKind.STATE_EVENT)
        return TopicEntryCursor(topic, source, beginnings, observer, kindLabel, logger, incarnationOf)
    }

    private fun decodedEntry(partition: Int, message: SourceMessage): SourcedEntry = SourcedEntry(
        LogPosition(partition, message.offset + 1),
        EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "c-${message.offset}",
            requestId = "r-${message.offset}",
            commandType = "sales.order.Act",
            commitTime = 0L,
            events = listOf(EventRecord("sales.order.Acted", 1, "{}")),
            scope = Scope.NONE,
            appendId = "a-${message.offset}",
        ),
        transport = null,
        leaderEpoch = message.leaderEpoch,
    )

    @Test
    fun `positioned preserves First and epochful Resume with incarnation, and strips epoch without incarnation`() {
        var incarnation: String? = "inc-1"
        val cur = cursor(incarnationOf = { incarnation })

        val first = ReadPosition.First.of(3L)
        cur.positioned(first).assert().isSameAs(first)

        val resumeNoEpoch = ReadPosition.Resume.of(5L)
        cur.positioned(resumeNoEpoch).assert().isSameAs(resumeNoEpoch)

        val resumeWithEpoch = ReadPosition.Resume.of(7L, leaderEpoch = 4)
        cur.positioned(resumeWithEpoch).assert().isSameAs(resumeWithEpoch)

        // When the source stops reporting an incarnation, persisted leaderEpoch is stripped.
        incarnation = null
        cur.positioned(first).assert().isSameAs(first)
        cur.positioned(resumeNoEpoch).assert().isSameAs(resumeNoEpoch)
        cur.positioned(resumeWithEpoch).assert().isEqualTo(ReadPosition.Resume.of(7L, leaderEpoch = null))
    }

    @Test
    fun `tail reports TrimmedStart only for an initial SourceGap on First and forwards SourceMessage and AdvancedTo`():
        Unit = runBlocking {
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val seen = CopyOnWriteArrayList<ReadPosition>()
        val signals = listOf(
            SourceGap.of(0L, 4L),
            SourceMessage.of(4L, ref.toString(), emptyMap(), ByteArray(0), leaderEpoch = 2),
            AdvancedTo.of(0L, leaderEpoch = 2),
            AdvancedTo.of(8L, leaderEpoch = 3),
            SourceGap.of(8L, 12L),
        )
        val cur = cursor(signals = signals, observed = observed, seenPositions = seen)

        val entries = cur.tail(0, ReadPosition.First.of(0L), ::decodedEntry).toList()

        seen.assert().containsExactly(ReadPosition.First.of(0L))
        // AdvancedTo(0) emits nothing; 4 remaining signals emit in order.
        entries.assert().hasSize(4)
        PassedOverMessage.isPassedOver(entries[0].stream).assert().isTrue()
        entries[0].position.assert().isEqualTo(LogPosition(0, 4L))
        entries[0].leaderEpoch.assert().isNull()
        entries[0].clearLeaderEpoch.assert().isTrue()

        entries[1].position.assert().isEqualTo(LogPosition(0, 5L))
        entries[1].leaderEpoch.assert().isEqualTo(2)
        entries[1].clearLeaderEpoch.assert().isFalse()

        PassedOverMessage.isPassedOver(entries[2].stream).assert().isTrue()
        entries[2].position.assert().isEqualTo(LogPosition(0, 8L))
        entries[2].leaderEpoch.assert().isEqualTo(3)
        entries[2].clearLeaderEpoch.assert().isFalse()

        PassedOverMessage.isPassedOver(entries[3].stream).assert().isTrue()
        entries[3].position.assert().isEqualTo(LogPosition(0, 12L))
        entries[3].leaderEpoch.assert().isNull()
        entries[3].clearLeaderEpoch.assert().isTrue()

        // Only the initial SourceGap on First emitted TrimmedStart; the later gap did not.
        observed.assert().containsExactly(TrimmedStart(topic, 0, 4L))
    }

    @Test
    fun `tail on Resume strips epoch without incarnation and does not report TrimmedStart on SourceGap`(): Unit =
        runBlocking {
            val observed = CopyOnWriteArrayList<ObservedEvent>()
            val seen = CopyOnWriteArrayList<ReadPosition>()
            val cur = cursor(
                signals = listOf(SourceGap.of(2L, 6L)),
                observed = observed,
                seenPositions = seen,
                incarnationOf = { null },
            )

            val entries = cur.tail(0, ReadPosition.Resume.of(2L, leaderEpoch = 9), ::decodedEntry).toList()

            seen.assert().containsExactly(ReadPosition.Resume.of(2L, leaderEpoch = null))
            entries.single().let {
                PassedOverMessage.isPassedOver(it.stream).assert().isTrue()
                it.position.assert().isEqualTo(LogPosition(0, 6L))
                it.leaderEpoch.assert().isNull()
                it.clearLeaderEpoch.assert().isTrue()
            }
            observed.filterIsInstance<TrimmedStart>().assert().isEmpty()
        }

    @Test
    fun `tail clears first flag after AdvancedTo so a subsequent SourceGap does not emit TrimmedStart`(): Unit =
        runBlocking {
            val observed = CopyOnWriteArrayList<ObservedEvent>()
            val cur = cursor(
                signals = listOf(AdvancedTo.of(0L, leaderEpoch = 1), SourceGap.of(0L, 5L)),
                observed = observed,
            )

            val entries = cur.tail(0, ReadPosition.First.of(0L), ::decodedEntry).toList()
            entries.single().position.assert().isEqualTo(LogPosition(0, 5L))
            observed.filterIsInstance<TrimmedStart>().assert().isEmpty()
        }

    @Test
    fun `undecodable parks keyed aggregate refs and passes over keyless records with redacted logging`() {
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val cur = cursor(observed = observed, kindLabel = "COMMAND")
        val secret = "SECRET-PAYLOAD-999"
        val failure = IllegalArgumentException("bad payload $secret")

        LoggedEvents.of<TopicEntryCursorTest>().use { logged ->
            val keyed = SourceMessage.of(10L, ref.toString(), emptyMap(), ByteArray(0), leaderEpoch = 5)
            val parked = cur.undecodable(2, keyed, failure)
            UndecodableMessage.isUndecodable(parked).assert().isTrue()
            parked.stream.ref.assert().isEqualTo(ref)
            parked.position.assert().isEqualTo(LogPosition(2, 11L))
            parked.leaderEpoch.assert().isEqualTo(5)

            val keyless = SourceMessage.of(11L, "not-a-ref", emptyMap(), ByteArray(0), leaderEpoch = 6)
            val passedOver = cur.undecodable(2, keyless, failure)
            PassedOverMessage.isPassedOver(passedOver.stream).assert().isTrue()
            passedOver.position.assert().isEqualTo(LogPosition(2, 12L))
            passedOver.leaderEpoch.assert().isEqualTo(6)

            val nullKey = SourceMessage.of(12L, null, emptyMap(), ByteArray(0), leaderEpoch = null)
            val passedOverNull = cur.undecodable(2, nullKey, failure)
            PassedOverMessage.isPassedOver(passedOverNull.stream).assert().isTrue()
            passedOverNull.position.assert().isEqualTo(LogPosition(2, 13L))
            passedOverNull.leaderEpoch.assert().isNull()

            logged.text().assert()
                .contains("Parking $ref at offset 10 of partition 2 of $topic: it holds no COMMAND this version reads")
                .contains(
                    "Passing over offset 11 of partition 2 of $topic: it holds no COMMAND this version reads, nor a key",
                )
                .doesNotContain(secret)
        }
        observed.assert().containsExactly(
            ObservedEvent.Undecodable(topic, 2, 10L, parked = true),
            ObservedEvent.Undecodable(topic, 2, 11L, parked = false),
            ObservedEvent.Undecodable(topic, 2, 12L, parked = false),
        )
    }
}
