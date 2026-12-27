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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A log opened without a partition count takes the one it was created with (#10713), and the default when it is new;
 * one opened with another count is refused, as ever.
 */
class PostgresPartitionAdoptionTest : PostgresLogFixtures() {
    private val held = PostgresHeldLogs(PostgresFixture.dataSource)

    private fun open(context: String, partitions: Int? = null, ddl: Ddl = Ddl.AUTO) =
        PostgresEventLog(PostgresFixture.dataSource, context, partitions, options = PostgresEventLogOptions(ddl = ddl))

    @Test
    fun `a new log is created with the default count, which asking for it does not create`() {
        val context = PostgresFixture.newContext("adopt-new")
        held.partitionsOf(context).assert().isNull()
        val log = open(context)
        log.partitions.assert().isEqualTo(64)
        PostgresFixture.dataSource.connection.use { PostgresFormat.finds(it, countersTable(context)) }
            .assert().isFalse()

        log.createSchema()
        counters(context).assert().isEqualTo((0 until 64).toList())
        held.partitionsOf(context).assert().isEqualTo(64)
    }

    @Test
    fun `an existing log keeps its count under every ddl, and appends, reads and tails with it`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("adopt-existing")
        val order = AggregateType(context, "order")
        val ref = order.ref("tenant", "a")
        val partition = Partitioner.partitionOf(ref, COUNT)
        PostgresFixture.log(COUNT, context, listOf(order.name))
            .append(stream("a", 1, aggregate = order)).assert().isInstanceOf(AppendOutcome.Committed::class.java)

        held.partitionsOf(context).assert().isEqualTo(COUNT)
        Ddl.entries.forEachIndexed { index, ddl ->
            val version = index + 2
            val restarted = open(context, ddl = ddl).also { it.createSchema() }
            restarted.partitions.assert().describedAs("$ddl").isEqualTo(COUNT)
            val committed = restarted.append(stream("a", version, aggregate = order)) as AppendOutcome.Committed
            committed.position.partition.assert().isEqualTo(partition)
            restarted.read(ref).toList().map { it.version }.assert().containsExactlyElementsOf(1..version)
            withTimeout(TAIL_TIMEOUT_MS) { restarted.tail(partition, null).first { it.stream.version == version } }
                .stream.ref.assert().isEqualTo(ref)
        }
        counters(context).assert().isEqualTo((0 until COUNT).toList())
    }

    @Test
    fun `an existing log opened with another count is refused, its counters as they were`() {
        val context = PostgresFixture.newContext("adopt-refused")
        PostgresFixture.log(COUNT, context)
        listOf(64, 32, 8).forEach { count ->
            assertThrows<IllegalStateException> { open(context, count).createSchema() }.message.assert()
                .isEqualTo("The log of $context has $COUNT partitions, not $count: changing it is a repartition.")
        }
        counters(context).assert().isEqualTo((0 until COUNT).toList())
    }

    @Test
    fun `a log whose counters are of no valid count is refused, not opened with the default`() {
        val context = PostgresFixture.newContext("adopt-invalid")
        PostgresFixture.log(COUNT, context)
        execute("DELETE FROM ${PostgresEventLogTables(context).partitions} WHERE partition = ${COUNT - 1}")
        held.partitionsOf(context).assert().isNull()
        assertThrows<IllegalStateException> { open(context).createSchema() }
            .message.assert().contains("The log of $context has ${COUNT - 1} partitions, not 64")
        counters(context).assert().hasSize(COUNT - 1)
    }

    private fun counters(context: String): List<Int> = PostgresFixture.dataSource.connection.use { connection ->
        val sql = "SELECT partition FROM ${PostgresEventLogTables(context).partitions} ORDER BY partition"
        connection.prepareStatement(sql).use { query ->
            query.executeQuery().use { rows -> rows.map { it.getInt(1) } }
        }
    }

    private companion object {
        const val COUNT = 16
    }
}
