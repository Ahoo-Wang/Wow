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

package me.ahoo.wow.postgres.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.schema.QueryModelSchema
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * A query read in two statements reads both in one snapshot (#7589): a keyset window whose first key descends and may
 * be `NULL` (its rows that hold a value, then its `NULL`s), and an offset page with its total (its rows, then their
 * count). Between the two statements the test commits a change on a connection of its own, which the second does not
 * see: read at `READ COMMITTED`, each statement took a snapshot of its own, and a row whose key was cleared between them
 * was in the window twice.
 */
class PostgresQueryRepeatableReadTest {
    private val type = AggregateType("snap_" + UUID.randomUUID().toString().replace("-", "").take(12), "order")

    /** The change the next connection lent commits, on a connection of its own, before its second statement. */
    private val between = AtomicReference<String?>()

    /** How many changes were committed between two statements. */
    private val committed = AtomicInteger()

    /** [PostgresFixture.dataSource], each connection lent while [between] holds a change committing it there. */
    private val dataSource: DataSource = proxy(DataSource::class.java, PostgresFixture.dataSource) { result ->
        val change = (result as? Connection)?.let { between.getAndSet(null) }
        if (change == null) result else pausing(result as Connection, change)
    }

    private fun pausing(target: Connection, change: String): Connection {
        var prepared = 0
        return Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, args ->
            if (method.name == "prepareStatement" && ++prepared == 2) commit(change)
            invoke(target, method, args)
        } as Connection
    }

    private fun commit(change: String) {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate(change) }
        }
        committed.incrementAndGet()
    }

    /** The backend over the snapshots `a` to `e`, of amounts 50, 40 and 30 and two without one, its schema and table. */
    private suspend fun seeded(): Triple<QueryBackend, QueryModelSchema, String> {
        val store = PostgresFixture.snapshotStore(type.context)
        store.createTable(type.name)
        AMOUNTS.forEach { (id, amount) ->
            val state = amount?.let { """{"amount":$it}""" } ?: "{}"
            store.save(QueryFixtures.snapshot(type, id, state))
        }
        val storage = PostgresSnapshotQueryStorage(dataSource, type.context)
        val backend = checkNotNull(storage.binding(type)).backend
        return Triple(backend, QueryFixtures.schema(type, PostgresSnapshotStorageAdapter), storage.table(type.name))
    }

    private fun BackendPage.ids(): List<String> = rows.map { it.path("aggregateId").stringValue() }

    @Test
    fun `a keyset window read in two parts holds a row once, though its key was cleared between them`(): Unit =
        runBlocking {
            val (backend, schema, table) = seeded()
            val sort = listOf(Sort(QueryField("state.amount"), Sort.Direction.DESC))
            val admitted = QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = sort, size = PAGE), schema)
            val window = PageWindow.Keyset(CursorPosition(listOf(BigDecimal(50), QueryFixtures.TENANT, "a")), PAGE)
            // After a: b and c hold a value, then the NULLs, e and d. b's amount is cleared once its part was read.
            between.set("UPDATE $table SET state = '{}'::jsonb WHERE aggregate_id = 'b'")
            backend.page(admitted, window).ids().assert().containsExactly("b", "c", "e", "d")
            committed.get().assert().isEqualTo(1)
            // The change was committed: a read after it finds b among the NULLs alone.
            backend.page(admitted, window).ids().assert().containsExactly("c", "e", "d", "b")
        }

    @Test
    fun `an offset page's total counts the rows it read, though one was removed between them`(): Unit = runBlocking {
        val (backend, schema, table) = seeded()
        val admitted = QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter, total = TotalMode.EXACT), schema)
        val window = PageWindow.Offset(0, PAGE, withTotal = true)
        between.set("DELETE FROM $table WHERE aggregate_id = 'c'")
        backend.page(admitted, window).let { page ->
            page.ids().assert().containsExactly("a", "b", "c", "d", "e")
            page.total.assert().isEqualTo(5L)
        }
        committed.get().assert().isEqualTo(1)
        backend.page(admitted, window).total.assert().isEqualTo(4L)
    }

    private companion object {
        const val PAGE = 10

        val AMOUNTS = listOf("a" to 50, "b" to 40, "c" to 30, "d" to null, "e" to null)

        fun <T : Any> proxy(type: Class<T>, target: T, wrap: (Any?) -> Any?): T = type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                wrap(invoke(target, method, args))
            },
        )

        fun invoke(target: Any, method: Method, args: Array<out Any?>?): Any? = try {
            method.invoke(target, *(args ?: emptyArray()))
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }
}
