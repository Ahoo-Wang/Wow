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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.CountedDataSource
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.tck.subscription.CheckpointStoreSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.sql.Connection
import java.sql.PreparedStatement
import kotlin.time.Duration.Companion.seconds

class PostgresCheckpointStoreTest : CheckpointStoreSpec() {
    override fun createStore(): CheckpointStore = store

    @Test
    fun `creating the schema twice is harmless`() {
        PostgresCheckpointStore(PostgresFixture.dataSource).createSchema()
        store.assert().isNotNull()
    }

    @Test
    fun `the checkpoint and lease tables record their format`() {
        // Finding A2-13: a layout change went unnoticed until a statement failed on a missing column.
        store.assert().isNotNull()
        PostgresLeaseStore(PostgresFixture.dataSource).createSchema()
        PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT structure, version FROM wow_format WHERE structure IN " +
                    "('wow_checkpoint', 'wow_lease', 'wow_lease_member') ORDER BY structure",
            ).use { query ->
                query.executeQuery().use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1) to rows.getInt(2)) }
                }
            }
        }.assert().containsExactly(
            "wow_checkpoint" to 1,
            "wow_lease" to 1,
            "wow_lease_member" to 1,
        )
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a database that still has the table of topic incarnations and its format record starts and runs as one without`(
        ddl: Ddl
    ): Unit =
        PostgresFixture.isolated("dropped_incarnations").use { pool ->
            // #10978: earlier versions created wow_topic_incarnation; it stays where it is, and nothing reads it.
            PostgresCheckpointStore(pool).createSchema()
            pool.connection.use { connection ->
                connection.createStatement().use {
                    it.execute(DROPPED_INCARNATIONS)
                    it.execute("INSERT INTO wow_format (structure, version) VALUES ('wow_topic_incarnation', 1)")
                    it.execute("INSERT INTO wow_topic_incarnation VALUES ('svc', 'topic:t', 'i-0', 1)")
                }
            }

            repeat(2) { start ->
                val opened = PostgresStore(StoreConfig("main", PostgresStoreProvider.TYPE, ddl = ddl), pool)
                val checkpoints = opened.checkpoints
                opened.createSchemas()
                val group = CheckpointGroup.of(LeaseGroup.of("svc", "topic:t"), "i-1")
                runBlocking {
                    checkpoints.begin(group, listOf(Checkpoint.of("saga", start, 0)))
                    checkpoints.saveAll(group, listOf(Checkpoint.of("saga", start, 7)))
                    checkpoints.loadCheckpoint(group, "saga", start).assert().isEqualTo(Checkpoint.of("saga", start, 7))
                    // The incarnation recorded there alone is none the group has read: only checkpoints tell.
                    checkpoints.listByIncarnation(group.group).keys.assert().containsExactly("i-1")
                }
            }
            pool.connection.use { connection ->
                connection.prepareStatement(
                    "SELECT i.incarnation, i.recorded_at, f.version FROM wow_topic_incarnation AS i, wow_format AS f " +
                        "WHERE f.structure = 'wow_topic_incarnation'",
                ).use { query ->
                    query.executeQuery().use { rows ->
                        generateSequence { if (rows.next()) rows else null }
                            .map { Triple(it.getString(1), it.getLong(2), it.getInt(3)) }.toList()
                    }
                }
            }.assert().containsExactly(Triple("i-0", 1L, 1))
        }

    @Test
    fun `a batch of checkpoints is one transaction and one commit`(): Unit = runBlocking {
        // B.O-5: in autocommit, each upsert of the JDBC batch was a transaction, and a WAL flush, of its own.
        val counted = CountedDataSource(PostgresFixture.dataSource)
        val batched = PostgresCheckpointStore(counted.dataSource)
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "batch-${System.nanoTime()}"))
        val mark = counted.begin()
        val commits = counted.commits
        // Every row is new: the insert adds them all, the update moves none.
        batched.saveAll(group, (0 until 8).map { Checkpoint.of("snapshot", it, 10L + it) })
        counted.since(mark).map { it.substringAfterLast("; ").substringBefore(' ') }
            .assert().containsExactly("INSERT", "UPDATE")
        (counted.commits - commits).assert().isEqualTo(1)
        (0 until 8).map { batched.loadCheckpoint(group, "snapshot", it)?.position }
            .assert().isEqualTo((0 until 8).map { 10L + it })
        // A batch moves positions forward only, in one commit again.
        batched.saveAll(group, listOf(Checkpoint.of("snapshot", 0, 99), Checkpoint.of("snapshot", 1, 5)))
        (counted.commits - commits).assert().isEqualTo(2)
        batched.loadCheckpoint(group, "snapshot", 0)?.position.assert().isEqualTo(99L)
        batched.loadCheckpoint(group, "snapshot", 1)?.position.assert().isEqualTo(11L)
    }

    @Test
    fun `a batch of rows that exist and move is an insert that adds none and one plain update`(): Unit = runBlocking {
        // The common save: every row there and behind. No ON CONFLICT DO UPDATE, whose row lock is never taken.
        val counted = CountedDataSource(PostgresFixture.dataSource)
        val batched = PostgresCheckpointStore(counted.dataSource)
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "move-${System.nanoTime()}"))
        batched.saveAll(group, (0 until 64).map { Checkpoint.of("saga", it, 1) })
        val mark = counted.begin()
        batched.saveAll(group, (0 until 64).map { Checkpoint.of("saga", it, 2) })
        counted.since(mark).map { it.substringAfterLast("; ").substringBefore(' ') }
            .assert().containsExactly("INSERT", "UPDATE")
        (0 until 64).map { batched.loadCheckpoint(group, "saga", it)?.position }.assert().allMatch { it == 2L }
    }

    @Test
    fun `a row the guard refuses stays, one that is absent is inserted, one behind moves, in one save`(): Unit =
        runBlocking {
            // The insert adds the absent and leaves the others; the update moves the row behind and leaves the refused.
            val counted = CountedDataSource(PostgresFixture.dataSource)
            val batched = PostgresCheckpointStore(counted.dataSource)
            val group = CheckpointGroup.of(LeaseGroup.of("svc", "mixed-${System.nanoTime()}"))
            batched.saveAll(group, listOf(Checkpoint.of("s", 0, 5), Checkpoint.of("s", 1, 5)))
            val mark = counted.begin()
            batched.saveAll(
                group,
                listOf(Checkpoint.of("s", 0, 9), Checkpoint.of("s", 1, 3), Checkpoint.of("s", 2, 4)),
            )
            counted.since(mark).map { it.substringAfterLast("; ").substringBefore(' ') }
                .assert().containsExactly("INSERT", "UPDATE")
            batched.loadCheckpoint(group, "s", 0)?.position.assert().isEqualTo(9L)
            batched.loadCheckpoint(group, "s", 1)?.position.assert().isEqualTo(5L)
            batched.loadCheckpoint(group, "s", 2)?.position.assert().isEqualTo(4L)
        }

    @Test
    fun `a batch that names a key twice keeps its furthest position`(): Unit = runBlocking {
        // One statement may touch a row once: the batch keeps one row per key, the furthest.
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "twice-${System.nanoTime()}"))
        store.saveAll(group, listOf(Checkpoint.of("s", 0, 7), Checkpoint.of("s", 0, 9), Checkpoint.of("s", 0, 8)))
        store.loadCheckpoint(group, "s", 0)?.position.assert().isEqualTo(9L)
    }

    @Test
    fun `a batch of any size is the same two statements and one commit`(): Unit = runBlocking {
        val counted = CountedDataSource(PostgresFixture.dataSource)
        val batched = PostgresCheckpointStore(counted.dataSource)
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "large-${System.nanoTime()}"))
        val rows = 2_005
        val mark = counted.begin()
        val commits = counted.commits
        batched.saveAll(group, (0 until rows).map { Checkpoint.of("large", it, it.toLong()) })
        // Arrays, not a row's parameters each: one insert and one update, whatever the rows.
        counted.since(mark).size.assert().isEqualTo(2)
        (counted.commits - commits).assert().isEqualTo(1)
        listOf(0, 1_000, rows - 1).forEach {
            batched.loadCheckpoint(group, "large", it)?.position.assert().isEqualTo(it.toLong())
        }
    }

    @Test
    fun `concurrent batches in opposite orders, each ahead on its own half, leave the highest`(): Unit = runBlocking {
        // The rows go in key order whatever order the caller gives them. What makes this outcome certain: each batch
        // is ahead on its own half only, at the stored position on the other, so each update locks rows the other
        // leaves alone, and neither can wait on the other, whatever order its plan locks in.
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "order-${System.nanoTime()}"))
        val keys = (0 until KEYS)
        repeat(ROUNDS) { round ->
            val high = round * 2L + 2
            fun position(mine: Boolean) = if (mine) high else high - 2
            val forward = keys.map { Checkpoint.of("order", it, position(it < KEYS / 2)) }
            val backward = keys.reversed().map { Checkpoint.of("order", it, position(it >= KEYS / 2)) }
            listOf(forward, backward).map { batch ->
                async(Dispatchers.IO) { store.saveAll(group, batch) }
            }.awaitAll()
        }
        keys.map { store.loadCheckpoint(group, "order", it)?.position }.assert().allMatch { it == ROUNDS * 2L }
    }

    @Test
    fun `two saves each ahead on the row the other is behind on never wait on each other`(): Unit = runBlocking {
        // The cycle an update followed by an upsert met: stored k1 = 5, k2 = 5; A saves {k1: 9, k2: 3},
        // B {k1: 3, k2: 9}.
        // What makes this outcome certain: the statements run here, on two connections, in the order that crossed
        // before, each in turn. Each completes at once: the insert takes no lock on a row that exists, and the update
        // locks only the row it moves, never the one the guard refuses, so neither waits for the other (a wait would
        // fail on the lock timeout instead).
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "crossed-${System.nanoTime()}"))
        store.saveAll(group, listOf(Checkpoint.of("s", 1, 5), Checkpoint.of("s", 2, 5)))
        val a = listOf(Checkpoint.of("s", 1, 9), Checkpoint.of("s", 2, 3))
        val b = listOf(Checkpoint.of("s", 1, 3), Checkpoint.of("s", 2, 9))
        PostgresFixture.dataSource.connection.use { first ->
            PostgresFixture.dataSource.connection.use { second ->
                listOf(first, second).forEach { connection ->
                    connection.autoCommit = false
                    connection.createStatement().use { it.execute("SET LOCAL lock_timeout = '2s'") }
                }
                run(first, PostgresCheckpointStore.ADD, group, a)
                run(second, PostgresCheckpointStore.ADD, group, b)
                run(first, PostgresCheckpointStore.MOVE, group, a)
                run(second, PostgresCheckpointStore.MOVE, group, b)
                first.commit()
                second.commit()
            }
        }
        store.loadCheckpoint(group, "s", 1)?.position.assert().isEqualTo(9L)
        store.loadCheckpoint(group, "s", 2)?.position.assert().isEqualTo(9L)
    }

    @Test
    fun `a row another save inserts while this one runs is moved if this one is ahead`(): Unit = runBlocking {
        // B inserts k at 3 and holds its transaction open; A saves k at 9. What makes the outcome certain: A is seen
        // waiting on B's insert (a transaction lock, in pg_stat_activity) before B commits, so A's insert meets B's row
        // as a conflict and leaves it, and A's update, after it, finds it and moves it to 9. An update before the
        // insert would have found no row, and the insert left B's 3.
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "raced-${System.nanoTime()}"))
        PostgresFixture.dataSource.connection.use { other ->
            other.autoCommit = false
            run(other, PostgresCheckpointStore.ADD, group, listOf(Checkpoint.of("s", 1, 3)))
            val saving = async(Dispatchers.IO) { store.saveAll(group, listOf(Checkpoint.of("s", 1, 9))) }
            withTimeout(10.seconds) { while (!insertWaiting()) delay(5) }
            other.commit()
            saving.await()
        }
        store.loadCheckpoint(group, "s", 1)?.position.assert().isEqualTo(9L)
    }

    /** Whether a checkpoint insert waits on another transaction's row now. */
    private fun insertWaiting(): Boolean = PostgresFixture.dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND wait_event = 'transactionid' " +
                "AND query LIKE '%INSERT INTO ${PostgresCheckpointStore.TABLE}%'",
        ).use { query -> query.executeQuery().use { rows -> rows.next() && rows.getInt(1) > 0 } }
    }

    @Test
    fun `concurrent saves each ahead on every other key all commit and leave the highest`(): Unit = runBlocking {
        // At the store's own pace, over 64 keys. What makes this outcome certain: each save is ahead on its own keys
        // only, at the stored position on the other's, so its update locks rows the other's leaves alone; the inserts
        // of the first round lock new keys in key order. Neither can wait on the other in a cycle, whatever order the
        // plans of the two pooled connections lock in. Saves moving the same rows are the next test's.
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "crossed-pace-${System.nanoTime()}"))
        repeat(ROUNDS) { round ->
            val high = round * 2L + 2
            val even = (0 until KEYS).map { Checkpoint.of("x", it, if (it % 2 == 0) high else high - 2) }
            val odd = (0 until KEYS).map { Checkpoint.of("x", it, if (it % 2 == 1) high else high - 2) }
            listOf(even, odd).map { batch -> async(Dispatchers.IO) { store.saveAll(group, batch) } }.awaitAll()
        }
        (0 until KEYS).map { store.loadCheckpoint(group, "x", it)?.position }.assert().allMatch { it == ROUNDS * 2L }
    }

    private fun run(connection: Connection, sql: String, group: CheckpointGroup, rows: List<Checkpoint>) =
        connection.prepareStatement(sql).use { statement ->
            bind(connection, statement, group, rows)
            statement.executeUpdate()
        }

    private fun bind(
        connection: Connection,
        statement: PreparedStatement,
        group: CheckpointGroup,
        rows: List<Checkpoint>,
    ) {
        statement.setArray(1, connection.createArrayOf("text", rows.map { it.subscription }.toTypedArray()))
        statement.setArray(2, connection.createArrayOf("integer", rows.map { it.partition }.toTypedArray()))
        statement.setArray(3, connection.createArrayOf("bigint", rows.map { it.position }.toTypedArray()))
        statement.setArray(4, connection.createArrayOf("integer", rows.map { it.leaderEpoch }.toTypedArray()))
        PostgresCheckpointStore.bind(statement, 5, group)
    }

    @Test
    fun `a subscription's checkpoints are one read of the key's prefix, not of the group's other subscriptions`():
        Unit = runBlocking {
        // A count's validator on a group of 20 subscriptions and 64 partitions: one subscription's 64 rows, of 1,280.
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "prefix-${System.nanoTime()}"))
        store.saveAll(group, (0 until 20).flatMap { s -> (0 until 64).map { Checkpoint.of("s$s", it, 1) } })
        store.list(group, "s7").size.assert().isEqualTo(64)

        // The index's node: the key's two leading columns are its condition, and it finds the subscription's rows alone.
        val ofOne = plan(PostgresCheckpointStore.LIST_OF, *columnsOf(group), "s7")
        val scan = ofOne.findParents("Index Name").single()
        scan.get("Index Name").asString().assert().isEqualTo("wow_checkpoint__pkey")
        scan.get("Index Cond").asString().assert().contains("service").contains("lease_group")
            .contains("incarnation").contains("subscription =")
        scan.get("Actual Rows").asInt().assert().isEqualTo(64)
        ofOne.findValues("Rows Removed by Filter").plus(ofOne.findValues("Rows Removed by Index Recheck"))
            .map { it.asInt() }.assert().allMatch { it == 0 }
        // What a count read before: the whole group's rows.
        val ofGroup = plan(PostgresCheckpointStore.LIST, *columnsOf(group))
        ofGroup.findParents("Index Name").single().get("Actual Rows").asInt().assert().isEqualTo(1_280)
    }

    @Test
    fun `the checkpoints of a lease group by incarnation are one read of the key's prefix, not of other groups'`():
        Unit = runBlocking {
        val counted = CountedDataSource(PostgresFixture.dataSource)
        val base = LeaseGroup.of("svc", "incarnations-${System.nanoTime()}")
        listOf("", "i-1", "i-2").forEach { incarnation ->
            store.saveAll(CheckpointGroup.of(base, incarnation), (0 until 8).map { Checkpoint.of("s", it, 1) })
        }
        store.saveAll(
            CheckpointGroup.of(LeaseGroup.of("svc", base.name + "-other"), "i-1"),
            listOf(Checkpoint.of("s", 0, 1)),
        )
        val mark = counted.begin()
        PostgresCheckpointStore(counted.dataSource).listByIncarnation(base)
            .mapValues { (_, kept) -> kept.size }.assert().isEqualTo(mapOf("" to 8, "i-1" to 8, "i-2" to 8))
        counted.since(mark).size.assert().isEqualTo(1)

        val plan = plan(PostgresCheckpointStore.LIST_BY_INCARNATION, base.service, base.name)
        val scan = plan.findParents("Index Name").single()
        scan.get("Index Name").asString().assert().isEqualTo("wow_checkpoint__pkey")
        scan.get("Index Cond").asString().assert().contains("service =").contains("lease_group =")
        scan.get("Actual Rows").asInt().assert().isEqualTo(24)
        plan.findValues("Rows Removed by Filter").plus(plan.findValues("Rows Removed by Index Recheck"))
            .map { it.asInt() }.assert().allMatch { it == 0 }
    }

    /** [group]'s three columns, in key order, as a statement's parameters. */
    private fun columnsOf(group: CheckpointGroup): Array<String> =
        arrayOf(group.group.service, group.group.name, group.incarnation)

    /** The executed plan of [sql] with [parameters]; the tables are small, so a sequential scan is set aside. */
    private fun plan(sql: String, vararg parameters: String) = PostgresFixture.dataSource.connection.use { connection ->
        connection.createStatement().use { it.execute("SET enable_seqscan = off") }
        try {
            connection.prepareStatement("EXPLAIN (ANALYZE, FORMAT JSON) $sql").use { query ->
                parameters.forEachIndexed { index, value -> query.setString(index + 1, value) }
                query.executeQuery().use { rows ->
                    rows.next()
                    WowJson.mapper.readTree(rows.getString(1))
                }
            }
        } finally {
            connection.createStatement().use { it.execute("RESET enable_seqscan") }
        }
    }

    private companion object {
        val store by lazy { PostgresCheckpointStore(PostgresFixture.dataSource).also { it.createSchema() } }

        /** The table earlier versions of Wow created, by their own statement. */
        val DROPPED_INCARNATIONS = """
            CREATE TABLE IF NOT EXISTS wow_topic_incarnation (
                service text COLLATE "C" NOT NULL,
                lease_group text COLLATE "C" NOT NULL,
                incarnation text COLLATE "C" NOT NULL,
                recorded_at bigint NOT NULL,
                CONSTRAINT "wow_topic_incarnation__pkey" PRIMARY KEY (service, lease_group, incarnation)
            )
        """.trimIndent()
        const val KEYS = 64
        const val ROUNDS = 40
    }
}
