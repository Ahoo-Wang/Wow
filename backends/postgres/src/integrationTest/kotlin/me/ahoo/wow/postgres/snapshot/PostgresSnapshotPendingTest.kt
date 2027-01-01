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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.PendingSnapshots
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import javax.sql.DataSource
import kotlin.random.Random

/**
 * [PostgresSnapshotStore.pending] passes a table of snapshots already rewritten in steps along its key (#10695): no
 * statement reads more snapshots than its step asks for, so none grows with the table and each ends within the store's
 * operation timeout. The tables here are larger than two steps, at the store's own step.
 */
class PostgresSnapshotPendingTest {
    private val context = PostgresFixture.newContext()
    private val type = AggregateType(context, "aggregate")
    private val tables = PostgresSnapshotTables(context, type.name)
    private val explained = ExplainedDataSource(PostgresFixture.dataSource, tables.snapshot)
    private val store = PostgresSnapshotStore(explained.dataSource, context)

    /** The keys of the table, in the store's order: three tenants', so a step crosses from one to the next. */
    private val keys: List<AggregateRef> =
        (0 until SNAPSHOTS).map { index ->
            val tenant = index * TENANTS / SNAPSHOTS
            type.ref("tenant-$tenant", "id-%05d".format(index))
        }

    /**
     * Saves a snapshot of each key, at epoch 1 those [pending] says and at epoch 2 the others, in an order that
     * has nothing to do with the key's: then reading along the key costs the most, and the planner rather sorts.
     */
    private suspend fun stored(pending: (Int) -> Boolean) {
        store.prepare(type)
        store.replace(type, null, SnapshotTable.of(2, epoch = 2, rebuilding = true, fill = SnapshotFill.SUBSCRIPTION))
            .assert().isTrue()
        val snapshots = keys.mapIndexed { index, ref ->
            SnapshotRecord(
                ref = ref,
                version = 1,
                schemaFingerprint = "fingerprint",
                state = STATE,
                firstEventTime = 0,
                lastEventTime = 0,
                stateRevision = if (pending(index)) 1 else 2,
                epoch = if (pending(index)) 1 else 2,
                appendId = "append-1",
            )
        }
        store.saveAll(snapshots.shuffled(Random(SNAPSHOTS))).assert().allMatch { it.written }
    }

    private fun execute(sql: String) = PostgresFixture.dataSource.connection.use { connection ->
        connection.createStatement().use { it.execute(sql) }
    }

    /** That every step the store took read, along the table's key, no more snapshots than it asked for. */
    private fun assertStepsBounded(steps: List<Step>) {
        steps.forEach { step ->
            step.read.assert().describedAs(step.toString()).isLessThanOrEqualTo(step.limit)
            step.scan["Node Type"].asString().assert().describedAs(step.toString()).isEqualTo("Index Scan")
            step.scan["Index Name"].asString().assert().isEqualTo(tables.primaryKey)
        }
    }

    @Test
    fun `the last snapshot of a rewritten table is found from the first key, no statement reading past its step`(): Unit =
        runBlocking {
            stored { it == SNAPSHOTS - 1 }
            // Without statistics, as a table is right after a backfill, and with them.
            listOf("SELECT 1", "ANALYZE ${tables.snapshot}").forEach { statistics ->
                execute(statistics)
                explained.steps.clear()

                store.pending(type, 2, limit = PAGE).map { it.ref }.assert().containsExactly(keys.last())

                assertStepsBounded(explained.steps)
                explained.steps.map { it.limit }.assert().isEqualTo(STEPS)
                explained.steps.sumOf { it.read }.assert().isEqualTo(SNAPSHOTS)
            }
        }

    @Test
    fun `the pages of a table partly rewritten list every pending snapshot once, in key order`(): Unit = runBlocking {
        val sparse = { index: Int -> index % 7 == 0 || index in 2_500..2_900 }
        stored(sparse)

        val pages = generateSequence(runBlocking { store.pending(type, 2, limit = PAGE) }) { page ->
            page.lastOrNull()?.let { last -> runBlocking { store.pending(type, 2, last.ref, PAGE) } }
        }.toList()

        pages.dropLast(2).assert().allMatch { it.size == PAGE }
        pages.flatten().map { it.ref }.assert().isEqualTo(keys.filterIndexed { index, _ -> sparse(index) })
        assertStepsBounded(explained.steps)
    }

