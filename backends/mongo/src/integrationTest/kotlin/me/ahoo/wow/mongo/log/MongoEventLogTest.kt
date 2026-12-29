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
import com.mongodb.MongoSocketReadException
import com.mongodb.MongoSocketWriteException
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCursor
import com.mongodb.client.model.Filters
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.ClockedMongo
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.StoreCallMarks
import me.ahoo.wow.tck.log.EventLogSpec
import org.bson.Document
import org.junit.jupiter.api.Test
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class MongoEventLogTest : EventLogSpec() {
    override fun createLog(context: String, partitions: Int): EventLog = MongoLogFixture.log(partitions, context)

    override val opensOneStorePerContext: Boolean = true

    /** The request key leads with the partition: unique within one (#8545). */
    override val requestKeySpansType: Boolean = false

    /**
     * Another node's log whose inserts of streams (a document with a `version`, not a placeholder) are held before they
     * reach the server: the node numbered the stream from its block already, so its sequence is open while it is held.
     */
    override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog {
        val client = faulty(
            insert = { document, write ->
                if (document.containsKey(MongoEventLog.VERSION)) hold()
                write()
            },
            many = { documents, insert ->
                if (documents.any { it.containsKey(MongoEventLog.VERSION) }) hold()
                insert(documents)
            },
        )
        // Its append's deadline runs through the hold: as long as the case may hold it.
        val options = MongoEventLogOptions(appendTimeout = HELD_APPEND_TIMEOUT)
        return MongoEventLog(client, MongoLogFixture.DATABASE, context, partitions, options = options)
            .also { it.createSchema() }
    }

    /** Its refusal of a type is held by its own suites (`MongoTypeRefusalTest`, `MongoAppendAllRefusedTypeTest`). */
    override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog? = null

    override fun createSnapshots(context: String): SnapshotStore =
        MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context).also { it.createSchema() }

    /** Its first find after its first `insertMany` fails, once: the lookup of a stream the insert refused. */
    override fun failingReadAfterWrite(context: String, partitions: Int): EventLog {
        var wrote = false
        var failed = false
        val client = faulty(
            many = { documents, insert ->
                try {
                    insert(documents)
                } finally {
                    wrote = true
                }
            },
            find = {
                if (wrote && !failed) {
                    failed = true
                    throw MongoException(QUOTA_EXCEEDED, "failed once after a write")
                }
            },
        )
        return MongoEventLog(client, MongoLogFixture.DATABASE, context, partitions).also { it.createSchema() }
    }

    /** Its first insert of streams, a group's or one alone, is applied, and the reply never read. */
    override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog {
        val first = AtomicBoolean(true)
        fun loseOnce(streams: Boolean) {
            if (streams && first.compareAndSet(true, false)) {
                lost()
                throw MongoSocketReadException("the reply was lost", ServerAddress(), IOException("connection reset"))
            }
        }
        val client = faulty(
            insert = { document, write ->
                write()
                loseOnce(document.containsKey(MongoEventLog.VERSION))
            },
            many = { documents, insert ->
                insert(documents)
                loseOnce(documents.any { it.containsKey(MongoEventLog.VERSION) })
            },
        )
        return MongoEventLog(client, MongoLogFixture.DATABASE, context, partitions).also { it.createSchema() }
    }

    /**
     * Severs the first stream write with a socket write failure: a single-document `insertOne` is dropped before
     * reaching the server (applying nothing; `losingAnswer` covers the committed-before-disconnect path), while a
     * multi-stream `insertMany` applies its first document and severs before the rest so the contract checks both a
     * whole standing stream and an absent stream in one mid-batch disconnect.
     */
    override fun disconnectingWrite(context: String, partitions: Int, disconnected: () -> Unit): EventLog {
        val first = AtomicBoolean(true)
        val client = faulty(
            insert = { document, write ->
                if (document.containsKey(MongoEventLog.VERSION) && first.compareAndSet(true, false)) {
                    disconnected()
                    throw MongoSocketWriteException(
                        "connection reset while sending",
                        ServerAddress(),
                        IOException("connection reset"),
                    )
                }
                write()
            },
            many = { documents, insert ->
                if (documents.any { it.containsKey(MongoEventLog.VERSION) } && first.compareAndSet(true, false)) {
                    if (documents.size > 1) {
                        insert(documents.take(1))
                    }
                    disconnected()
                    throw MongoSocketWriteException(
                        "connection reset mid-batch",
                        ServerAddress(),
                        IOException("connection reset"),
                    )
                }
                insert(documents)
            },
        )
        return MongoEventLog(client, MongoLogFixture.DATABASE, context, partitions).also { it.createSchema() }
    }

    override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean {
        val type = entry.stream.ref.type
        val collection = MongoNames.of(MongoEventLog.PREFIX, type.context, type.name)
        val id = MongoEventLog.positionId(entry.position.partition, entry.position.sequence)
        val deleted = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(collection)
            .withWriteConcern(WriteConcern.MAJORITY)
            .deleteOne(
                Filters.and(
                    Filters.eq(MongoEventLog.PARTITION, entry.position.partition),
                    Filters.eq(MongoEventLog.ID, id),
                ),
            )
        deleted.deletedCount.assert().isEqualTo(1L)
        return true
    }

    /** A decimal of 40 significant digits: MongoDB keeps at most 34 exactly. */
    override fun refused(stream: EventStreamRecord): EventStreamRecord = stream.copyWith(
        events = listOf(
            EventRecord("x.aggregate.Priced", 1, """{"amount":1.234567890123456789012345678901234567890}""")
        ),
    )

    @Test
    fun `a clocked group append should mark each instant the log sees, its driver's commands within it`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val log = MongoEventLog(ClockedMongo.client, MongoLogFixture.DATABASE, context, 2)
                .also { it.createSchema() }
            val type = AggregateType(context, "order")
            val marks = StoreCallMarks()
            withContext(marks) {
                log.appendAll(listOf("a", "b", "c").map { Append.of(stream(it, 1, aggregate = type), null) })
            }.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            marks.marked.assert().isTrue()
            listOf(marks.taken, marks.entered, marks.onThread, marks.acquired, marks.sent, marks.read, marks.released)
                .zipWithNext().forEach { (earlier, later) -> later.assert().isGreaterThanOrEqualTo(earlier) }
            // One insert between sent and read; a lookup while the group was built is not the call's command.
            marks.commands.assert().isGreaterThanOrEqualTo(1)
            marks.command.assert().isPositive().isLessThanOrEqualTo(marks.read - marks.sent)
            // Version 1 needs no previous sequence: the documents were built, nothing looked up.
            marks.encode.assert().isPositive()
            marks.lookups.assert().isZero()
            // Certain: a new log holds no block, so its first allocation in a partition reserves one, a counter write
            // the driver reports before the first insert.
            marks.bindCommands.assert().isGreaterThanOrEqualTo(1)
            marks.bindCommand.assert().isPositive()
            // Another log of the context remembers no last sequence: its group of versions 2 looks each up once.
            val fresh = MongoEventLog(ClockedMongo.client, MongoLogFixture.DATABASE, context, 2)
            val again = StoreCallMarks()
            withContext(again) {
                fresh.appendAll(listOf("a", "b").map { Append.of(stream(it, 2, aggregate = type), null) })
            }.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            again.lookups.assert().isEqualTo(2)
            // The two lookups are commands before the first insert too, beside the new log's reservation.
            again.bindCommands.assert().isGreaterThanOrEqualTo(3)
            again.lookup.assert().isPositive().isLessThanOrEqualTo(again.sent - again.acquired)
            // Unclocked, the call holds no marks: the listener adds nothing to the earlier call's.
            val counted = marks.commands
            log.appendAll(listOf("d", "e").map { Append.of(stream(it, 1, aggregate = type), null) })
            marks.commands.assert().isEqualTo(counted)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a commit of this log costs its idle tail one read`(): Unit = runBlocking {
        // B.D diagnostics: the poll a commit wakes finds the entry and keeps the backoff, without a run of short polls.
        // What makes the count certain (#11628, mirroring PostgresEventLogTest #7709): the tail waits on a clock the
        // test holds, so only a commit or the test ends a wait and no idle poll falls among the commits, however slow
        // the runner; and its last idle read is held once its collection cursor has closed (after both the counter
        // find and the collection find have answered), so the first commit comes after every read so far has queried.
        // A read that took its mark before a commit and queried after it would find the entry unwoken, and rightly
        // bring the tail back to its poll interval.
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clock = TestCoroutineScheduler()
        // The clock's time as each read of the tail queries: when the wait before it ended.
        val queriedAt = CopyOnWriteArrayList<Long>()
        val context = MongoLogFixture.newContext()
        val type = AggregateType(context, "order")
        val client = holdingTailRead(CountedMongo.client, IDLE_POLLS + 1, held, release) {
            queriedAt += clock.currentTime
        }
        val log = MongoEventLog(
            client,
            MongoLogFixture.DATABASE,
            context,
            1,
            options = MongoEventLogOptions(pollInterval = 1.milliseconds, maxPollInterval = 1.hours),
        ).also { it.createSchema() }
        log.append(stream("a", 1, aggregate = type))
        val counters = countersCollection(context)

        // Each read of the tail begins with one find of the partition's counter.
        fun reads(mark: Int) = CountedMongo.since(mark).count { it.name == "find" && it.collection == counters }
        val received = Channel<LogEntry>(Channel.UNLIMITED)
        val tail = launch(UnconfinedTestDispatcher(clock)) { log.tail(0).collect { received.send(it) } }
        try {
            withTimeout(tailTimeout) { received.receive() }
            // Twelve empty polls, each fired by the clock, back the tail off to seconds between polls; the twelfth is
            // held once its collection cursor has closed.
            withTimeout(tailTimeout) {
                while (held.count > 0) {
                    clock.advanceUntilIdle()
                    delay(1)
                }
            }
            val mark = CountedMongo.begin()
            val idleSince = queriedAt.last()
            // A commit the held read cannot find: released, the tail finds the commit counted since its mark, so its
            // next poll is woken.
            log.append(stream("a", 2, aggregate = type))
            release.countDown()
            withTimeout(tailTimeout) { received.receive() }.stream.version.assert().isEqualTo(2)
            for (version in 3..COMMITS + 1) {
                log.append(stream("a", version, aggregate = type))
                withTimeout(tailTimeout) { received.receive() }.stream.version.assert().isEqualTo(version)
            }
            reads(mark).assert().isEqualTo(COMMITS)
            // The backoff is kept: the clock moved on, the tail reads next once the wait it had backed off to is over,
            // not after its poll interval. That read's time is the one taken as it queried: by the time the clock is
            // read again, it may have run the wait after that read too.
            val woken = queriedAt.size
            withTimeout(tailTimeout) {
                while (queriedAt.size == woken) {
                    clock.advanceUntilIdle()
                    delay(1)
                }
            }
            (queriedAt[woken] - idleSince).milliseconds.assert().isEqualTo(BACKED_OFF)
        } finally {
            release.countDown()
            tail.cancel()
        }
    }

    /**
     * [target], calling [queried] as each majority tail read of a log collection opens its cursor, and whose [nth]
     * read, once its cursor has closed, counts [held] down and waits for [release]: what is committed meanwhile, that
     * read cannot find.
     */
    private fun holdingTailRead(
        target: MongoClient,
        nth: Int,
        held: CountDownLatch,
        release: CountDownLatch,
        queried: () -> Unit,
    ): MongoClient {
        val reads = AtomicInteger()
        return faulty(
            opened = { iterable -> holdingFindIterable(iterable, reads, nth, held, release, queried) },
            real = target,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun holdingFindIterable(
        real: FindIterable<Document>,
        reads: AtomicInteger,
        nth: Int,
        held: CountDownLatch,
        release: CountDownLatch,
        queried: () -> Unit,
    ): FindIterable<Document> {
        lateinit var wrapped: FindIterable<Document>
        wrapped = Proxy.newProxyInstance(
            FindIterable::class.java.classLoader,
            arrayOf(FindIterable::class.java),
        ) { _, method, args ->
            try {
                if ((method.name == "iterator" || method.name == "cursor") && args.isNullOrEmpty()) {
                    queried()
                    val cursor = method.invoke(real) as MongoCursor<Document>
                    if (reads.incrementAndGet() != nth) cursor else holdingOnClose(cursor, held, release)
                } else {
                    val result = method.invoke(real, *(args ?: emptyArray()))
                    if (result === real) wrapped else result
                }
            } catch (target: InvocationTargetException) {
                throw target.targetException
            }
        } as FindIterable<Document>
        return wrapped
    }

    private fun holdingOnClose(
        cursor: MongoCursor<Document>,
        held: CountDownLatch,
        release: CountDownLatch,
    ): MongoCursor<Document> = object : MongoCursor<Document> by cursor {
        private val closed = AtomicBoolean(false)

        override fun close() {
            try {
                cursor.close()
            } finally {
                if (closed.compareAndSet(false, true)) {
                    held.countDown()
                    release.await()
                }
            }
        }
    }

    private companion object {
        const val IDLE_POLLS = 12
        const val COMMITS = 5

        /** The wait [IDLE_POLLS] empty polls back a tail off to from a poll interval of 1 ms, each doubling it. */
        val BACKED_OFF = (1 shl IDLE_POLLS).milliseconds
        const val QUOTA_EXCEEDED = 12_501

        /** At least the TCK's tail timeout, the longest a case holds a write. */
        val HELD_APPEND_TIMEOUT = 1.minutes
    }
}
