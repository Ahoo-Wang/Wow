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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import javax.sql.DataSource

/**
 * PostgreSQL's batch statements bound as arrays above [PostgresBatches.ARRAYS_ABOVE] rows: one statement a call
 * whatever its size, and a statement that does not bind failed whole, never written again a partition or a snapshot
 * at a time.
 */
class PostgresArrayBatchesTest : PostgresLogFixtures() {
    private val order = AggregateType(context, "order")

    private fun group(partitions: Int, from: Int, count: Int): List<Append> {
        val ids = generateSequence(from) { it + 1 }.map { "o$it" }
        // Several partitions in every group, so each is appended across partitions.
        val group = ids.take(count).toList().appends(order)
        check(group.map { Partitioner.partitionOf(it.stream.ref, partitions) }.distinct().size > 1)
        return group
    }

    private fun singlePartitionGroup(from: Int, count: Int, aggregate: AggregateType = order): List<Append> =
        generateSequence(from) { it + 1 }
            .map { "sp$it" }
            .filter { Partitioner.partitionOf(aggregate.ref("tenant", it), PARTITIONS) == 0 }
            .take(count)
            .toList()
            .appends(aggregate)

    /**
     * The first stream of each of these ids with a transport, every other one with a key its commit reserved: a column
     * of the arrays some of whose rows are null.
     */
    private fun List<String>.appends(aggregate: AggregateType): List<Append> = mapIndexed { n, id ->
        val stream = stream(id, 1, aggregate = aggregate)
        Append.of(if (n % 2 == 0) reserving(stream) else stream, byteArrayOf(1, 0, 92, 34))
    }

    private fun reserving(stream: EventStreamRecord): EventStreamRecord {
        val scope = ReservationScope(stream.ref.type, stream.ref.tenantId, "order-no")
        val reserved = ReservationKey("order-no", scope.digestOf(stream.ref.id))
        return stream.copyWith(keyChanges = KeyChanges.of(listOf(reserved), hold = "h-${stream.ref.id}"))
    }

    /** Asserts [log] gives the first streams of [group] back with the keys their commits changed, null for none. */
    private suspend fun assertKeyChangesKept(log: EventLog, group: List<Append>) {
        val appended = group.take(4).map { it.stream }
        appended.map { it.keyChanges }.assert().containsNull().isNotEqualTo(List(appended.size) { null })
        appended.map { log.read(it.ref).toList().single().keyChanges }
            .assert().isEqualTo(appended.map { it.keyChanges })
    }

    @Test
    fun `a single-partition group above the threshold is one array statement and one at it the values form`(): Unit =
        runBlocking {
            val counted = CountedDataSource(PostgresFixture.dataSource)
            val cart = AggregateType(order.context, "cart")
            val log = PostgresEventLog(counted.dataSource, order.context, PARTITIONS).also {
                it.createSchema()
                it.createTable(order.name)
                it.createTable(cart.name)
            }
            val above = singlePartitionGroup(0, PostgresBatches.ARRAYS_ABOVE + 1)
            val mark1 = counted.begin()
            val outcomes1 = log.appendAll(above)
            outcomes1.assert().allMatch { it is AppendOutcome.Committed }
            outcomes1.map { (it as AppendOutcome.Committed).position.sequence }
                .assert().containsExactlyElementsOf((1L..above.size.toLong()).toList())
            counted.since(mark1).assert().hasSize(1)
            counted.since(mark1).single().assert().contains("unnest(").contains("WHERE partition = ?::integer")
            assertKeyChangesKept(log, above)

            val atThreshold = singlePartitionGroup(10_000, PostgresBatches.ARRAYS_ABOVE)
            val mark2 = counted.begin()
            log.appendAll(atThreshold).assert().allMatch { it is AppendOutcome.Committed }
            counted.since(mark2).assert().hasSize(1)
            counted.since(mark2).single().assert().contains("VALUES").doesNotContain("unnest(")
            assertKeyChangesKept(log, atThreshold)

            // Multi-table single-partition array batch with a version conflict and a duplicate.
            val mixed = singlePartitionGroup(20_000, PostgresBatches.ARRAYS_ABOVE, order) +
                singlePartitionGroup(30_000, 2, cart) +
                listOf(
                    Append.of(above[0].stream), // duplicate request
                    Append.of(above[1].stream.copyWith(commandId = "c-dup", requestId = "r-conflict")), // conflict
                )
            val mark3 = counted.begin()
            val mixedOutcomes = log.appendAll(mixed)
            counted.since(mark3).first().assert().contains("unnest(").contains("UNION ALL")
            mixedOutcomes.take(PostgresBatches.ARRAYS_ABOVE + 2).assert().allMatch { it is AppendOutcome.Committed }
            mixedOutcomes[PostgresBatches.ARRAYS_ABOVE + 2].assert()
                .isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
            mixedOutcomes[PostgresBatches.ARRAYS_ABOVE + 3].assert().isInstanceOf(AppendOutcome.Conflict::class.java)
        }

    @Test
    fun `a single-partition array append that does not bind is failed whole, never appended alone`(): Unit =
        runBlocking {
            val unbound = UnboundArrays(PostgresFixture.dataSource)
            val log = PostgresEventLog(unbound.dataSource, order.context, PARTITIONS).also {
                it.createSchema()
                it.createTable(order.name)
            }
            val group = singlePartitionGroup(0, PostgresBatches.ARRAYS_ABOVE + 1)
            val mark = unbound.prepared.size
            assertUnbound(log.appendAll(group))
            unbound.prepared.drop(mark).assert().hasSize(1)
            PostgresFixture.log(PARTITIONS, order.context).head(0).assert().isNull()
        }