    @Test
    fun `a table dropped between two steps lists none, not what the steps before found`(): Unit = runBlocking {
        stored { it == 0 }
        store.pending(type, 2, limit = PAGE).map { it.ref }.assert().containsExactly(keys.first())
        explained.beforeQuery = { if (explained.steps.size == 1) execute("DROP TABLE ${tables.snapshot}") }
        explained.steps.clear()

        store.pending(type, 2, limit = PAGE).assert().isEmpty()

        explained.steps.assert().hasSize(1)
        checkNotNull(store.table(type)).removed.assert().isTrue()
    }

    /** One statement of a scan: the keys it asked for ([limit]), and the scan of the table in its plan, as it ran. */
    private class Step(val limit: Int, val scan: JsonNode) {
        /** The snapshots the scan read, those it dropped after reading them included. */
        val read: Int = ROWS_READ.sumOf { scan[it]?.asDouble() ?: 0.0 }.toInt()

        override fun toString(): String = "LIMIT $limit read $read: $scan"
    }

    /**
     * [target], each query of [table] its connections run explained first (`EXPLAIN (ANALYZE)`): the same statement
     * with the same parameters, on the same connection and in its transaction, so planned as the store's own.
     */
    private class ExplainedDataSource(target: DataSource, private val table: String) {
        val steps = mutableListOf<Step>()

        /** Runs before each query of the table is explained, and so before it runs. */
        var beforeQuery: () -> Unit = {}

        val dataSource: DataSource = proxy(DataSource::class.java) { method, args ->
            method.on(target, args).let { if (method.name == "getConnection") explained(it as Connection) else it }
        }

        private fun explained(connection: Connection): Connection = proxy(Connection::class.java) { method, args ->
            val result = method.on(connection, args)
            val query = (args.firstOrNull() as? String)?.takeIf { it.startsWith("SELECT") && "FROM $table" in it }
            if (method.name == "prepareStatement" && query != null) {
                explained(connection, query, result as PreparedStatement)
            } else {
                result
            }
        }

        private fun explained(connection: Connection, sql: String, statement: PreparedStatement): PreparedStatement {
            val parameters = sortedMapOf<Int, Pair<Method, Array<out Any?>>>()
            return proxy(PreparedStatement::class.java) { method, args ->
                if (method.name.startsWith("set") && args.size == 2) parameters[args[0] as Int] = method to args
                if (method.name == "executeQuery") {
                    beforeQuery()
                    connection.prepareStatement("EXPLAIN (ANALYZE, FORMAT JSON) $sql").use { explain ->
                        parameters.values.forEach { (set, given) -> set.on(explain, given) }
                        val plan = explain.executeQuery().use { rows ->
                            rows.next()
                            WowJson.mapper.readTree(rows.getString(1))[0]["Plan"]
                        }
                        val scan = generateSequence(plan) { it["Plans"]?.get(0) }.first { it["Relation Name"] != null }
                        // The statement ends with its LIMIT: the last parameter.
                        steps += Step(parameters.getValue(parameters.lastKey()).second[1] as Int, scan)
                    }
                }
                method.on(statement, args)
            }
        }

        private fun Method.on(target: Any, args: Array<out Any?>): Any? = try {
            invoke(target, *args)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }

        private fun <T : Any> proxy(type: Class<T>, call: (Method, Array<out Any?>) -> Any?): T = type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> call(method, args.orEmpty()) }
        )
    }

    private companion object {
        /** The first step, two whole ones of the store's own size, and a last one that finds the table's end. */
        const val SNAPSHOTS = 2 * PendingSnapshots.STEP + 300
        const val TENANTS = 3

        /** A rebuild's page. */
        const val PAGE = 100

        /** What the steps past a rewritten table ask for: the page alone first, all it takes while each is pending. */
        val STEPS = listOf(PAGE) + List(3) { PendingSnapshots.STEP }

        const val STATE = """{"status":"PAID","total":42,"note":"a state of an ordinary size, as an order's would be"}"""

        val ROWS_READ = listOf("Actual Rows", "Rows Removed by Filter", "Rows Removed by Index Recheck")
    }
}
