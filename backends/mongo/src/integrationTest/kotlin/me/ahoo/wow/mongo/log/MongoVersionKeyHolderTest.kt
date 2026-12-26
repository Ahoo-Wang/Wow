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

import com.mongodb.MongoException
import com.mongodb.client.MongoClient
import com.mongodb.client.model.Filters
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * A stream's insert that the version key refused is unknown only while what took the version can be the request's own
 * stream; when it is another request's, or gone, it is a conflict, as before (#8152). A majority read misses a stream
 * the primary alone holds yet, so the append reads the primary as it stands then, and only then: once the majority
 * shows the version taken it reads nothing more, and a commit reads nothing at all. A lookup after a duplicate key
 * that fails is unknown, never thrown: what took the key may be the request's own stream, which compensating would
 * undo.
 *
 * A test container is a single-node replica set, whose majority is the primary. A stream on the primary that a
 * majority does not hold yet is stood in for by a fault that hides it from the log's majority reads ([hiding]); the
 * read of the primary is not majority, and sees it.
 */
class MongoVersionKeyHolderTest : MongoLogFixtures() {
    private val logContext = MongoLogFixture.newContext()
    private val order = AggregateType(logContext, "order")

    /** A majority read's filter that no longer matches [requestId]'s stream: one only the primary holds yet. */
    private fun hiding(requestId: String): (Bson) -> Bson =
        { filter -> Filters.and(filter, Filters.ne(MongoEventLog.REQUEST_ID, requestId)) }

    /** [logContext]'s log of one partition on [client], its schema created. */
    private fun logOf(client: MongoClient) =
        MongoEventLog(client, MongoLogFixture.DATABASE, logContext, 1).also { it.createSchema() }

    /** A log whose majority reads miss [requestId]'s stream, and whose reads by a filter, once [find] throws, fail. */
    private fun hidingLog(requestId: String, real: MongoClient = MongoLogFixture.client, find: (Bson) -> Unit = {}) =
        logOf(faulty(find = find, majority = hiding(requestId), real = real))

    /** Another node's log, which commits each stream and whose reads the faults do not reach. */
    private val other: EventLog = MongoLogFixture.log(1, logContext)

