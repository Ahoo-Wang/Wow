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

package me.ahoo.wow.tck.log
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.tck.ExactJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The record cases of the [EventLog] contract: a stream reads back exactly as appended, its versions, payload, scope,
 * headers, operator, access attributes, schedule events and changed keys, and one aggregate id under two types is two
 * streams. They
 * read only [EventLogFixtures]' fixtures, hooks and constants; see [EventLogFixtures] for the chain of families this
 * class is part of.
 */
@WowSpi
abstract class EventLogRecordCases internal constructor() : EventLogFixtures() {
    @Test
    fun `an aggregate's first stream is version 1 and each next one exactly one more`(): Unit = runBlocking {
        val log = createLog()
        log.append(stream("a", 2)).assert().isEqualTo(AppendOutcome.Conflict(0))
        log.append(stream("a", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.append(stream("a", 3)).assert().isEqualTo(AppendOutcome.Conflict(1))
        log.append(stream("a", 1)).assert().isEqualTo(AppendOutcome.Conflict(1))
        log.append(stream("a", 2)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `a stream of another bounded context is refused before anything of it is written`(): Unit = runBlocking {
        val log = createLog()
        assertThrows<IllegalArgumentException> { log.append(stream("a", 1, aggregate = elsewhere)) }
        log.heads((0 until DEFAULT_PARTITIONS).toList()).values.assert().containsOnlyNulls()
        log.append(stream("a", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `a stream reads back exactly as appended`(): Unit = runBlocking {
        val log = createLog()
        val appended = stream("a", 1)
        log.append(appended)
        val read = log.read(type.ref("tenant", "a")).toList().single()
        read.assertSameAs(appended)
        read.events.map { it.name to it.revision }.assert().containsExactly(
            "$context.aggregate.Happened" to 1,
            "$context.aggregate.Noted" to 2,
        )
    }

    /** By it Wow tells its own commit from another's, and a snapshot of this history from one of a history lost. */
    @Test
    fun `the append that wrote a commit is given back by every read`(): Unit = runBlocking {
        val log = createLog(partitions = 1)
        val appended = (1..3).map { stream("a", it) }
        log.append(appended.first()).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.appendAll(appended.drop(1).map { Append.of(it) })
            .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        val ref = appended.first().ref
        listOf(
            "read" to log.read(ref).toList(),
            "readTail" to log.readTail(ref, fromVersion = 1, earlier = 0).streams,
            "readEntries" to log.readEntries(ref).toList().map { it.stream },
            "tail" to withTimeout(tailTimeout) { log.tail(0).take(appended.size).toList() }.map { it.stream },
            "the aggregate's lookup" to appended.map { log.findByRequestId(ref, it.requestId).committed() },
            "the type's lookup" to appended.map { log.findByRequestId(type, "tenant", it.requestId).committed() },
            "a void" to appended.map { log.voidRequest(ref, it.requestId, null).committed() },
            "a duplicate" to appended.map { (log.append(it) as AppendOutcome.AlreadyCommitted).existing },
        ).forEach { (name, read) ->
            read.map { it?.appendId }.assert().describedAs(name).isEqualTo(appended.map { it.appendId })
        }
    }

    /** By it a repeat of a timer's command is told from a command of another history under the same request id. */
    @Test
    fun `the source commit of a command is given back by every read, and none for a command without one`(): Unit =
        runBlocking {
            val log = createLog(partitions = 1)
            val appended = listOf(
                stream("a", 1, sourceAppendId = "source-1"),
                stream("a", 2),
                stream("a", 3, sourceAppendId = "source-3"),
            )
            log.append(appended.first()).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.appendAll(appended.drop(1).map { Append.of(it) })
                .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            val ref = appended.first().ref
            listOf(
                "read" to log.read(ref).toList(),
                "readTail" to log.readTail(ref, fromVersion = 1, earlier = 0).streams,
                "readEntries" to log.readEntries(ref).toList().map { it.stream },
                "tail" to withTimeout(tailTimeout) { log.tail(0).take(appended.size).toList() }.map { it.stream },
                "the aggregate's lookup" to appended.map { log.findByRequestId(ref, it.requestId).committed() },
                "the type's lookup" to appended.map { log.findByRequestId(type, "tenant", it.requestId).committed() },
                // A void of another source answers the stream with its own, never the void's.
                "a void" to appended.map { log.voidRequest(ref, it.requestId, "source-void").committed() },
                "a duplicate" to appended.map { (log.append(it) as AppendOutcome.AlreadyCommitted).existing },
            ).forEach { (name, read) ->
                read.map { it?.sourceAppendId }.assert().describedAs(name)
                    .isEqualTo(listOf("source-1", null, "source-3"))
            }
        }

    /** It is refused as its [Append] is built, so no log is ever handed a group that holds it. */
    @Test
    fun `a group with a stream that names no append is refused before anything of it is written`(): Unit =
        runBlocking {
            val log = createLog(partitions = 1)
            listOf("", "   ").forEach { blank ->
                val group = listOf(stream("a", 1), stream("b", 1).copyWith(appendId = blank), stream("c", 1))
                assertThrows<IllegalArgumentException> { log.appendAll(group.map { Append.of(it) }) }
                    .message.assert().contains("${group[1].ref}@1", "appendId")
                assertThrows<IllegalArgumentException> { Append.of(group[1]) }.message.assert().contains("appendId")
                group.forEach { log.read(it.ref).toList().assert().isEmpty() }
            }
            log.heads(listOf(0)).values.assert().containsOnlyNulls()
            log.appendAll(listOf(stream("a", 1), stream("c", 1)).map { Append.of(it) })
                .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        }

    @Test
    fun `payload numbers read back exactly as appended`(): Unit = runBlocking {
        val log = createLog(partitions = 1)
        val appended = stream("a", 1).let {
            it.copyWith(events = listOf(EventRecord("$context.aggregate.Priced", 1, ExactJson.NUMBERS)) + it.events)
        }
        log.append(appended)
        log.read(appended.ref).toList().single().assertSameAs(appended)
        checkNotNull(log.findByRequestId(type, "tenant", appended.requestId).committed()).assertSameAs(appended)
        withTimeout(tailTimeout) { log.tail(0).take(1).toList() }.single().stream.assertSameAs(appended)
    }

    @Test
    fun `scope, causation, headers and operator read back as appended, absent ones too`(): Unit = runBlocking {
        val log = createLog()
        val full = stream(
            "a",
            1,
            scope = Scope("owner ü", "space"),
            causation = Causation("root", "$context.aggregate/tenant/b@3"),
            headers = mapOf("app" to "console", "quote" to "\" é"),
            operator = Operator("alice ü", "home", actedElsewhere = true),
        )
        val ownerOnly = stream("b", 1, scope = Scope(ownerId = "owner"), operator = Operator("bob", "tenant"))
        val spaceOnly = stream("c", 1, scope = Scope(spaceId = "space"))
        val none = stream("d", 1, scope = Scope.NONE)
        listOf(full, ownerOnly, spaceOnly, none).forEach { log.append(it) }
        listOf(full, ownerOnly, spaceOnly, none).forEach { appended ->
            log.read(appended.ref).toList().single().assertSameAs(appended)
            checkNotNull(log.findByRequestId(type, "tenant", appended.requestId).committed()).assertSameAs(appended)
        }
    }

    @Test
    fun `a bare stream reads back the same from the tail and by version`(): Unit = runBlocking {
        // A store may leave a field without a value out of what it writes: every read gives it back as null.
        val log = createLog(partitions = 1)
        val bare = stream("a", 1, scope = Scope.NONE, access = AccessValues.ofStream(emptyMap(), Scope.NONE))
        val declared = stream("b", 1, access = linkedMapOf("owner" to null, "space" to null, "region" to null))
        log.append(bare)
        log.append(declared)
        val tailed = withTimeout(tailTimeout) { log.tail(0).take(2).toList() }.map { it.stream }
        tailed.forEachIndexed { index, read -> read.assertSameAs(listOf(bare, declared)[index]) }
        listOf(bare, declared).forEach { appended ->
            log.readEntries(appended.ref, 1, 1).toList().single().stream.assertSameAs(appended)
        }
        tailed.first().access.assert().isEqualTo(mapOf("owner" to null, "space" to null))
        tailed.first().causation.assert().isNull()
    }

    @Test
    fun `the access attributes read back as appended, none and not stamped told apart`(): Unit = runBlocking {
        val log = createLog()
        val stamped = stream(
            "a",
            1,
            access = linkedMapOf(
                "owner" to "owner",
                "space" to null,
                "region" to "north ü",
                "level" to 3L,
                "public" to true,
                "teams" to listOf("eng", "ops"),
                "grades" to listOf(1L, 2L),
                "none" to emptyList<String>(),
            ),
        )
        // Stamped with no value: a stream's attributes hold the built-in ones whatever it holds ([AccessValues.ofStream]).
        val none = stream("b", 1, access = AccessValues.ofStream(emptyMap(), Scope.NONE))
        val unstamped = stream("c", 1, access = null)
        val streams = listOf(stamped, none, unstamped)
        streams.forEach { log.append(it) }
        streams.forEach { appended ->
            log.read(appended.ref).toList().single().assertSameAs(appended)
            checkNotNull(log.findByRequestId(type, "tenant", appended.requestId).committed()).assertSameAs(appended)
        }
        streams.forEach { appended ->
            log.readEntries(appended.ref, 1, 1).toList().single().stream.access.assert().isEqualTo(appended.access)
        }
    }

    @Test
    fun `the schedule system events read back as appended, alone or with the events`(): Unit = runBlocking {
        val log = createLog(partitions = 1)
        val set = EventRecord(
            "wow.schedule.ScheduleSet",
            1,
            """{"key":"pay-timeout","rule":{"type":"after","millis":600000},"target":{"type":{"context":"other",""" +
                """"name":"order"},"tenantId":"tenant","id":"o-1"},"commandType":"other.order.CancelOrder",""" +
                """"command":{"reason":"unpaid ü","amount":2.50}}""",
        )
        val cancelled = EventRecord("wow.schedule.ScheduleCancelled", 1, """{"key":"remind"}""")
        val withEvents = stream("a", 1).let { it.copyWith(events = it.events + set + cancelled) }
        val alone = stream("a", 2)
            .copyWith(events = listOf(EventRecord("wow.schedule.ScheduleCancelled", 1, """{"key":"pay"}""")))
        log.append(withEvents)
        log.append(alone)
        val read = log.read(withEvents.ref).toList()
        read.map { stream -> stream.events.map { it.name to ExactJson.of(it.body) } }.assert().containsExactly(
            withEvents.events.map { it.name to ExactJson.of(it.body) },
            alone.events.map { it.name to ExactJson.of(it.body) },
        )
        val tailed = withTimeout(tailTimeout) { log.tail(0).take(2).toList() }
        tailed.map { it.stream.events.map { event -> event.name } }.assert()
            .containsExactly(withEvents.events.map { it.name }, listOf("wow.schedule.ScheduleCancelled"))
    }

    @Test
    fun `a payload with a NUL character reads back as appended, or is rejected, never unknown`(): Unit = runBlocking {
        // PostgreSQL's jsonb refuses it, and the append was answered as unknown, retried for ever.
        val log = createLog(partitions = 1)
        val appended = stream("a", 1).copyWith(
            events = listOf(EventRecord("$context.aggregate.Named", 1, """{"name":"a\u0000b","n\u0000":1}""")),
        )
        when (val outcome = log.append(appended)) {
            is AppendOutcome.Committed -> log.read(appended.ref).toList().single().assertSameAs(appended)
            is AppendOutcome.Rejected -> {
                outcome.cause.assert().isInstanceOf(StorageRefusedException::class.java)
                log.read(appended.ref).toList().assert().isEmpty()
            }

            else -> throw AssertionError("A payload with a NUL character is committed or rejected, not $outcome.")
        }
    }

    @Test
    fun `one aggregate id under two aggregate types is two streams`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val first = (log.append(stream("same", 1)) as AppendOutcome.Committed).position
        val second = (log.append(stream("same", 1, aggregate = other)) as AppendOutcome.Committed).position
        log.append(stream("same", 1)).assert().isEqualTo(AppendOutcome.Conflict(1))
        log.append(stream("same", 3, aggregate = other)).assert().isEqualTo(AppendOutcome.Conflict(1))
        log.append(stream("same", 2, aggregate = other)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.read(type.ref("tenant", "same")).toList().map { it.version }.assert().containsExactly(1)
        log.read(other.ref("tenant", "same")).toList().map { it.version }.assert().containsExactly(1, 2)
        log.positionOf(type.ref("tenant", "same"), 1).assert().isEqualTo(first)
        log.positionOf(other.ref("tenant", "same"), 1).assert().isEqualTo(second)
        log.positionOf(type.ref("tenant", "same"), 2).assert().isNull()
    }

    @Test
    fun `the lookup by aggregate type returns facts only, as appended`(): Unit = runBlocking {
        val log = createLog()
        val appended = stream("a", 1, causation = Causation("root", "$context.aggregate/tenant/b@3"))
        log.append(appended, TransportCodec.encode(Transport(trace = mapOf("traceparent" to "t"))))
        checkNotNull(log.findByRequestId(type, "tenant", appended.requestId).committed()).assertSameAs(appended)
        log.findByRequestId(
            AggregateType(context, "untouched"),
            "tenant",
            appended.requestId
        ).committed().assert().isNull()
    }

    /**
     * What a commit's keys decide outlives its delivery: whether an expired reservation may be taken over is read from
     * the stream a request's lookup answers. So no read that answers a stream loses them, and they need no transport,
     * which a store or a copy of its log may drop.
     */
    @Test
    fun `the keys a commit reserved and released are given back by every read, with no transport`(): Unit =
        runBlocking {
            val log = createLog(partitions = 1)
            val both = KeyChanges.of(
                reserved = listOf(
                    reservedKey("user-name", "ahoo"),
                    reservedKey("email", "a@b.c ü", ReservationTenancy.SYSTEM),
                ),
                released = listOf(reservedKey("user-name", "old")),
                hold = "0b7e3c1a-hold",
            )
            val appended = listOf(
                stream("a", 1).copyWith(keyChanges = both),
                stream("a", 2),
                stream("a", 3).copyWith(keyChanges = KeyChanges.of(released = both.reserved)),
            )
            log.append(appended.first()).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.appendAll(appended.drop(1).map { Append.of(it) })
                .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }

            val ref = appended.first().ref
            val tailed = withTimeout(tailTimeout) { log.tail(0).take(appended.size).toList() }
            val recovered = log.readEntries(ref).toList()
            (tailed + recovered).map { it.transport }.assert().containsOnlyNulls()
            listOf(
                log.read(ref).toList(),
                log.readTail(ref, fromVersion = 1, earlier = 0).streams,
                recovered.map { it.stream },
                tailed.map { it.stream },
                appended.map { checkNotNull(log.findByRequestId(ref, it.requestId).committed()) },
                appended.map { checkNotNull(log.findByRequestId(type, ref.tenantId, it.requestId).committed()) },
                appended.map { checkNotNull(log.voidRequest(ref, it.requestId, null).committed()) },
                appended.map { (log.append(it) as AppendOutcome.AlreadyCommitted).existing },
            ).forEach { read ->
                read.map { it.keyChanges }.assert().isEqualTo(appended.map { it.keyChanges })
                read.zip(appended).forEach { (stream, expected) -> stream.assertSameAs(expected) }
            }
        }

    /**
     * A log never reads into the text of a stream's changed keys: one it cannot read (damaged, or a later version's)
     * stops no read, which every other aggregate of the partition waits on, and comes back as it is, unknown members
     * included.
     */
    @Test
    fun `changed keys this version cannot read stop no read of the log, and are given back as they are`(): Unit =
        runBlocking {
            val log = createLog(partitions = 1)
            val appended = listOf(
                "not JSON",
                """{"reserved":[{"namespace":"user-name","digest":"no digest"}]}""",
                """{"moved":[{"namespace":"user-name"}],"reserved":[]}""",
            ).mapIndexed { n, text -> stream("a", n + 1).copyWith(keyChanges = KeyChanges.ofText(text)) } +
                stream("b", 1)
            log.append(appended.first()).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.appendAll(appended.drop(1).map { Append.of(it) })
                .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }

            val ofA = appended.dropLast(1)
            val ref = ofA.first().ref
            withTimeout(tailTimeout) { log.tail(0).take(appended.size).toList() }.map { it.stream }
                .zip(appended).forEach { (read, expected) -> read.assertSameAs(expected) }
            listOf(
                log.read(ref).toList(),
                log.readTail(ref, fromVersion = 1, earlier = 0).streams,
                log.readEntries(ref).toList().map { it.stream },
                ofA.map { checkNotNull(log.findByRequestId(ref, it.requestId).committed()) },
                ofA.map { checkNotNull(log.voidRequest(ref, it.requestId, null).committed()) },
                ofA.map { (log.append(it) as AppendOutcome.AlreadyCommitted).existing },
            ).forEach { read ->
                read.map { it.keyChanges?.text }.assert().isEqualTo(ofA.map { it.keyChanges?.text })
            }
        }
}
