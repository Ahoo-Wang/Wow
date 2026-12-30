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

import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoException
import com.mongodb.MongoSocketReadTimeoutException
import com.mongodb.ServerAddress
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.bulk.WriteConcernError
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.unwritten
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.BsonDocument
import org.bson.Document
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A stream that a group's write may have carried is answered by what is known of it, never as one that wrote nothing:
 * behind an unknown stream of its aggregate (#8038), and in an insert the driver may have cut in batches whose later
 * batch failed (#8068).
 */
class MongoGroupCarriedTest : MongoLogFixtures() {
    @Test
    fun `a stream behind one its write left unknown is unknown itself, never a conflict`(): Unit = runBlocking {
        listOf<(List<Document>, (List<Document>) -> Unit) -> Unit>(
            // Nothing written, no reply.
            { _, _ -> },
            // Written, the reply lost.
            { documents, insert ->
                insert(documents)
                throw MongoSocketReadTimeoutException("no reply", ServerAddress(), IOException("timed out"))
            },
            // Written, its majority not confirmed.
            { documents, insert ->
                insert(documents)
                throw MongoBulkWriteException(
                    BulkWriteResult.acknowledged(documents.size, 0, 0, 0, emptyList(), emptyList()),
                    emptyList(),
                    WriteConcernError(WRITE_CONCERN_FAILED, "", "waiting for replication timed out", BsonDocument()),
                    ServerAddress(),
                    emptySet(),
                )
            },
        ).forEach { fault ->
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val client = faulty(many = { documents, insert ->
                if (documents.any { it.containsKey(MongoEventLog.GAP) }) insert(documents) else fault(documents, insert)
            })
            val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
            val group = listOf(
                stream("a", 1, aggregate = order),
                stream("a", 2, aggregate = order),
                stream("b", 1, aggregate = order),
            )

            log.appendAll(group.map { Append.of(it) })
                .forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
        }
    }

    @Test
    fun `an insert the driver may have cut in batches keeps what its earlier batches wrote`(): Unit = runBlocking {
        // A later batch's failure, which the driver throws alone and which surely applied nothing of it: the first member
        // landed, the others go alone.
        val context = MongoLogFixture.newContext()
        val order = AggregateType(context, "order")
        val log = splitting(context, landed = 1) { wroteNothing() }
        val group = listOf("a", "b", "c").map { large(stream(it, 1, aggregate = order)) }

        val outcomes = log.appendAll(group.map { Append.of(it) })

        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        group.forEach { log.read(it.ref).toList().single().requestId.assert().isEqualTo(it.requestId) }
    }

    @Test
    fun `an insert the driver may have cut in batches leaves unknown what an unproven failure left out`(): Unit =
        runBlocking {
            // The first member landed; the later batch's failure may hide an attempt of it that was applied, so the
            // others are unknown, never appended again alone (MongoAppendAppliedTest has one that was applied).
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val log = splitting(context, landed = 1) { refused() }
            val group = listOf("a", "b", "c").map { large(stream(it, 1, aggregate = order)) }

            val outcomes = log.appendAll(group.map { Append.of(it) })

            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            outcomes.drop(1).forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
            log.read(group[0].ref).toList().single().requestId.assert().isEqualTo(group[0].requestId)
            group.drop(1).forEach { log.read(it.ref).toList().assert().isEmpty() }
            // The tail goes on past the sequences no stream took.
            log.append(stream("d", 1, aggregate = order)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            tailed(log, 2).map { it.stream.ref.id }.assert().containsExactly("a", "d")
        }

    @Test
    fun `an insert the driver may have cut in batches keeps what they wrote, whatever a later one throws`(): Unit =
        runBlocking {
            // A later batch's retry meets a client closed meanwhile: not the driver's error, the first member landed.
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val log = splitting(context, landed = 1) { IllegalStateException("state should be: open") }
            val group = listOf("a", "b", "c").map { large(stream(it, 1, aggregate = order)) }

            val outcomes = log.appendAll(group.map { Append.of(it) })

            outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            group.forEach { log.read(it.ref).toList().single().requestId.assert().isEqualTo(it.requestId) }
        }

    @Test
    fun `an insert of more members than a connection may send at once keeps what its earlier batches wrote`(): Unit =
        runBlocking {
            // Small streams, past the batch count a connection falls back to: the driver may have cut them. Across
            // partitions, each member is read back at its own. The one left out goes alone when the failure surely wrote
            // nothing, and is unknown when it may hide an attempt that was applied.
            listOf<Pair<() -> RuntimeException, Class<out AppendOutcome>>>(
                ::wroteNothing to AppendOutcome.Committed::class.java,
                ::refused to AppendOutcome.Unknown::class.java,
            ).forEach { (failure, left) ->
                val context = MongoLogFixture.newContext()
                val order = AggregateType(context, "order")
                val log = splitting(context, landed = BATCH_FALLBACK, partitions = PARTITIONS, failure = failure)
                val group = (0..BATCH_FALLBACK).map { stream("a$it", 1, aggregate = order) }

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.dropLast(1).forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
                outcomes.last().assert().isInstanceOf(left)
            }
        }

    @Test
    fun `an insert the driver may have cut in batches, none of which landed nor was applied, is unwritable`(): Unit =
        runBlocking {
            // A failure that may hide an applied attempt answers each unknown instead (MongoAppendAppliedTest).
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val log = splitting(context, landed = 0) { wroteNothing() }
            val group = listOf("a", "b", "c").map { Append.of(large(stream(it, 1, aggregate = order))) }

            log.appendAll(group).assert().hasSize(3).allSatisfy { it.unwritten<MongoException>() }
        }

    @Test
    fun `an insert the driver sends whole, which a failure refuses, is unwritable without reading what landed`(): Unit =
        runBlocking {
            // Under the gate the driver sends one batch: a failure that surely applied none of it, the server's or not,
            // leaves each stream unwritable, and none is read back. One that may hide an applied attempt is unknown (#8079).
            listOf<() -> RuntimeException>(
                { wroteNothing() },
                { IllegalStateException("state should be: open") },
            ).forEach { failure ->
                val context = MongoLogFixture.newContext()
                val order = AggregateType(context, "order")
                val inserted = AtomicBoolean()
                val reads = AtomicInteger()
                val client = faulty(
                    many = { documents, insert ->
                        if (documents.none { it.containsKey(MongoEventLog.GAP) }) {
                            inserted.set(true)
                            throw failure()
                        }
                        insert(documents)
                    },
                    find = { if (inserted.get()) reads.incrementAndGet() },
                )
                val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
                val group = listOf("a", "b", "c").map { Append.of(stream(it, 1, aggregate = order)) }

                log.appendAll(group).assert().hasSize(3).allSatisfy { it.unwritten<RuntimeException>() }
                reads.get().assert().isZero()
            }
        }

    @Test
    fun `a stream held behind a refused one is a conflict, though a later round failed after a commit`(): Unit =
        runBlocking {
            // F commits in its collection; in the next, D v1 is refused (another node took it), D v2 held, and the
            // round after them, E's, fails: D v2, which no write carried, is answered by D v1's refusal, E v1 unknown,
            // and E v2, never sent, behind it.
            val context = MongoLogFixture.newContext()
            val first = AggregateType(context, "first")
            val order = AggregateType(context, "order")
            val other = MongoLogFixture.log(1, context)
            val client = faulty(many = { documents, insert ->
                val ids = documents.map { it.getString(MongoEventLog.AGGREGATE_ID) }
                if (ids.all { it == "e" }) throw refused()
                if ("d" in ids) {
                    // Another node takes D v1 once this group is sequenced, before its insert.
                    runBlocking { other.append(stream("d", 1, aggregate = order)) }
                        .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                }
                insert(documents)
            })
            val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
            val group = listOf(
                stream("f", 1, aggregate = first),
                stream("d", 1, aggregate = order),
                stream("d", 2, aggregate = order),
                stream("e", 1, aggregate = order),
                stream("e", 2, aggregate = order),
            )

            val outcomes = log.appendAll(group.map { Append.of(it) })

            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            outcomes[1].assert().isInstanceOf(AppendOutcome.Conflict::class.java)
            outcomes[2].assert().isEqualTo(outcomes[1])
            outcomes[3].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
            outcomes[4].assert().isEqualTo(AppendOutcome.Conflict(0))
        }

    @Test
    fun `a stream behind a committed one of its aggregate follows it, though one before that is unknown`(): Unit =
        runBlocking {
            // A cut insert landed A v1 and v2: the read of all fails, read again a member at a time v1's fails, v2 is
            // read as landed, v3 did not land. When the failure surely wrote nothing of it, v3 goes alone behind v2,
            // never answered by v1's unknown outcome; when it may hide an attempt that was applied, v3 is unknown too.
            listOf<Triple<() -> RuntimeException, Class<out AppendOutcome>, List<Int>>>(
                Triple(::wroteNothing, AppendOutcome.Committed::class.java, listOf(1, 2, 3)),
                Triple(::refused, AppendOutcome.Unknown::class.java, listOf(1, 2)),
            ).forEach { (failure, last, versions) ->
                val context = MongoLogFixture.newContext()
                val order = AggregateType(context, "order")
                val inserted = AtomicBoolean()
                val failed = AtomicInteger()
                val client = faulty(
                    many = { documents, insert ->
                        if (documents.size > 1 && documents.none { it.containsKey(MongoEventLog.GAP) }) {
                            inserted.set(true)
                            insert(documents.take(2))
                            throw failure()
                        }
                        insert(documents)
                    },
                    find = {
                        if (inserted.get() && failed.getAndIncrement() < 2) {
                            throw MongoException(QUOTA_EXCEEDED, "failed once after a write")
                        }
                    },
                )
                val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
                val group = (1..3).map { large(stream("a", it, aggregate = order)) }

                val outcomes = log.appendAll(group.map { Append.of(it) })

                failed.get().assert().isGreaterThanOrEqualTo(2)
                outcomes[0].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                outcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                outcomes[2].assert().isInstanceOf(last)
                log.read(group[0].ref).toList().map { it.version }.assert().containsExactlyElementsOf(versions)
            }
        }

    @Test
    fun `a stream never sent behind one a failed round left without an outcome follows it`(): Unit = runBlocking {
        // B commits, X is refused (another node took it); the next round, A v1, C and D, past the gate, fails with
        // none landed and none applied. A v2, never sent, is not unknown: it goes behind A v1, appended again alone.
        // A failure that may hide an applied attempt leaves that round unknown instead (MongoAppendAppliedTest).
        val context = MongoLogFixture.newContext()
        val order = AggregateType(context, "order")
        val other = MongoLogFixture.log(1, context)
        val client = faulty(many = { documents, insert ->
            val ids = documents.map { it.getString(MongoEventLog.AGGREGATE_ID) }
            if ("x" in ids) {
                runBlocking { other.append(stream("x", 1, aggregate = order)) }
                    .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            } else if (documents.size > 1 && documents.none { it.containsKey(MongoEventLog.GAP) }) {
                throw wroteNothing()
            }
            insert(documents)
        })
        val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
        log.append(stream("b", 1, aggregate = order)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val group = listOf(
            stream("b", 2, aggregate = order),
            stream("x", 1, aggregate = order),
            large(stream("a", 1, aggregate = order)),
            large(stream("c", 1, aggregate = order)),
            large(stream("d", 1, aggregate = order)),
            stream("a", 2, aggregate = order),
        )

        val outcomes = log.appendAll(group.map { Append.of(it) })

        outcomes[1].assert().isInstanceOf(AppendOutcome.Conflict::class.java)
        outcomes.filterIndexed { at, _ -> at != 1 }
            .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        log.read(group[2].ref).toList().map { it.version }.assert().containsExactly(1, 2)
    }

    /**
     * A server's refusal the driver does not take as a write of unknown outcome, without a word on whether an earlier
     * attempt was applied.
     */
    private fun refused(): MongoException = MongoException(QUOTA_EXCEEDED, "refused")

    /**
     * [context]'s log of [partitions] whose group inserts of more than one stream write their first [landed] documents
     * and then fail with [failure], as a cut insert's later batch does.
     */
    private fun splitting(
        context: String,
        landed: Int,
        partitions: Int = 1,
        failure: () -> RuntimeException,
    ): MongoEventLog {
        val client = faulty(many = { documents, insert ->
            if (documents.size > 1 && documents.none { it.containsKey(MongoEventLog.GAP) }) {
                if (landed > 0) insert(documents.take(landed))
                throw failure()
            }
            insert(documents)
        })
        return MongoEventLog(client, MongoLogFixture.DATABASE, context, partitions).also { it.createSchema() }
    }

    /** [stream] with an event of [LARGE_BYTES]: three of them are past the bytes the driver sends whole. */
    private fun large(stream: EventStreamRecord): EventStreamRecord = stream.copyWith(
        events = listOf(EventRecord("x.aggregate.Imported", 1, """{"blob":"${"x".repeat(LARGE_BYTES)}"}""")),
    )

    private companion object {
        /** A server error the driver does not take as a write of unknown outcome. */
        const val QUOTA_EXCEEDED = 12_501

        /** A write concern that timed out. */
        const val WRITE_CONCERN_FAILED = 64

        /** The batch count a connection falls back to when a server does not give one. */
        const val BATCH_FALLBACK = 512

        /** The partitions of a log whose group spans several. */
        const val PARTITIONS = 4

        /** An event of 400 KiB. */
        const val LARGE_BYTES = 400 * 1024
    }
}
