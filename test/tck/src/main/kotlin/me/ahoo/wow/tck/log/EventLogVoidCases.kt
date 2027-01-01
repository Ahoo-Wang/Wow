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

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The voids of a log ([me.ahoo.wow.spi.log.EventLog.voidRequest]): a void holds its request's key, so that no append of
 * the request commits, and no read of the log but a request's lookup ever sees it.
 *
 * A family of cases as the others are ([EventLogFixtures]), one of those [EventLogSpec] descends from, so that every
 * log, in the repository or outside it, runs it (#8491).
 */
@WowSpi
abstract class EventLogVoidCases internal constructor() : EventLogWriterCases() {
    @Test
    fun `a voided request is never appended, and its lookups answer the void`(): Unit = runBlocking {
        // One partition: a request key may be unique within a partition only, which another aggregate's append meets.
        val log = createLog(partitions = 1)
        val stream = stream("a", 1, requestId = "voided")
        log.voidRequest(stream.ref, "voided", null).assert().isEqualTo(RequestLookup.Voided.of(null))

        log.append(stream).assert().isEqualTo(AppendOutcome.Voided.of(null))
        log.findByRequestId(stream.ref, "voided").assert().isEqualTo(RequestLookup.Voided.of(null))
        log.findByRequestId(type, "tenant", "voided").assert().isEqualTo(RequestLookup.Voided.of(null))
        // Another stream of the request, of another aggregate of the type, meets the void too.
        log.append(stream("b", 1, requestId = "voided")).assert().isEqualTo(AppendOutcome.Voided.of(null))
        log.read(stream.ref).toList().assert().isEmpty()
        log.readEntries(stream.ref).toList().assert().isEmpty()
        log.positionOf(stream.ref, 1).assert().isNull()
        log.readTail(stream.ref, 1, 1).streams.assert().isEmpty()
        log.accessWalks?.aggregates(type, null, limit = 3)?.refs?.assert()?.isEmpty()
    }

    @Test
    fun `a void takes no place in the log, which no head, frontier or tail sees`(): Unit = runBlocking {
        val log = createLog(partitions = 1)
        log.voidRequest(type.ref("tenant", "a"), "voided", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        log.head(0).assert().isNull()
        log.frontier(0).assert().isEqualTo(0L)
        log.heads(listOf(0)).assert().isEqualTo(mapOf(0 to null))

        val next = stream("b", 1)
        log.append(next).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val tailed = withTimeout(tailTimeout) { log.tail(0).take(1).toList() }
        tailed.single().stream.requestId.assert().isEqualTo(next.requestId)
        log.head(0).assert().isEqualTo(tailed.single().position.sequence)
        log.frontier(0).assert().isEqualTo(tailed.single().position.sequence)
    }

    @Test
    fun `a request committed before its void keeps its key, the void answering the stream and writing nothing`(): Unit =
        runBlocking {
            val log = createLog()
            val stream = stream("a", 1, requestId = "committed")
            log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)

            val found = log.voidRequest(stream.ref, "committed", null) as EventStreamRecord
            found.ref.assert().isEqualTo(stream.ref)
            found.version.assert().isEqualTo(1)
            (log.findByRequestId(stream.ref, "committed") as EventStreamRecord).ref.assert().isEqualTo(stream.ref)
            (log.append(stream) as AppendOutcome.AlreadyCommitted).existing.ref.assert().isEqualTo(stream.ref)
        }

    @Test
    fun `a second void answers the first`(): Unit = runBlocking {
        val log = createLog()
        val ref = type.ref("tenant", "a")
        log.voidRequest(ref, "twice", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        log.voidRequest(ref, "twice", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        log.append(stream("a", 1, requestId = "twice")).assert().isEqualTo(AppendOutcome.Voided.of(null))
    }

    @Test
    fun `a void gives back the source of the command it was written for, from every lookup and append`(): Unit =
        runBlocking {
            val log = createLog(partitions = 1)
            listOf("source-1", null).forEachIndexed { n, source ->
                val stream = stream("a-$n", 1, requestId = "voided-$n", sourceAppendId = source)
                log.voidRequest(
                    stream.ref,
                    stream.requestId,
                    source
                ).assert().isEqualTo(RequestLookup.Voided.of(source))

                log.findByRequestId(stream.ref, stream.requestId).assert().isEqualTo(RequestLookup.Voided.of(source))
                log.findByRequestId(type, "tenant", stream.requestId).assert()
                    .isEqualTo(RequestLookup.Voided.of(source))
                log.append(stream).assert().isEqualTo(AppendOutcome.Voided.of(source))
                // What the refused stream names is its own: the answer is the void's.
                log.append(stream.copyWith(sourceAppendId = "another")).assert()
                    .isEqualTo(AppendOutcome.Voided.of(source))
                log.appendAll(listOf(stream("b-$n", 1), stream).map { Append.of(it) })[1].assert()
                    .isEqualTo(AppendOutcome.Voided.of(source))
            }
        }

    @Test
    fun `a second void keeps and answers the first's source, whatever it names itself`(): Unit = runBlocking {
        val log = createLog()
        val ref = type.ref("tenant", "a")
        listOf("source-1", null).forEachIndexed { n, first ->
            log.voidRequest(ref, "twice-$n", first).assert().isEqualTo(RequestLookup.Voided.of(first))
            listOf("source-2", null, "source-1").forEach { later ->
                log.voidRequest(ref, "twice-$n", later).assert().describedAs("$first, then $later")
                    .isEqualTo(RequestLookup.Voided.of(first))
            }
            log.findByRequestId(ref, "twice-$n").assert().isEqualTo(RequestLookup.Voided.of(first))
        }
    }

    @Test
    fun `a void of a blank source is refused before anything of it is written`(): Unit = runBlocking {
        val log = createLog()
        val stream = stream("a", 1, requestId = "blank")
        listOf("", "   ").forEach { blank ->
            assertThrows<IllegalArgumentException> { log.voidRequest(stream.ref, "blank", blank) }
                .message.assert().contains("sourceAppendId")
        }
        log.findByRequestId(stream.ref, "blank").assert().isNull()
        log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `a void named by another aggregate of the key's type and tenant answers what holds the key, writing none`(): Unit =
        runBlocking {
            // One partition: a request key may be unique within a partition only.
            val log = createLog(partitions = 1)
            val committed = stream("a", 1, requestId = "committed")
            log.append(committed).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            (log.voidRequest(type.ref("tenant", "b"), "committed", null) as EventStreamRecord).ref
                .assert().isEqualTo(committed.ref)
            (log.findByRequestId(committed.ref, "committed") as EventStreamRecord).ref.assert().isEqualTo(committed.ref)

            log.voidRequest(type.ref("tenant", "c"), "voided", null).assert().isEqualTo(RequestLookup.Voided.of(null))
            log.voidRequest(type.ref("tenant", "d"), "voided", null).assert().isEqualTo(RequestLookup.Voided.of(null))
            log.append(stream("c", 1, requestId = "voided")).assert().isEqualTo(AppendOutcome.Voided.of(null))
            log.append(stream("d", 1, requestId = "voided")).assert().isEqualTo(AppendOutcome.Voided.of(null))
            listOf(
                "b",
                "c",
                "d"
            ).forEach { log.read(type.ref("tenant", it)).toList().assert().describedAs(it).isEmpty() }
            log.head(0).assert().isEqualTo(1L)
        }

    @Test
    fun `a void holds its own tenant's and type's key only`(): Unit = runBlocking {
        val log = createLog()
        log.voidRequest(type.ref("tenant", "a"), "request", null).assert().isEqualTo(RequestLookup.Voided.of(null))

        log.findByRequestId(type, "another", "request").assert().isNull()
        log.findByRequestId(other, "tenant", "request").assert().isNull()
        log.findByRequestId(type.ref("another", "a"), "request").assert().isNull()
        log.append(stream("a", 1, requestId = "request", tenant = "another"))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.append(stream("a", 1, requestId = "request", aggregate = other))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        // Another tenant's void of the request is its own key's, and leaves the committed stream's key as it is.
        (log.voidRequest(type.ref("another", "a"), "request", null) as EventStreamRecord).ref.tenantId
            .assert().isEqualTo("another")
        log.voidRequest(type.ref("third", "a"), "request", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        (
            log.findByRequestId(
                type,
                "another",
                "request"
            ) as EventStreamRecord
            ).ref.tenantId.assert().isEqualTo("another")
        log.findByRequestId(type, "tenant", "request").assert().isEqualTo(RequestLookup.Voided.of(null))
    }

    @Test
    fun `a void and an append of one request, each started first in turn, leave exactly one holding the key`(): Unit =
        runBlocking {
            val log = createLog()
            repeat(RACES) { round ->
                val stream = stream("racer-$round", 1, requestId = "race-$round", sourceAppendId = "append-$round")
                val void = RequestLookup.Voided.of("void-$round")
                // The one started first runs until it first suspends, the other at once on another thread: in memory
                // the first wins; on a store whose calls suspend, the two race.
                val (appended, voided) = if (round % 2 == 0) {
                    val appending = async(start = CoroutineStart.UNDISPATCHED) { log.append(stream) }
                    val voiding = async(Dispatchers.Default) {
                        log.voidRequest(stream.ref, stream.requestId, void.sourceAppendId)
                    }
                    appending.await() to voiding.await()
                } else {
                    val voiding = async(
                        start = CoroutineStart.UNDISPATCHED
                    ) { log.voidRequest(stream.ref, stream.requestId, void.sourceAppendId) }
                    val appending = async(Dispatchers.Default) { log.append(stream) }
                    appending.await() to voiding.await()
                }
                // Every reader afterwards agrees on who won, and on its source: the lookups, a second append and a second
                // void, which names another source still.
                val held = log.findByRequestId(stream.ref, stream.requestId)
                val heldInType = log.findByRequestId(type, "tenant", stream.requestId)
                val again = log.append(stream)
                val voidedAgain = log.voidRequest(stream.ref, stream.requestId, "again-$round")
                if (appended is AppendOutcome.Committed) {
                    (voided as EventStreamRecord).ref.assert().isEqualTo(stream.ref)
                    (held as EventStreamRecord).ref.assert().isEqualTo(stream.ref)
                    (heldInType as EventStreamRecord).ref.assert().isEqualTo(stream.ref)
                    (again as AppendOutcome.AlreadyCommitted).existing.ref.assert().isEqualTo(stream.ref)
                    (voidedAgain as EventStreamRecord).ref.assert().isEqualTo(stream.ref)
                    listOf(voided, held, heldInType, again.existing, voidedAgain)
                        .map { it.sourceAppendId }.assert().containsOnly("append-$round")
                    log.read(stream.ref).toList().size.assert().isEqualTo(1)
                } else {
                    appended.assert().isEqualTo(AppendOutcome.Voided.of("void-$round"))
                    voided.assert().isEqualTo(void)
                    held.assert().isEqualTo(void)
                    heldInType.assert().isEqualTo(void)
                    again.assert().isEqualTo(AppendOutcome.Voided.of("void-$round"))
                    voidedAgain.assert().isEqualTo(void)
                    log.read(stream.ref).toList().assert().isEmpty()
                }
            }
        }

    @Test
    fun `a group whose member meets a void fails that member and its aggregate's later streams alone`(): Unit =
        runBlocking {
            val log = createLog(partitions = 1)
            val voided = stream("b", 1, requestId = "voided")
            log.voidRequest(voided.ref, "voided", null).assert().isEqualTo(RequestLookup.Voided.of(null))
            val group = listOf(stream("a", 1), voided, stream("b", 2), stream("c", 1))

            val outcomes = log.appendAll(group.map { Append.of(it) })

            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            outcomes[1].assert().isEqualTo(AppendOutcome.Voided.of(null))
            (outcomes[2] as AppendOutcome.Conflict).currentVersion.assert().isEqualTo(0)
            outcomes[3].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.read(voided.ref).toList().assert().isEmpty()
            log.read(type.ref("tenant", "c")).toList().size.assert().isEqualTo(1)
        }

    @Test
    fun `a voided request answers the void even where its version does not fit`(): Unit = runBlocking {
        val log = createLog(partitions = 1)
        val ref = type.ref("tenant", "a")
        log.voidRequest(ref, "voided", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        // Version 2 of an aggregate with none: a conflict, unless the request key is held, which it is by the void.
        log.append(stream("a", 2, requestId = "voided")).assert().isEqualTo(AppendOutcome.Voided.of(null))
        log.read(ref).toList().assert().isEmpty()
    }

    @Test
    fun `a group across partitions whose member meets a void fails that member alone`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val first = type.ref("tenant", "a")
        val elsewhere = generateSequence(1) { it + 1 }.map { "b-$it" }
            .first { Partitioner.partitionOf(type.ref("tenant", it), 4) != Partitioner.partitionOf(first, 4) }
        val voided = stream(elsewhere, 1, requestId = "voided")
        log.voidRequest(voided.ref, "voided", null).assert().isEqualTo(RequestLookup.Voided.of(null))

        val outcomes = log.appendAll(listOf(Append.of(stream("a", 1)), Append.of(voided)))

        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        outcomes[1].assert().isEqualTo(AppendOutcome.Voided.of(null))
        log.read(voided.ref).toList().assert().isEmpty()
        log.read(first).toList().size.assert().isEqualTo(1)
    }

    @Test
    fun `a request committed in one partition and voided in another is its stream to the type's lookup`(): Unit =
        runBlocking {
            // A log that keys a request per partition (MongoDB) places the void beside the stream; one that keys it
            // type-wide answers the stream to the void. Either way the type's lookup finds the stream.
            val log = createLog(partitions = 4)
            val committed = stream("a", 1, requestId = "both")
            log.append(committed).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val elsewhere = generateSequence(1) { it + 1 }.map { type.ref("tenant", "b-$it") }
                .first { Partitioner.partitionOf(it, 4) != Partitioner.partitionOf(committed.ref, 4) }
            log.voidRequest(elsewhere, "both", null)
            (log.findByRequestId(type, "tenant", "both") as EventStreamRecord).ref.assert().isEqualTo(committed.ref)
        }

    @Test
    fun `voids of one request in two partitions each refuse the append that meets them`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val first = type.ref("tenant", "a")
        val second = generateSequence(1) { it + 1 }.map { type.ref("tenant", "b-$it") }
            .first { Partitioner.partitionOf(it, 4) != Partitioner.partitionOf(first, 4) }
        log.voidRequest(first, "voided", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        log.voidRequest(second, "voided", null).assert().isEqualTo(RequestLookup.Voided.of(null))

        log.append(stream("a", 1, requestId = "voided")).assert().isEqualTo(AppendOutcome.Voided.of(null))
        log.append(stream(second.id, 1, requestId = "voided")).assert().isEqualTo(AppendOutcome.Voided.of(null))
        log.read(first).toList().assert().isEmpty()
        log.read(second).toList().assert().isEmpty()
    }

    @Test
    fun `a void lies where its aggregate's append meets it, whichever partition that is`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val first = type.ref("tenant", "a")
        val elsewhere = generateSequence(1) { it + 1 }.map { "b-$it" }
            .first { Partitioner.partitionOf(type.ref("tenant", it), 4) != Partitioner.partitionOf(first, 4) }
        log.voidRequest(
            type.ref("tenant", elsewhere),
            "request",
            null
        ).assert().isEqualTo(RequestLookup.Voided.of(null))

        log.append(stream(elsewhere, 1, requestId = "request")).assert().isEqualTo(AppendOutcome.Voided.of(null))
        log.findByRequestId(type.ref("tenant", elsewhere), "request").assert().isEqualTo(RequestLookup.Voided.of(null))
        // The type's lookup reads every partition, so it finds the void wherever it lies.
        log.findByRequestId(type, "tenant", "request").assert().isEqualTo(RequestLookup.Voided.of(null))
    }

    private companion object {
        /** Rounds of a void racing an append: enough that either may win on a backend that runs them at once. */
        const val RACES = 20
    }
}