    @Test
    fun `a group above the threshold is one array statement, call after call, and one at it the values form`(): Unit =
        runBlocking {
            val counted = CountedDataSource(PostgresFixture.dataSource)
            val log = PostgresEventLog(counted.dataSource, order.context, PARTITIONS).also {
                it.createSchema()
                it.createTable(order.name)
            }
            repeat(2) { call ->
                val mark = counted.begin()
                val above = group(PARTITIONS, call * 1_000, PostgresBatches.ARRAYS_ABOVE + 1)
                log.appendAll(above).assert().allMatch { it is AppendOutcome.Committed }
                counted.since(mark).assert().hasSize(1)
                counted.since(mark).single().assert().contains("unnest(")
                assertKeyChangesKept(log, above)
            }
            val mark = counted.begin()
            val atThreshold = group(PARTITIONS, 5_000, PostgresBatches.ARRAYS_ABOVE)
            log.appendAll(atThreshold).assert().allMatch { it is AppendOutcome.Committed }
            counted.since(mark).assert().hasSize(1)
            counted.since(mark).single().assert().contains("VALUES").doesNotContain("unnest(")
            assertKeyChangesKept(log, atThreshold)
        }

    @Test
    fun `an array append that does not bind is failed whole, never appended a partition at a time`(): Unit =
        runBlocking {
            val unbound = UnboundArrays(PostgresFixture.dataSource)
            val log = PostgresEventLog(unbound.dataSource, order.context, PARTITIONS).also {
                it.createSchema()
                it.createTable(order.name)
            }
            val group = group(PARTITIONS, 0, PostgresBatches.ARRAYS_ABOVE + 1)
            val mark = unbound.prepared.size
            assertUnbound(log.appendAll(group))
            // The one statement that failed, no other: nothing was appended a partition at a time.
            unbound.prepared.drop(mark).assert().hasSize(1)
            val written = PostgresFixture.log(PARTITIONS, order.context)
            (0 until PARTITIONS).map { written.head(it) }.assert().containsOnlyNulls()
        }

    @Test
    fun `an array save that does not bind is failed whole, never saved a snapshot at a time`(): Unit =
        runBlocking {
            val unbound = UnboundArrays(PostgresFixture.dataSource)
            val store = PostgresSnapshotStore(unbound.dataSource, order.context, arraysAbove = 0)
            store.createSchema()
            val snapshots = (1..3).map {
                val ref = order.ref("tenant", "s$it")
                SnapshotRecord(
                    ref,
                    1,
                    "fingerprint",
                    "{}",
                    firstEventTime = 1,
                    lastEventTime = 1,
                    appendId = "append-1",
                )
            }
            val mark = unbound.prepared.size
            generateSequence<Throwable>(assertThrows<IllegalStateException> { store.saveAll(snapshots) }) { it.cause }
                .map { it.message }.toList().assert().contains("A save of 3 snapshots as arrays did not bind.")
            // The one save that failed, none a snapshot at a time.
            unbound.prepared.drop(mark).filter { "INSERT INTO \"wow_snapshot__" in it }.assert().hasSize(1)
        }

    /** Asserts each of [outcomes], a whole group's, is unknown for its one statement of arrays that did not bind. */
    private fun assertUnbound(outcomes: List<AppendOutcome>) {
        outcomes.assert().hasSize(PostgresBatches.ARRAYS_ABOVE + 1)
        outcomes.forEach { outcome ->
            (outcome as AppendOutcome.Unknown).cause.assert().isInstanceOf(IllegalStateException::class.java)
                .hasMessage("An append of ${outcomes.size} streams as arrays did not bind.")
        }
    }

    /** A data source whose array statements fail to bind ([PostgresBatches.INVALID_PARAMETER_VALUE]). */
    private class UnboundArrays(target: DataSource) {
        val prepared = mutableListOf<String>()
        val dataSource: DataSource = proxy(DataSource::class.java, target)

        private fun <T : Any> proxy(type: Class<T>, delegate: T): T = type.cast(
            Proxy.newProxyInstance(
                type.classLoader,
                arrayOf(type),
                InvocationHandler { _, method, args ->
                    val sql = (args?.firstOrNull() as? String).takeIf { method.name == "prepareStatement" }
                    if (sql != null) prepared += sql
                    val result = try {
                        method.invoke(delegate, *(args.orEmpty()))
                    } catch (failure: InvocationTargetException) {
                        throw failure.targetException
                    }
                    when {
                        method.name == "getConnection" -> proxy(Connection::class.java, result as Connection)
                        sql != null && "unnest(" in sql -> unbound(result as PreparedStatement)
                        else -> result
                    }
                },
            ),
        )

        private fun unbound(statement: PreparedStatement): PreparedStatement = PreparedStatement::class.java.cast(
            Proxy.newProxyInstance(
                PreparedStatement::class.java.classLoader,
                arrayOf(PreparedStatement::class.java),
            ) { _, method, args ->
                if (method.name == "executeQuery" || method.name == "execute") {
                    throw PSQLException("No value specified for a parameter.", PSQLState.INVALID_PARAMETER_VALUE)
                }
                try {
                    method.invoke(statement, *(args ?: emptyArray()))
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            },
        )
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
