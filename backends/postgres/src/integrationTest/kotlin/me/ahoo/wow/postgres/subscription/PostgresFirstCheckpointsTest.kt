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

package me.ahoo.wow.postgres.subscription

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.postgres.CountedDataSource
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** First checkpoints on PostgreSQL ([PostgresCheckpointStore.begin], #10764): one statement, all or none of it. */
class PostgresFirstCheckpointsTest {
    private val counted = CountedDataSource(PostgresFixture.dataSource)
    private val store = PostgresCheckpointStore(counted.dataSource).also { it.createSchema() }
    private val group = CheckpointGroup.of(LeaseGroup.of("svc", "first-${System.nanoTime()}"))
    private val asked = listOf(Checkpoint.of("s", 1, 0), Checkpoint.of("s", 2, 0))

    /** The statements [block] prepared: each `INSERT` and each read, by its first word after the batch. */
    private suspend fun <T> statementsOf(block: suspend () -> T): Pair<T, List<String>> {
        val mark = counted.begin()
        val answered = block()
        return answered to counted.since(mark).map {
            when (it) {
                PostgresCheckpointStore.BEGIN -> "BEGIN"
                PostgresCheckpointStore.STANDING -> "STANDING"
                else -> it
            }
        }
    }

    @Test
    fun `first checkpoints are one autocommitted statement, whether they are new, stand already, or both`(): Unit =
        runBlocking {
            val commits = counted.commits
            statementsOf { store.begin(group, asked) }.let { (answered, statements) ->
                answered.assert().containsExactlyInAnyOrderElementsOf(asked)
                statements.assert().containsExactly("BEGIN")
            }
            store.saveAll(group, listOf(Checkpoint.of("s", 1, 7, leaderEpoch = 2)))
            val both = asked + Checkpoint.of("s", 3, 4)
            statementsOf { store.begin(group, both) }.let { (answered, statements) ->
                answered.assert().containsExactlyInAnyOrder(
                    Checkpoint.of("s", 1, 7, 2),
                    Checkpoint.of("s", 2, 0),
                    Checkpoint.of("s", 3, 4),
                )
                statements.assert().containsExactly("BEGIN")
            }
            // The one commit is the save's: a begin makes none of its own.
            counted.commits.assert().isEqualTo(commits + 1)
        }

    @Test
    fun `a first checkpoint another transaction commits while this one waits is the one answered, by a second read`():
        Unit = runBlocking {
        // The other one inserts k = 1 at 3 and holds its transaction open. What makes the outcome certain: this one is
        // seen waiting on that insert before it commits, so its snapshot is older than the row: the statement neither
        // inserts nor sees it, and answers k = 2 alone.
        PostgresFixture.dataSource.connection.use { other ->
            other.autoCommit = false
            other.createStatement().use {
                it.executeUpdate(
                    "INSERT INTO ${PostgresCheckpointStore.TABLE} VALUES " +
                        "('${group.group.service}', '${group.group.name}', '${group.incarnation}', 's', 1, 3, 5)",
                ).assert().isEqualTo(1)
            }
            val beginning = async(Dispatchers.IO) { statementsOf { store.begin(group, asked) } }
            withTimeout(10.seconds) { while (!insertWaiting()) delay(5) }
            other.commit()
            val (answered, statements) = beginning.await()
            answered.assert().containsExactlyInAnyOrder(Checkpoint.of("s", 1, 3, 5), Checkpoint.of("s", 2, 0))
            statements.assert().containsExactly("BEGIN", "STANDING")
        }
        store.list(group).assert().containsExactlyInAnyOrder(Checkpoint.of("s", 1, 3, 5), Checkpoint.of("s", 2, 0))
    }

    /** Whether a checkpoint insert waits on another transaction's row now. */
    private fun insertWaiting(): Boolean = PostgresFixture.dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND wait_event = 'transactionid' " +
                "AND query LIKE '%INSERT INTO ${PostgresCheckpointStore.TABLE}%'",
        ).use { query -> query.executeQuery().use { rows -> rows.next() && rows.getInt(1) > 0 } }
    }

    @Test
    fun `a checkpoint that stands is not written, locked or waited for`(): Unit = runBlocking {
        store.saveAll(group, listOf(Checkpoint.of("s", 1, 7), Checkpoint.of("s", 2, 8)))
        val before = versions()
        store.begin(group, listOf(Checkpoint.of("s", 1, 9, leaderEpoch = 4), Checkpoint.of("s", 2, 0)))
            .assert().containsExactlyInAnyOrder(Checkpoint.of("s", 1, 7), Checkpoint.of("s", 2, 8))
        versions().assert().isEqualTo(before)

        // A save of another transaction holds the first row's lock: the answer is what was committed, at once.
        PostgresFixture.dataSource.connection.use { other ->
            other.autoCommit = false
            other.createStatement().use {
                it.executeUpdate(
                    "UPDATE ${PostgresCheckpointStore.TABLE} SET position = 20 " +
                        "WHERE lease_group = '${group.group.name}' AND partition = 1",
                ).assert().isEqualTo(1)
            }
            withTimeout(10.seconds) { store.begin(group, asked) }
                .assert().containsExactlyInAnyOrder(Checkpoint.of("s", 1, 7), Checkpoint.of("s", 2, 8))
            other.rollback()
        }
    }

    /** Each row's version: where it lies, and the transactions that wrote it and that locked or replaced it. */
    private fun versions(): List<String> = PostgresFixture.dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT partition || ' ' || ctid || ' ' || xmin || ' ' || xmax FROM ${PostgresCheckpointStore.TABLE} " +
                "WHERE lease_group = ? ORDER BY partition",
        ).use { query ->
            query.setString(1, group.group.name)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    @Test
    fun `first checkpoints of which the server refuses one are none of them stored`(): Unit = runBlocking {
        PostgresFixture.isolated("first").use { dataSource ->
            val isolated = PostgresCheckpointStore(dataSource).also { it.createSchema() }
            dataSource.connection.use { connection ->
                connection.createStatement().use {
                    it.execute(
                        "ALTER TABLE ${PostgresCheckpointStore.TABLE} ADD CONSTRAINT refusing CHECK (partition <> 2)",
                    )
                }
            }
            // In key order the refused one is the last: the others are inserted by then.
            assertThrownBy<Exception> { runBlocking { isolated.begin(group, asked) } }
                .hasStackTraceContaining("refusing")
            isolated.list(group).assert().isEmpty()

            isolated.begin(group, asked.take(1)).assert().containsExactlyElementsOf(asked.take(1))
        }
    }

    @Test
    fun `concurrent first checkpoints and batch saves on overlapping keys never deadlock`(): Unit = runBlocking {
        val keys = (0 until 16).map { Checkpoint.of("sub-$it", it % 4, 0L) }
        coroutineScope {
            val begins = (1..8).map { round ->
                async(Dispatchers.IO) {
                    val batch = if (round % 2 == 0) keys else keys.reversed()
                    store.begin(group, batch)
                }
            }
            val saves = (1L..16L).map { position ->
                async(Dispatchers.IO) {
                    val batch = keys.map { Checkpoint.of(it.subscription, it.partition, position) }
                    store.saveAll(group, if (position % 2 == 0L) batch else batch.reversed())
                }
            }
            (begins + saves).awaitAll()
        }
        keys.forEach { key ->
            store.loadCheckpoint(group, key.subscription, key.partition)?.position.assert().isEqualTo(16L)
        }
    }
}
