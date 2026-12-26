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

package me.ahoo.wow.postgres.snapshot

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.CountedDataSource
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.PostgresIdentifiers
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.CoveredSnapshots
import me.ahoo.wow.spi.store.StoreCallMarks
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.tck.snapshot.SnapshotStoreSpec
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

class PostgresSnapshotStoreTest : SnapshotStoreSpec() {
    override fun createStore(context: String): SnapshotStore = PostgresFixture.snapshotStore(context)

    override suspend fun removeTable(aggregate: AggregateType): Boolean {
        val table = PostgresSnapshotTables(aggregate.context, aggregate.name).snapshot
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("DROP TABLE $table") }
        }
        return true
    }

    override suspend fun writeRecordField(aggregate: AggregateType, field: String, value: String): Boolean {
        val tables = PostgresSnapshotTables.TABLES
        PostgresFixture.dataSource.connection.use { connection ->
            // A column a later version adds within the format, as it adds every one (PostgresKeys).
            connection.createStatement().use { it.execute("ALTER TABLE $tables ADD COLUMN IF NOT EXISTS $field text") }
            connection.prepareStatement("UPDATE $tables SET $field = ? WHERE structure = ?").use { update ->
                update.setString(1, value)
                update.setString(2, PostgresSnapshotTables(aggregate.context, aggregate.name).base)
                return update.executeUpdate() == 1
            }
        }
    }

    override suspend fun recordField(aggregate: AggregateType, field: String): String? =
        PostgresFixture.dataSource.connection.use { connection ->
            // The row as JSON: a column no version has added yet reads as absent.
            val query = "SELECT to_jsonb(recorded) ->> ? FROM ${PostgresSnapshotTables.TABLES} recorded WHERE structure = ?"
            connection.prepareStatement(query).use {
                it.setString(1, field)
                it.setString(2, PostgresSnapshotTables(aggregate.context, aggregate.name).base)
                it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
            }
        }

    override fun createGatedStore(context: String, beforeRecordWrite: () -> Unit): SnapshotStore =
        PostgresSnapshotStore(gated(PostgresFixture.dataSource, beforeRecordWrite), context).also { it.createSchema() }

    override suspend fun refusedTypeStore(context: String, made: String): SnapshotStore {
        PostgresFixture.snapshotStore(context).createTable(made)
        return PostgresSnapshotStore(PostgresFixture.dataSource, context, ddl = Ddl.VALIDATE)
    }

    /**
     * [target], each statement that writes a table's record ([PostgresSnapshotTables.TABLES]) prepared once
     * [beforeRecordWrite] has returned, on the thread that prepares it, right before it runs.
     */
    private fun gated(target: DataSource, beforeRecordWrite: () -> Unit): DataSource {
        val writes = Regex("^(UPDATE|INSERT INTO) ${PostgresSnapshotTables.TABLES}\\b")
        fun <T : Any> proxy(type: Class<T>, delegate: T): T = type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                val sql = (args?.firstOrNull() as? String)?.trimStart()
                if (method.name == "prepareStatement" && sql != null && writes.containsMatchIn(sql)) {
                    beforeRecordWrite()
                }
                val result = try {
                    method.invoke(delegate, *(args.orEmpty()))
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
                if (method.name == "getConnection") proxy(Connection::class.java, result as Connection) else result
            },
        )
        return proxy(DataSource::class.java, target)
    }

    @Test
    fun `a table dropped under a running store should fail no write or load, the statement that misses it finding it`():
        Unit = runBlocking {
        val context = PostgresFixture.newContext()
        val type = AggregateType(context, "aggregate")
        val other = AggregateType(context, "other")
        fun of(aggregate: AggregateType, id: String, version: Int) =
            snapshot(id, version).copyWith(ref = aggregate.ref("tenant", id))
        listOf("save", "batch", "load", "rewrite", "stale", "pending").forEach { first ->
            val store = PostgresFixture.snapshotStore(context)
            listOf(type, other).forEach {
                store.prepare(it)
                if (store.table(it) == null) {
                    store.replace(it, null, SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
                }
            }
            val savedA = of(type, "a", 1).copyWith(epoch = 1)
            store.save(savedA).written.assert().isTrue()
            removeTable(type)
            // Whichever statement misses the table first finds it removed, and answers as of a removed table.
            when (first) {
                "save" -> store.save(of(type, "a", 2).copyWith(epoch = 1)).written.assert().isFalse()
                "batch" -> store.saveAll(listOf(of(type, "a", 2), of(other, first, 1))).map { it.written }
                    .assert().containsExactly(false, true)
                "load" -> store.load(type.ref("tenant", "a")).assert().isNull()
                "rewrite" -> store.rewrite(of(type, "a", 2).copyWith(epoch = 1), savedA.tag).assert().isFalse()
                "stale" -> store.markStale(type.ref("tenant", "a")).assert().isFalse()
                else -> store.pending(type, 2, limit = 10).assert().isEmpty()
            }
            checkNotNull(store.table(type)).removed.assert().isTrue()
            checkNotNull(store.table(other)).removed.assert().isFalse()
            store.save(of(type, "a", 3).copyWith(epoch = 1)).written.assert().isFalse()
            // The next case starts from a table recorded and there: the record and what is left of it go.
            PostgresFixture.dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "DELETE FROM ${PostgresSnapshotTables.TABLES} WHERE structure = ?"
                ).use {
                    it.setString(1, PostgresSnapshotTables(context, type.name).base)
                    it.executeUpdate().assert().isEqualTo(1)
                }
            }
        }
    }

    @Test
    fun `a table missing with no record should fail its write as before, removed by nothing the store knows`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext()
            val type = AggregateType(context, "aggregate")
            val store = PostgresFixture.snapshotStore(context)
            store.createTable(type.name)
            removeTable(type)
            val failure = runCatching { store.save(snapshot("a", 1).copyWith(ref = type.ref("tenant", "a"))) }
                .exceptionOrNull()
            generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
                .assert().isEqualTo("42P01")
            store.table(type).assert().isNull()
        }

    @Test
    fun `a clocked save should mark each instant only the store sees, in order, its driver reporting nothing`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext()
            val type = AggregateType(context, "aggregate")
            val marks = StoreCallMarks()
            withContext(marks) {
                PostgresFixture.snapshotStore(context)
                    .saveAll(listOf("a", "b").map { snapshot(it, 1).copyWith(ref = type.ref("tenant", it)) })
            }.assert().containsOnly(SnapshotSaveOutcome.Written)
            marks.marked.assert().isTrue()
            listOf(marks.taken, marks.entered, marks.onThread, marks.acquired, marks.sent, marks.read, marks.released)
                .zipWithNext().forEach { (earlier, later) -> later.assert().isGreaterThanOrEqualTo(earlier) }
            marks.commands.assert().isZero()
        }

    /** A table's fill is stored by its wire name, as every stored enumeration is, and read by it. */
    @Test
    fun `a table's fill should be stored by its wire name`(): Unit = runBlocking {
        val context = PostgresFixture.newContext()
        val store = PostgresFixture.snapshotStore(context)
        val type = AggregateType(context, "aggregate")
        store.prepare(type)
        store.replace(type, null, SnapshotTable.of(1, fill = SnapshotFill.BACKFILL)).assert().isTrue()
        checkNotNull(store.table(type)).fill.assert().isEqualTo(SnapshotFill.BACKFILL)
        val stored = PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT fill FROM ${PostgresSnapshotTables.TABLES} WHERE structure = ?").use {
                it.setString(1, PostgresSnapshotTables(context, type.name).base)
                it.executeQuery().use { rows ->
                    rows.next().assert().isTrue()
                    rows.getString(1)
                }
            }
        }
        stored.assert().isEqualTo("backfill")
        checkNotNull(store.table(type)).fill.assert().isEqualTo(SnapshotFill.BACKFILL)
        // One this version does not know, its old spelling among them, is refused, naming it.
        val base = PostgresSnapshotTables(context, type.name).base
        execute("UPDATE ${PostgresSnapshotTables.TABLES} SET fill = 'BACKFILL' WHERE structure = '$base'")
        assertThrownBy<IllegalStateException> { runBlocking { store.table(type) } }.message().contains("BACKFILL")
    }

    @Test
    fun `creating the schema twice keeps the snapshots`(): Unit = runBlocking {
        val context = PostgresFixture.newContext()
        val saved = snapshot("a", 1).copyWith(ref = AggregateType(context, "aggregate").ref("tenant", "a"))
        PostgresFixture.snapshotStore(context).save(saved).written.assert().isTrue()
        PostgresFixture.snapshotStore(context).load(saved.ref)?.version.assert().isEqualTo(1)
    }

    @Test
    fun `snapshots recorded in another format version are refused`(): Unit = runBlocking {
        val context = PostgresFixture.newContext()
        PostgresFixture.snapshotStore(context).createTable("aggregate")
        PostgresFixture.bumpFormat(table(context, "aggregate"))
        assertThrownBy<IllegalStateException> { PostgresFixture.snapshotStore(context).createTable("aggregate") }
        val saved = snapshot("a", 1).copyWith(ref = AggregateType(context, "aggregate").ref("tenant", "a"))
        assertThrownBy<IllegalStateException> { runBlocking { PostgresFixture.snapshotStore(context).save(saved) } }
    }

    @Test
    fun `a snapshot table puts the columns every save changes last`() {
        val context = PostgresFixture.newContext()
        PostgresFixture.snapshotStore(context).createTable("aggregate")
        val columns = PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT column_name FROM information_schema.columns WHERE table_name = ? ORDER BY ordinal_position",
            ).use { query ->
                query.setString(1, table(context, "aggregate"))
                query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
        }
        columns.takeLast(CHANGED_BY_EVERY_SAVE).assert()
            .containsExactly("version", "last_event_time", "operator", "state")
    }

    private fun execute(sql: String) {
        PostgresFixture.dataSource.connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    @Test
    fun `a snapshot table without a format record is refused`() {
        val context = PostgresFixture.newContext()
        PostgresFixture.createUnrecorded(table(context, "aggregate"))
        assertThrownBy<IllegalStateException> { PostgresFixture.snapshotStore(context).createTable("aggregate") }
    }

    @Test
    fun `each aggregate type has a table of its own`(): Unit = runBlocking {
        val context = PostgresFixture.newContext()
        val store = PostgresFixture.snapshotStore(context)
        val order = snapshot("a", 1).copyWith(ref = AggregateType(context, "Order-Item").ref("tenant", "a"))
        val cart = snapshot("a", 2).copyWith(ref = AggregateType(context, "cart").ref("tenant", "a"))
        store.save(order).written.assert().isTrue()
        store.save(cart).written.assert().isTrue()
        store.load(order.ref)?.version.assert().isEqualTo(1)
        store.load(cart.ref)?.version.assert().isEqualTo(2)
        PostgresSnapshotTables(context, "Order-Item").base.assert().isEqualTo(table(context, "order_item"))
        PostgresSnapshotTables(
            "c".repeat(40),
            "a".repeat(40)
        ).base.length.assert().isEqualTo(PostgresIdentifiers.MAX_LENGTH)
    }

    @Test
    fun `a snapshot of another context is refused`(): Unit = runBlocking {
        val store = PostgresFixture.snapshotStore()
        val foreign = snapshot("a", 1).copyWith(ref = AggregateType("elsewhere", "aggregate").ref("tenant", "a"))
        assertThrownBy<IllegalArgumentException> { runBlocking { store.save(foreign) } }
        assertThrownBy<IllegalArgumentException> { runBlocking { store.load(foreign.ref) } }
    }

    @Test
    fun `a batch of one aggregate type is one statement, and refusals cost one more`(): Unit = runBlocking {
        val counted = CountedDataSource(PostgresFixture.dataSource)
        val context = PostgresFixture.newContext()
        val store = PostgresSnapshotStore(counted.dataSource, context)
        val order = AggregateType(context, "order")
        val cart = AggregateType(context, "cart")
        fun of(type: AggregateType, id: String, version: Int) = snapshot(
            id,
            version
        ).copyWith(ref = type.ref("tenant", id))
        store.save(of(order, "warm", 1)).written.assert().isTrue()
        store.save(of(cart, "warm", 1)).written.assert().isTrue()
        val batch = (1..BATCH).map { of(order, "o$it", 1) }
        val mark = counted.begin()
        store.saveAll(batch).forEach { it.assert().isEqualTo(SnapshotSaveOutcome.Written) }
        counted.since(mark).size.assert().isEqualTo(1)
        // Two aggregate types: one statement each.
        val twoTypes = counted.begin()
        store.saveAll((1..BATCH).flatMap { listOf(of(order, "o$it", 2), of(cart, "c$it", 1)) })
            .forEach { it.assert().isEqualTo(SnapshotSaveOutcome.Written) }
        counted.since(twoTypes).size.assert().isEqualTo(2)
        // B.O-5: a batch, of one type or of two, is one transaction: one commit, one WAL flush.
        val commits = counted.commits
        store.saveAll((1..BATCH).flatMap { listOf(of(order, "o$it", 3), of(cart, "c$it", 2)) })
            .forEach { it.assert().isEqualTo(SnapshotSaveOutcome.Written) }
        (counted.commits - commits).assert().isEqualTo(1)
        // Refused ones (a replay) add one statement, which marks those of a higher state revision stale.
        store.save(of(order, "newer", 3).copyWith(stateRevision = 2, epoch = 2)).written.assert().isTrue()
        val replay = counted.begin()
        val outcomes = store.saveAll(
            listOf(of(order, "o1", 1), of(order, "o2", 4), of(order, "newer", 4).copyWith(epoch = 1)),
        )
        outcomes.assert().containsExactly(
            SnapshotSaveOutcome.Refused,
            SnapshotSaveOutcome.Written,
            SnapshotSaveOutcome.RefusedPending,
        )
        counted.since(replay).size.assert().isEqualTo(2)
        store.pending(order, 2, limit = 10).map { it.ref }.assert().contains(order.ref("tenant", "newer"))
    }

    @Test
    fun `a batch should commit without waiting for its flush only where the node covered the store`(): Unit = runBlocking {
        val counted = CountedDataSource(PostgresFixture.dataSource)
        val context = PostgresFixture.newContext()
        val store = PostgresSnapshotStore(counted.dataSource, context)
        val type = AggregateType(context, "aggregate")
        fun batch(version: Int) = (1..3).map { snapshot("s$it", version).copyWith(ref = type.ref("tenant", "s$it")) }
        store.save(snapshot("warm", 1).copyWith(ref = type.ref("tenant", "warm"))).written.assert().isTrue()
        // Opened on its own, or for a context split over stores (its log or checkpoints elsewhere, its snapshots
        // routed): every batch waits for its flush.
        val uncovered = counted.begin()
        store.saveAll(batch(1)).forEach { it.assert().isEqualTo(SnapshotSaveOutcome.Written) }
        counted.since(uncovered).none { "synchronous_commit" in it }.assert().isTrue()
        store.covered = true
        val covered = counted.begin()
        store.saveAll(batch(2)).forEach { it.assert().isEqualTo(SnapshotSaveOutcome.Written) }
        counted.since(covered).single().assert()
            .startsWith("SET TRANSACTION ISOLATION LEVEL READ COMMITTED; SET LOCAL synchronous_commit = off; ")
    }

    @Test
    fun `the node's cover of a context should reach that context's snapshots alone, opened before or after`() {
        val store = PostgresStore(StoreConfig("covered", PostgresStoreProvider.TYPE), PostgresFixture.dataSource)
        val covering = checkNotNull(store.facet(CoveredSnapshots::class.java))
        val first = PostgresFixture.newContext()
        val opened = store.snapshots(first) as PostgresSnapshotStore
        covering.cover(first)
        opened.covered.assert().isTrue()
        (store.snapshots(PostgresFixture.newContext()) as PostgresSnapshotStore).covered.assert().isFalse()
        val later = PostgresFixture.newContext()
        covering.cover(later)
        (store.snapshots(later) as PostgresSnapshotStore).covered.assert().isTrue()
    }

    @Test
    fun `a batch larger than one statement takes is cut into statements`(): Unit = runBlocking {
        val counted = CountedDataSource(PostgresFixture.dataSource)
        val context = PostgresFixture.newContext()
        val store = PostgresSnapshotStore(counted.dataSource, context)
        val type = AggregateType(context, "aggregate")
        val rows = PostgresSnapshotTables.MAX_ROWS + 1
        val batch = (1..rows).map { snapshot("s$it", 1).copyWith(ref = type.ref("tenant", "s$it")) }
        store.createTable("aggregate")
        val mark = counted.begin()
        store.saveAll(batch).count { it.written }.assert().isEqualTo(rows)
        counted.since(mark).size.assert().isEqualTo(2)
        store.load(batch.last().ref)?.version.assert().isEqualTo(1)
    }

    @Test
    fun `a batch of another context is refused`(): Unit = runBlocking {
        val store = PostgresFixture.snapshotStore()
        val foreign = snapshot("a", 1).copyWith(ref = AggregateType("elsewhere", "aggregate").ref("tenant", "a"))
        assertThrownBy<IllegalArgumentException> { runBlocking { store.saveAll(listOf(foreign)) } }
    }

    private fun table(context: String, aggregate: String) = "wow_snapshot__" + context.replace('-', '_') + "__" + aggregate

    @Test
    fun `concurrent first loads make sure of the registry and the table once each, and each load is then one statement`():
        Unit = runBlocking {
        val counted = CountedDataSource(PostgresFixture.dataSource)
        val context = PostgresFixture.newContext()
        val store = PostgresSnapshotStore(counted.dataSource, context)
        val ref = AggregateType(context, "order").ref("tenant", "a")
        // Ensure the shared registry exists beforehand so counts are independent of test execution order.
        PostgresFixture.dataSource.connection.use { PostgresSnapshotTables(context, "order").registry(it, Ddl.AUTO) }
        val mark = counted.begin()
        coroutineScope { (1..FIRST_LOADS).map { async(Dispatchers.IO) { store.load(ref) } }.awaitAll() }
        // Registry is already current (no lock, #8519); only the new snapshot table takes the creation lock once.
        counted.since(mark).count { it.startsWith("SELECT pg_advisory_xact_lock") }.assert().isEqualTo(1)
        val again = counted.begin()
        repeat(FIRST_LOADS) { store.load(ref).assert().isNull() }
        counted.since(again).size.assert().isEqualTo(FIRST_LOADS)
        // A second fresh store seeing the now-current schema takes no creation lock at all (#8519).
        val fresh = PostgresSnapshotStore(counted.dataSource, context)
        val second = counted.begin()
        fresh.load(ref).assert().isNull()
        counted.since(second).count { it.startsWith("SELECT pg_advisory_xact_lock") }.assert().isEqualTo(0)
    }

    @Test
    fun `a marked-stale row met by an equal-version save answers RefusedPending, never WrittenPending`(): Unit =
        runBlocking {
            listOf(Int.MAX_VALUE, 0).forEach { arraysAbove ->
                val context = PostgresFixture.newContext("stale-dup")
                val type = AggregateType(context, "order")
                val store = PostgresSnapshotStore(PostgresFixture.dataSource, context, arraysAbove = arraysAbove)
                val first = snapshot("a", 2).copyWith(ref = type.ref("tenant", "a"), epoch = 2)
                store.save(first).assert().isEqualTo(SnapshotSaveOutcome.Written)
                store.markStale(first.ref).assert().isTrue()
                store.save(first).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
                store.saveAll(listOf(first)).assert().containsExactly(SnapshotSaveOutcome.RefusedPending)
                checkNotNull(store.load(first.ref)).let {
                    it.version.assert().isEqualTo(2)
                    it.epoch.assert().isEqualTo(2)
                    it.staleVersion.assert().isEqualTo(2)
                }
            }
        }

    @Test
    fun `writes that leave a stale mark answer WrittenPending across single, values, and array batches`(): Unit =
        runBlocking {
            listOf(Int.MAX_VALUE, 0).forEach { arraysAbove ->
                val context = PostgresFixture.newContext("wp")
                val type = AggregateType(context, "order")
                val store = PostgresSnapshotStore(PostgresFixture.dataSource, context, arraysAbove = arraysAbove)
                fun of(id: String, version: Int, rev: Int = 1, epoch: Int = 1, incomplete: Boolean = false) =
                    snapshot(id, version).copyWith(
                        ref = type.ref("tenant", id),
                        stateRevision = rev,
                        epoch = epoch,
                        schemaFingerprint = if (incomplete) "fp without Order.field" else "fp",
                    )

                // Incomplete insert -> WrittenPending.
                store.save(of("inc", 1, epoch = 2, incomplete = true))
                    .assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
                // Higher-epoch row overwritten by lower-epoch higher version -> WrittenPending.
                store.save(of("low", 2, epoch = 3)).assert().isEqualTo(SnapshotSaveOutcome.Written)
                store.save(of("low", 3, epoch = 2)).assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
                checkNotNull(store.load(type.ref("tenant", "low"))).let {
                    it.version.assert().isEqualTo(3)
                    it.epoch.assert().isEqualTo(2)
                    it.staleVersion.assert().isEqualTo(3)
                }
                // Same-epoch write under a higher existing stale_version -> WrittenPending.
                store.save(of("high-stale", 2, rev = 2, epoch = 2)).assert().isEqualTo(SnapshotSaveOutcome.Written)
                store.save(of("high-stale", 6, rev = 1, epoch = 1))
                    .assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
                store.saveAll(
                    listOf(
                        of("high-stale", 4, rev = 2, epoch = 2),
                        of("batch-low", 1, epoch = 3),
                        of("batch-inc", 1, epoch = 2, incomplete = true),
                    ),
                ).assert().containsExactly(
                    SnapshotSaveOutcome.WrittenPending,
                    SnapshotSaveOutcome.Written,
                    SnapshotSaveOutcome.WrittenPending,
                )
                store.saveAll(
                    listOf(
                        of("batch-low", 2, epoch = 1),
                        of("batch-clean", 1, epoch = 2),
                    ),
                ).assert().containsExactly(
                    SnapshotSaveOutcome.WrittenPending,
                    SnapshotSaveOutcome.Written,
                )
                // Old-node replay never marks a newer-epoch row stale.
                store.saveAll(listOf(of("batch-clean", 1, epoch = 1)))
                    .assert().containsExactly(SnapshotSaveOutcome.Refused)
                checkNotNull(store.load(type.ref("tenant", "batch-clean"))).let {
                    it.version.assert().isEqualTo(1)
                    it.epoch.assert().isEqualTo(2)
                    it.staleVersion.assert().isNull()
                }
            }
        }

    @Test
    fun `outdated creates no table when missing and cancels server scan on caller cancellation`(): Unit = runBlocking {
        val context = PostgresFixture.newContext()
        val store = createStore(context) as PostgresSnapshotStore
        val unmade = AggregateType(context, "unmade_outdated")
        store.rebuilds.outdated(unmade, "0123456789abcdef").assert().isFalse()
        assertOutdatedWithStrictRollback(context, unmade)
        PostgresFixture.dataSource.connection.use { conn ->
            me.ahoo.wow.postgres.PostgresFormat.finds(conn, PostgresSnapshotTables(context, unmade.name).snapshot)
                .assert().isFalse()
        }

        // F2: cancelling an in-flight outdated scan sends CancelRequest and clears pg_stat_activity.
        val slowType = AggregateType(context, "slow_outdated")
        val slowTable = PostgresSnapshotTables(context, slowType.name).snapshot
        PostgresFixture.dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("CREATE SCHEMA IF NOT EXISTS wow")
                stmt.execute("CREATE VIEW $slowTable AS SELECT 'fp'::text AS schema_fingerprint FROM pg_sleep(60)")
            }
        }
        try {
            val job = async(Dispatchers.Default) {
                store.rebuilds.outdated(slowType, "0123456789abcdef")
            }
            val deadline = System.nanoTime() + 10_000_000_000L
            while (activeOutdatedQueries(slowType.name) == 0 && System.nanoTime() < deadline) {
                kotlinx.coroutines.delay(25)
            }
            activeOutdatedQueries(slowType.name).assert().isGreaterThanOrEqualTo(1)

            val started = System.nanoTime()
            job.cancel()
            val error = runCatching { job.await() }.exceptionOrNull()
            (error is kotlinx.coroutines.CancellationException).assert().isTrue()
            (System.nanoTime() - started).assert().isLessThan(5_000_000_000L)

            val clearDeadline = System.nanoTime() + 10_000_000_000L
            while (activeOutdatedQueries(slowType.name) > 0 && System.nanoTime() < clearDeadline) {
                kotlinx.coroutines.delay(25)
            }
            activeOutdatedQueries(slowType.name).assert().isEqualTo(0)
        } finally {
            PostgresFixture.dataSource.connection.use { conn ->
                conn.createStatement().use { it.execute("DROP VIEW IF EXISTS $slowTable") }
            }
        }
    }

    private suspend fun assertOutdatedWithStrictRollback(context: String, unmade: AggregateType) {
        val pg = WowContainers.postgres
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = pg.jdbcUrl
                username = pg.username
                password = pg.password
                maximumPoolSize = 1
                addDataSourceProperty("raiseExceptionOnSilentRollback", "true")
            },
        ).use { strictPool ->
            PostgresSnapshotStore(strictPool, context, ddl = Ddl.AUTO)
                .rebuilds.outdated(unmade, "0123456789abcdef").assert().isFalse()
        }
    }

    private fun activeOutdatedQueries(aggregate: String): Int = PostgresFixture.dataSource.connection.use { conn ->
        conn.prepareStatement(
            "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' " +
                "AND query LIKE ? AND pid <> pg_backend_pid()",
        ).use { query ->
            query.setString(1, "%$aggregate%")
            query.executeQuery().use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
    }

    private companion object {
        const val BATCH = 20
        const val FIRST_LOADS = 32
        const val CHANGED_BY_EVERY_SAVE = 4
    }
}
