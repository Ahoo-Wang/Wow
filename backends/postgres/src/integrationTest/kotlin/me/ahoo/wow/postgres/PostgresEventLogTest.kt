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

package me.ahoo.wow.postgres

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.tck.log.EventLogSpec
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

class PostgresEventLogTest : EventLogSpec() {
    override fun createLog(context: String, partitions: Int): EventLog = PostgresFixture.log(partitions, context)

    override val opensOneStorePerContext: Boolean = true

    /** The request key is `(tenant_id, request_id)` of each type table, across its partitions. */
    override val requestKeySpansType: Boolean = true

    /** Another node's log, its append statements held before they run: PostgreSQL takes the sequence in them. */
    override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog =
        PostgresEventLog(holdingWrites(PostgresFixture.dataSource, hold), context, partitions)
            .also { it.createSchema() }

    /** Its refusal of a type is held by its own suites (`PostgresTypeRefusalTest`, `PostgresAppendAllRefusedTypeTest`). */
    override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog? = null

    override fun createSnapshots(context: String): SnapshotStore =
        PostgresSnapshotStore(PostgresFixture.dataSource, context)

    override fun snapshotTailsOf(log: EventLog, snapshots: SnapshotStore): SnapshotTailReader =

        (log as PostgresEventLog).snapshotTailsWith(snapshots as PostgresSnapshotStore)

    /** Its first query after its first group statement fails, once: the lookup of a stream the statement refused. */
    override fun failingReadAfterWrite(context: String, partitions: Int): EventLog {
        val wrote = AtomicBoolean(false)
        val failed = AtomicBoolean(false)
        val target = PostgresFixture.dataSource
        val dataSource = proxy(DataSource::class.java, target) { name, _ ->
            if (name != "getConnection") return@proxy null
            val connection = target.connection
            proxy(Connection::class.java, connection) { method, arguments ->
                if (method != "prepareStatement") return@proxy null
                val sql = arguments[0] as String
                val statement = connection.prepareStatement(sql)
                proxy(PreparedStatement::class.java, statement) { call, _ ->
                    when {
                        call != "executeQuery" && call != "execute" -> null
                        // The group's statement, after its bound's: run as the append runs it.
                        GROUP_STATEMENT in sql -> statement.execute().also { wrote.set(true) }
                        wrote.get() && failed.compareAndSet(false, true) ->
                            throw SQLException("failed once after a write", CONNECTION_FAILURE)
                        else -> null
                    }
                }
            }
        }
        return PostgresEventLog(dataSource, context, partitions).also { it.createSchema() }
    }

    override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog =
        PostgresEventLog(losingFirstAnswer(PostgresFixture.dataSource, lost), context, partitions)
            .also { it.createSchema() }

    override fun disconnectingWrite(context: String, partitions: Int, disconnected: () -> Unit): EventLog =
        PostgresEventLog(disconnectingFirstWrite(PostgresFixture.dataSource, disconnected), context, partitions)
            .also { it.createSchema() }

    override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean =
        deletePostgresEntry(PostgresFixture.dataSource, entry)

