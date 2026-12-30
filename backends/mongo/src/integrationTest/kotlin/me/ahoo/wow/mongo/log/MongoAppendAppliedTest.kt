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

import com.mongodb.MongoCommandException
import com.mongodb.MongoException
import com.mongodb.MongoNotPrimaryException
import com.mongodb.MongoWriteException
import com.mongodb.ServerAddress
import com.mongodb.WriteError
import com.mongodb.client.MongoClient
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.unwritten
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonSerializationException
import org.bson.BsonString
import org.bson.Document
import org.bson.codecs.configuration.CodecConfigurationException
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A stream's insert that failed with an error a retry may have hidden an applied attempt behind is answered unknown,
 * never thrown (#8079): the driver tries a failed insert again and throws the last attempt's error alone, so a
 * `NotWritablePrimary`, or a refusal for want of a grant (13), may follow a first attempt that was applied. The kernel
 * then reads the stream's version instead of compensating what may be a fact. So is a failure that is not the
 * driver's own error and not proven to come before the send. Thrown, as before, is only a failure that surely applied
 * nothing ([MongoFailures.wroteNothing]): one labelled `NoWritesPerformed`, a document its collection's validator
 * refuses (121), a codec's refusal or a closed client before the send, and a block's closing, which fails before the
 * stream's insert is sent.
 *
 * The faults stand in for the driver: an insert whose first attempt ran, then the retry's failure; or a refusal of an
 * attempt that wrote nothing. `MongoAppendRetryTest` holds what the driver itself throws against a real server.
 */
class MongoAppendAppliedTest : MongoLogFixtures() {
    private val address = ServerAddress()

    private fun notPrimary(): MongoException = MongoNotPrimaryException(
        BsonDocument("ok", BsonInt32(0)).append("code", BsonInt32(NOT_WRITABLE_PRIMARY))
            .append("errmsg", BsonString("not primary")),
        address,
    )

    private fun unauthorized(): MongoException = MongoCommandException(
        BsonDocument("ok", BsonInt32(0)).append("code", BsonInt32(MongoFailures.UNAUTHORIZED))
            .append("errmsg", BsonString("not authorized on wow_v10_log to execute command { insert: ... }")),
        address,
    )

    private fun invalid(): MongoException = MongoWriteException(
        WriteError(MongoFailures.DOCUMENT_VALIDATION_FAILURE, "Document failed validation", BsonDocument()),
        address,
        emptySet(),
    )

    /** Whether [documents] are streams: a group's or a single append's insert, no placeholder. */
    private fun streams(documents: List<Document>) = documents.none { it.containsKey(MongoEventLog.GAP) }

    /**
     * [context]'s log of one partition whose next insert of streams, once [Armed.on], runs as [applied] says, then
     * fails with [failure]: the retry's refusal after a first attempt that was applied, or an attempt that wrote nothing.
     */
    private fun logOf(context: String, armed: Armed, applied: Boolean, failure: () -> RuntimeException): MongoEventLog {
        val client: MongoClient = faulty(
            many = { documents, insert ->
                if (streams(documents) && armed.fire()) {
                    if (applied) insert(documents)
                    throw failure()
                }
                insert(documents)
            },
        ) { document, insert ->
            if (streams(listOf(document)) && armed.fire()) {
                if (applied) insert()
                throw failure()
            }
            insert()
        }
        return MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
    }

    /** A fault that fires once, from when it is turned on. */
    private class Armed {
        @Volatile
        var on = false

        fun fire(): Boolean = on.also { on = false }
    }

    @Test
    fun `an append applied before its retry's refusal is unknown, and its stream is committed`(): Unit = runBlocking {
        applied.forEach { (row, failure) ->
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val armed = Armed()
            val log = logOf(context, armed, applied = true, failure)
            log.committed(stream("before", 1, aggregate = order))
            armed.on = true
            val applied = stream("applied", 1, aggregate = order)

            // Main threw it, and the kernel compensated a command whose stream is committed.
            log.append(applied).assert().describedAs(row).isInstanceOf(AppendOutcome.Unknown::class.java)

            MongoLogFixture.log(1, context).read(applied.ref).toList().map { it.requestId }
                .assert().describedAs(row).containsExactly(applied.requestId)
            log.committed(stream("after", 1, aggregate = order))
            tailed(log, 3).map { it.stream.ref.id }.assert().describedAs(row)
                .containsExactly("before", "applied", "after")
        }
    }

    @Test
    fun `a group's batch applied before its retry's refusal answers each stream unknown, each committed`(): Unit =
        runBlocking {
            applied.forEach { (row, failure) ->
                val context = MongoLogFixture.newContext()
                val order = AggregateType(context, "order")
                val armed = Armed()
                val log = logOf(context, armed, applied = true, failure)
                val group = listOf("a", "b").map { stream(it, 1, aggregate = order) }
                armed.on = true

                log.appendAll(group.map { Append.of(it) })
                    .forEach { it.assert().describedAs(row).isInstanceOf(AppendOutcome.Unknown::class.java) }

                group.forEach { stream ->
                    MongoLogFixture.log(1, context).read(stream.ref).toList().map { it.requestId }
                        .assert().describedAs(row).containsExactly(stream.requestId)
                }
                tailed(log, 2).map { it.stream.ref.id }.assert().describedAs(row).containsExactly("a", "b")
            }
        }

    @Test
    fun `a refusal that surely wrote nothing is unwritable, and the tail goes on past its sequence`(): Unit = runBlocking {
        mapOf<String, () -> RuntimeException>(
            "NoWritesPerformed" to ::wroteNothing,
            "document validation (121)" to ::invalid,
            "a value no codec takes, as the command is encoded" to {
                CodecConfigurationException("Can't find a codec for class java.lang.Object.")
            },
            "a closed client" to { IllegalStateException("state should be: open") },
        ).forEach { (row, failure) ->
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val armed = Armed()
            val log = logOf(context, armed, applied = false, failure)
            log.committed(stream("before", 1, aggregate = order))
            armed.on = true
            val refused = stream("refused", 1, aggregate = order)

            // A closed client's is the retryable error the store translates it to, its cause the driver's (#6747).
            val failed = log.append(refused).unwritten<Exception>()
            generateSequence<Throwable>(failed) { it.cause }.map { it::class }.toList()
                .assert().describedAs(row).contains(failure()::class)

            MongoLogFixture.log(1, context).read(refused.ref).toList().assert().describedAs(row).isEmpty()
            log.committed(stream("after", 1, aggregate = order))
            tailed(log, 2).map { it.stream.ref.id }.assert().describedAs(row).containsExactly("before", "after")
        }
    }

    @Test
    fun `a group's batch refused with no attempt written is unwritable`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val order = AggregateType(context, "order")
        val armed = Armed()
        val log = logOf(context, armed, applied = false, ::wroteNothing)
        armed.on = true

        log.appendAll(listOf("a", "b").map { Append.of(stream(it, 1, aggregate = order)) })
            .assert().hasSize(2).allSatisfy { it.unwritten<MongoException>() }
        log.read(order.ref("tenant", "a")).toList().assert().isEmpty()
    }

    @Test
    fun `a cut group's refusal behind attempts the majority's read missed answers each stream unknown`(): Unit =
        runBlocking {
            // The attempt the retry's 13 hid reaches the primary's collection, but not the majority the read asks, so
            // nothing reads as landed: main threw the group, and the kernel compensated streams that committed. Each
            // is unknown instead, never appended again alone, whose duplicate key's lookup, a majority's read too,
            // would answer a conflict for it.
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val armed = Armed()
            val hidden = ArrayList<Document>()
            val client = faulty(
                many = { documents, insert ->
                    when {
                        streams(documents) && armed.fire() -> {
                            hidden += documents
                            throw unauthorized()
                        }
                        // The hidden attempt is on the primary before the placeholders that follow the read.
                        !streams(documents) && hidden.isNotEmpty() -> {
                            insert(hidden.toList())
                            hidden.clear()
                        }
                    }
                    insert(documents)
                },
            )
            val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
            val group = listOf("a", "b", "c").map { large(stream(it, 1, aggregate = order)) }
            armed.on = true

            log.appendAll(group.map { Append.of(it) })
                .forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }

            // What the kernel reads to settle each: its version slot holds its stream, so each is committed.
            group.forEach { stream ->
                log.readEntries(stream.ref, 1, 1).toList().map { it.stream.requestId }
                    .assert().containsExactly(stream.requestId)
            }
            tailed(log, 3).map { it.stream.ref.id }.assert().containsExactly("a", "b", "c")
        }

    @Test
    fun `a cut group's later batch applied behind a refusal is unknown, though the batch before it landed`(): Unit =
        runBlocking {
            // The first batch, A v1, landed. The second, A v2 and v3, was applied by the attempt the retry's 13 hid, on
            // the primary but not yet in the majority the read asks. Appended again alone, A v2 would meet its own
            // stream and stop its aggregate, and v3 would be a conflict: a command compensated whose stream the log
            // holds.
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val armed = Armed()
            val hidden = ArrayList<Document>()
            val client = faulty(
                many = { documents, insert ->
                    if (streams(documents) && armed.fire()) {
                        insert(documents.take(1))
                        hidden += documents.drop(1)
                        throw unauthorized()
                    }
                    // The hidden attempt is on the primary before the placeholders that follow the read.
                    if (!streams(documents) && hidden.isNotEmpty()) {
                        insert(hidden.toList())
                        hidden.clear()
                    }
                    insert(documents)
                },
            )
            val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
            val group = (1..3).map { large(stream("a", it, aggregate = order)) }
            armed.on = true

            val outcomes = log.appendAll(group.map { Append.of(it) })

            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            outcomes.drop(1).forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
            hidden.assert().isEmpty()
            log.read(group[0].ref).toList().map { it.requestId }
                .assert().containsExactlyElementsOf(group.map { it.requestId })
            // The next version follows what the log holds, not what the group last saw of the aggregate.
            log.committed(stream("a", 4, aggregate = order))
            tailed(log, 4).map { it.stream.version }.assert().containsExactly(1, 2, 3, 4)
        }

    @Test
    fun `a cut group refused unproven, nothing landed, answers each stream unknown, none tried again`(): Unit =
        runBlocking {
            // Main threw it, and the kernel compensated each command; none is appended again alone behind an attempt
            // the read may have missed, and none is thrown. A member whose read fails shows nothing landed either.
            val rows = mapOf("every read answers" to 0, "the group's read and its first member's fail" to 2)
            rows.forEach { (row, fails) ->
                val context = MongoLogFixture.newContext()
                val order = AggregateType(context, "order")
                val armed = Armed()
                val cut = AtomicBoolean()
                val inserts = AtomicInteger()
                val reads = AtomicInteger()
                val client = faulty(
                    many = { documents, insert ->
                        if (streams(documents)) inserts.incrementAndGet()
                        if (streams(documents) && armed.fire()) {
                            cut.set(true)
                            throw unauthorized()
                        }
                        insert(documents)
                    },
                    find = {
                        if (cut.get() && reads.incrementAndGet() <= fails) throw MongoException("read failed")
                    },
                ) { document, insert ->
                    if (streams(listOf(document))) inserts.incrementAndGet()
                    insert()
                }
                val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
                val group = listOf("a", "b", "c").map { large(stream(it, 1, aggregate = order)) }
                armed.on = true

                log.appendAll(group.map { Append.of(it) })
                    .forEach { it.assert().describedAs(row).isInstanceOf(AppendOutcome.Unknown::class.java) }

                inserts.get().assert().describedAs("$row: inserts of streams").isEqualTo(1)
                group.forEach { stream ->
                    log.readEntries(stream.ref, 1, 1).toList().assert().describedAs(row).isEmpty()
                }
            }
        }

    @Test
    fun `a block's closing that fails sends nothing of the stream, unwritable, and the tail goes on`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val cart = AggregateType(context, "cart")
            val closing = Armed()
            val client = faulty { document, insert ->
                if (document.getString(MongoEventLog.GAP) == MongoEventLog.GAP_CLOSED && closing.fire()) {
                    throw IllegalStateException("the closing failed outside MongoDB")
                }
                insert()
            }
            val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
            log.committed(stream("before", 1, aggregate = order))
            closing.on = true
            // The first stream of cart, a collection the open block was not reserved for, takes a new block, whose
            // insert follows the old block's closing.
            val unsent = stream("unsent", 1, aggregate = cart)

            log.append(unsent).unwritten<IllegalStateException>()

            closing.on.assert().isFalse()
            log.read(unsent.ref).toList().assert().isEmpty()
            log.committed(stream("after", 1, aggregate = cart))
            tailed(log, 2).map { it.stream.ref.id }.assert().containsExactly("before", "after")
        }

    /** The failures that may follow an applied attempt: a retry's refusals, and failures that are not the driver's. */
    private val applied: Map<String, () -> RuntimeException> = mapOf(
        "NotWritablePrimary" to ::notPrimary,
        "unauthorized (13)" to ::unauthorized,
        // Neither says it came before the send: one decoding the reply comes after the write (#8079).
        "a BSON error, as the reply is decoded" to { BsonSerializationException("Detected unknown BSON type") },
        "a defect outside the driver" to { IllegalStateException("a defect") },
    )

    private suspend fun EventLog.committed(stream: EventStreamRecord) =
        append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)

    /** [stream] with an event of [LARGE_BYTES]: three of them are past the bytes the driver sends whole. */
    private fun large(stream: EventStreamRecord): EventStreamRecord = stream.copyWith(
        events = listOf(EventRecord("x.aggregate.Imported", 1, """{"blob":"${"x".repeat(LARGE_BYTES)}"}""")),
    )

    private companion object {
        /** The server's `NotWritablePrimary`. */
        const val NOT_WRITABLE_PRIMARY = 10107

        /** An event of 400 KiB. */
        const val LARGE_BYTES = 400 * 1024
    }
}