    private suspend fun EventLog.committed(stream: EventStreamRecord) =
        append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)

    /** The placeholders of the `order` collection that were filled for an outcome of [reason]. */
    private fun filled(reason: String) = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        .getCollection(collection(logContext, "order"))
        .countDocuments(Filters.eq(MongoEventLog.GAP, reason))

    /** `a`'s stream at version 2, committed by another node; `a`'s first stream is committed and in the majority. */
    private suspend fun secondOfA(): EventStreamRecord {
        other.committed(stream("a", 1, aggregate = order))
        return stream("a", 2, aggregate = order).also { other.committed(it) }
    }

    @Test
    fun `a retry of its request whose stream only the primary holds is unknown, settled once a majority has it`(): Unit =
        runBlocking {
            val own = secondOfA()
            val hidden = hidingLog(own.requestId)

            // Main: Conflict(1), so the kernel compensated a command whose stream is committed.
            hidden.append(own).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
            filled(MongoEventLog.GAP_UNKNOWN).assert().isEqualTo(1L)
            // The kernel's read of the slot (majority) is empty while the majority misses the stream: it answers
            // `CommandOutcome.Unknown` and compensates nothing (`KernelReservationTest`'s empty-slot row).
            hidden.readEntries(own.ref, 2, 2).toList().assert().isEmpty()
            // Once the majority has it, the same request answers its committed stream.
            val settled = logOf(MongoLogFixture.client).append(own)
            (settled as AppendOutcome.AlreadyCommitted).existing.requestId.assert().isEqualTo(own.requestId)
        }

    @Test
    fun `a request key whose stream only the primary holds answers unknown, settled once a majority has it`(): Unit =
        runBlocking {
            val first = stream("a", 1, aggregate = order).also { other.committed(it) }
            val hidden = hidingLog(first.requestId)
            // A creation sent again under another aggregate id meets the first stream's request key alone: while only
            // the primary holds the first stream, the lookup must not answer AlreadyCommitted (#10383).
            val retry = stream("b", 1, requestId = first.requestId, aggregate = order)

            hidden.append(retry).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
            filled(MongoEventLog.GAP_UNKNOWN).assert().isEqualTo(1L)

            val group = hidden.appendAll(
                listOf(Append.of(stream("c", 1, aggregate = order)), Append.of(retry)),
            )
            group[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            group[1].assert().isInstanceOf(AppendOutcome.Unknown::class.java)

            val settled = logOf(MongoLogFixture.client).append(retry) as AppendOutcome.AlreadyCommitted
            settled.existing.ref.assert().isEqualTo(first.ref)
            settled.existing.requestId.assert().isEqualTo(first.requestId)
        }

    @Test
    fun `a member appended again alone that meets its own stream only the primary holds is unknown`(): Unit =
        runBlocking {
            val own = secondOfA()
            // The oversized stream stops the group's insert after `before`, so `a` is appended again, alone.
            val outcomes = hidingLog(own.requestId).appendAll(
                listOf(
                    Append.of(stream("before", 1, aggregate = order)),
                    Append.of(oversized(stream("big", 1, aggregate = order))),
                    Append.of(own),
                ),
            )
            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            outcomes[1].assert().isInstanceOf(AppendOutcome.Rejected::class.java)
            // Main: Conflict(1).
            outcomes[2].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        }

    @Test
    fun `a group member whose own stream only the primary holds is unknown, the others committed`(): Unit =
        runBlocking {
            val own = secondOfA()
            val outcomes = hidingLog(own.requestId).appendAll(
                listOf(Append.of(stream("b", 1, aggregate = order)), Append.of(own)),
            )
            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            // Main: Conflict(1).
            outcomes[1].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        }

    @Test
    fun `another request's stream only the primary holds is a conflict, after one read of the primary`(): Unit =
        runBlocking {
            val theirs = secondOfA()
            val hidden = hidingLog(theirs.requestId, CountedMongo.client)
            // The log's collection made sure of, so what is counted is the append's alone.
            hidden.committed(stream("warm", 1, aggregate = order))
            val (outcome, sent) = CountedMongo.commandsOf {
                runBlocking { hidden.append(stream("a", 2, aggregate = order)) }
            }
            outcome.assert().isEqualTo(AppendOutcome.Conflict(1))
            // The current version, the primary's slot, the request: one read more than main. On a replica set of
            // several members a loser of a race usually meets the winner before a majority has it: this window.
            sent.findsAfterInsert().assert().isEqualTo(3)
            val group = hidden.appendAll(
                listOf(Append.of(stream("c", 1, aggregate = order)), Append.of(stream("a", 2, aggregate = order))),
            )
            group[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            group[1].assert().isEqualTo(AppendOutcome.Conflict(1))
        }

    @Test
    fun `a commit, and a conflict the majority shows, read no more than before`(): Unit = runBlocking {
        val counted = logOf(faulty(real = CountedMongo.client))
        counted.committed(stream("a", 1, aggregate = order))
        val (committed, committedSent) = CountedMongo.commandsOf {
            runBlocking { counted.append(stream("a", 2, aggregate = order)) }
        }
        committed.assert().isInstanceOf(AppendOutcome.Committed::class.java)
        committedSent.map { it.name }.assert().containsExactly("insert")

        // Another request took version 3, and the majority shows it: no read of the primary.
        other.committed(stream("a", 3, aggregate = order))
        val (taken, takenSent) = CountedMongo.commandsOf {
            runBlocking { counted.append(stream("a", 3, aggregate = order)) }
        }
        taken.assert().isEqualTo(AppendOutcome.Conflict(3))
        // The current version and the request, as on main.
        takenSent.findsAfterInsert().assert().isEqualTo(2)
    }

    /** The reads of the `order` collection sent after the stream's insert into it: the lookups after its refusal. */
    private fun List<CountedMongo.Sent>.findsAfterInsert(): Int {
        val orders = collection(logContext, "order")
        return dropWhile { it.name != "insert" || it.collection != orders }
            .count { it.name == "find" && it.collection == orders }
    }

    /** A fault that throws [failure] at a read by a filter that [reads] says, once armed, after [skip] such reads. */
    private class FailingRead(
        private val reads: (String) -> Boolean,
        private var skip: Int,
        private val failure: () -> RuntimeException,
    ) {
        @Volatile
        var armed = false

        val find: (Bson) -> Unit = { filter ->
            if (armed && reads(filter.toBsonDocument().toJson()) && skip-- == 0) {
                armed = false
                throw failure()
            }
        }
    }

    private fun refused() = MongoException(QUOTA_EXCEEDED, "refused once")

    @Test
    fun `a lookup that fails after a duplicate key is unknown, its sequence filled unknown`(): Unit = runBlocking {
        val own = secondOfA()
        val requests: (String) -> Boolean = { MongoEventLog.REQUEST_ID in it && MongoEventLog.VERSION !in it }
        val currentVersion: (String) -> Boolean = { "\$gte" in it && MongoEventLog.VERSION in it }
        val slot: (String) -> Boolean = { MongoEventLog.REQUEST_ID in it && MongoEventLog.VERSION in it }
        data class Row(val name: String, val reads: (String) -> Boolean, val skip: Int, val stream: EventStreamRecord)
        val rows = listOf(
            // (a) The request key refused `b`'s first stream, under `a`'s request id; its lookup fails.
            Row("request key", requests, 0, stream("b", 1, requestId = own.requestId, aggregate = order)),
            // (b) The version key refused it; the read of the current version fails.
            Row("current version", currentVersion, 0, stream("a", 2, aggregate = order)),
            // (d) The version key refused it, and the majority shows nothing there; the read of the primary fails.
            Row("primary's slot", slot, 0, stream("a", 2, aggregate = order)),
        )
        rows.forEach { row ->
            listOf(::refused, { IllegalStateException("state should be: open") }).forEach { failure ->
                val fault = FailingRead(row.reads, row.skip, failure)
                val hidden = hidingLog(own.requestId, find = fault.find)
                val before = filled(MongoEventLog.GAP_UNKNOWN)
                fault.armed = true
                // Main: thrown, and compensated; (d): Conflict(1).
                hidden.append(row.stream).assert().describedAs(row.name).isInstanceOf(AppendOutcome.Unknown::class.java)
                fault.armed.assert().describedAs(row.name).isFalse()
                filled(MongoEventLog.GAP_UNKNOWN).assert().describedAs(row.name).isEqualTo(before + 1)
            }
        }
        // (c) The version taken in the majority, so a conflict; the request's lookup after it fails.
        val fault = FailingRead(requests, 0, ::refused)
        val warm = logOf(faulty(find = fault.find))
        warm.committed(stream("z", 1, aggregate = order))
        other.committed(stream("z", 2, aggregate = order))
        val before = filled(MongoEventLog.GAP_UNKNOWN)
        fault.armed = true
        // Main: thrown as it is, after the sequence was filled failed.
        warm.append(stream("z", 2, aggregate = order)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        fault.armed.assert().isFalse()
        filled(MongoEventLog.GAP_UNKNOWN).assert().isEqualTo(before + 1)
    }

    /** [stream] with an event too large for one MongoDB document: 17 MiB, beyond the 16 MiB limit. */
    private fun oversized(stream: EventStreamRecord): EventStreamRecord = stream.copyWith(
        events = listOf(EventRecord("x.aggregate.Imported", 1, """{"blob":"${"x".repeat(OVERSIZED_BYTES)}"}""")),
    )

    private companion object {
        const val QUOTA_EXCEEDED = 12_501
        const val OVERSIZED_BYTES = 17 * 1024 * 1024
    }
}