    private fun <T : Any> proxy(type: Class<T>, delegate: T, intercept: (String, Array<out Any?>) -> Any?): T = type.cast(
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            val arguments = args.orEmpty()
            intercept(method.name, arguments) ?: try {
                method.invoke(delegate, *arguments)
            } catch (thrown: InvocationTargetException) {
                throw thrown.targetException
            }
        },
    )

    /** A `\u0000` in a payload string: PostgreSQL's `jsonb` does not take it (finding A2-7). */
    override fun refused(stream: EventStreamRecord): EventStreamRecord =
        stream.withEvents(listOf(EventRecord.of("x.aggregate.Named", 1, """{"name":"a\u0000b"}""")))

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a commit of this log costs its idle tail one read`(): Unit = runBlocking {
        // B.D diagnostics: the poll a commit wakes finds the entry and keeps the backoff, without a run of short polls.
        // What makes the count certain (#7709): the tail waits on a clock the test holds, so only a commit or the test
        // ends a wait and no idle poll falls among the commits, however slow the runner; and its last idle read is held
        // once its query has answered, so the first commit comes after every read so far has queried. A read that took
        // its mark before a commit and queried after it would find the entry unwoken, and rightly bring the tail back
        // to its poll interval.
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clock = TestCoroutineScheduler()
        // The clock's time as each read of the tail queries: when the wait before it ended.
        val queriedAt = CopyOnWriteArrayList<Long>()
        val counted = CountedDataSource(
            holdingTailRead(PostgresFixture.dataSource, IDLE_POLLS + 1, held, release) {
                queriedAt += clock.currentTime
            },
        )
        val context = PostgresFixture.newContext()
        val log = PostgresEventLog(
            counted.dataSource,
            context,
            1,
            options = PostgresEventLogOptions(pollInterval = 1.milliseconds, maxPollInterval = 1.hours),
        ).also { it.createSchema() }
        val type = AggregateType(context, "order")
        log.append(stream("a", 1, aggregate = type))
        fun reads(mark: Int) = counted.since(mark).count { it.contains(TAIL_READ) }
        val received = Channel<LogEntry>(Channel.UNLIMITED)
        val tail = launch(UnconfinedTestDispatcher(clock)) { log.tail(0).collect { received.send(it) } }
        try {
            withTimeout(tailTimeout) { received.receive() }
            // Twelve empty polls, each fired by the clock, back the tail off to seconds between polls; the twelfth is
            // held once its query has answered.
            withTimeout(tailTimeout) {
                while (held.count > 0) {
                    clock.advanceUntilIdle()
                    delay(1)
                }
            }
            val mark = counted.begin()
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

    @Test
    fun `readKeyChanges uses the partial key_changes_ix index without scanning streams without key changes`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext("key_changes_ix")
            val log = PostgresEventLog(PostgresFixture.dataSource, context, 1).also { it.createSchema() }
            val order = AggregateType(context, "order")
            val ref = order.ref("tenant", "o-1")
            val key = ReservationKey("order.no", ReservationScope(order, "tenant", "order.no").digestOf("d-1"))
            val reserved = KeyChanges.of(reserved = listOf(key), hold = "h-1")
            val released = KeyChanges.of(released = listOf(key))
            log.append(stream("o-1", 1, aggregate = order).copyWith(keyChanges = reserved))
            for (v in 2..200) {
                log.append(stream("o-1", v, aggregate = order))
            }
            log.append(stream("o-1", 201, aggregate = order).copyWith(keyChanges = released))
            log.readKeyChanges(ref, 2).map { it.text }.assert().containsExactly(released.text)

            val table = PostgresEventLogTables(context).aggregate("order")
            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use { it.execute("ANALYZE ${table.log}") }
                val plan = connection.prepareStatement("EXPLAIN (COSTS OFF) ${table.keyChanges}").use { query ->
                    query.setString(1, "tenant")
                    query.setString(2, "o-1")
                    query.setInt(3, 2)
                    query.executeQuery().use { rows ->
                        buildList {
                            while (rows.next()) add(rows.getString(1))
                        }.joinToString("\n")
                    }
                }
                plan.assert().describedAs(plan).contains(table.keyChangesIndex)
            }
        }

    /**
     * [target], calling [queried] as each read of a tail queries, and whose [nth] read, once its query has answered,
     * counts [held] down and waits for [release]: what is committed meanwhile, that read cannot find.
     */
    private fun holdingTailRead(
        target: DataSource,
        nth: Int,
        held: CountDownLatch,
        release: CountDownLatch,
        queried: () -> Unit,
    ): DataSource {
        val reads = AtomicInteger()
        return proxy(DataSource::class.java, target) { name, _ ->
            if (name != "getConnection") return@proxy null
            val connection = target.connection
            proxy(Connection::class.java, connection) { method, arguments ->
                val sql = arguments.firstOrNull() as? String
                if (method != "prepareStatement" || sql?.contains(TAIL_READ) != true) return@proxy null
                val statement = connection.prepareStatement(sql)
                proxy(PreparedStatement::class.java, statement) { call, _ ->
                    if (call != "executeQuery") return@proxy null
                    queried()
                    if (reads.incrementAndGet() != nth) return@proxy null
                    statement.executeQuery().also {
                        held.countDown()
                        release.await()
                    }
                }
            }
        }
    }

    private companion object {
        const val IDLE_POLLS = 12
        const val COMMITS = 5

        /** The wait [IDLE_POLLS] empty polls back a tail off to from a poll interval of 1 ms, each doubling it. */
        val BACKED_OFF = (1 shl IDLE_POLLS).milliseconds

        /** A tail's read: its statement, and no other here, names the partition's head. */
        const val TAIL_READ = "AS head"

        /** A group's statement ([PostgresEventLogTables.appendGroup]). */
        const val GROUP_STATEMENT = "WITH input"
        const val CONNECTION_FAILURE = "08006"
    }
}
