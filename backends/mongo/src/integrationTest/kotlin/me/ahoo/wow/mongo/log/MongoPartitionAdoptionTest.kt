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

import com.mongodb.client.model.Filters
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.Partitioner
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A log opened without a partition count takes the one it was created with (#10713), and the default when it is new;
 * one opened with another count is refused, as ever.
 */
class MongoPartitionAdoptionTest : MongoLogFixtures() {
    private val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
    private val held = MongoHeldLogs(MongoDatabases.of(MongoLogFixture.client, MongoLogFixture.DATABASE))

    private fun open(context: String, partitions: Int? = null, ddl: Ddl = Ddl.AUTO) = MongoEventLog(
        MongoLogFixture.client,
        MongoLogFixture.DATABASE,
        context,
        partitions,
        options = MongoEventLogOptions(ddl = ddl),
    )

    @Test
    fun `a new log is created with the default count, which asking for it does not create`() {
        val context = MongoLogFixture.newContext()
        held.partitionsOf(context).assert().isNull()
        val log = open(context)
        log.partitions.assert().isEqualTo(64)
        database.listCollectionNames().toList().assert().doesNotContain(countersCollection(context))
        marker(context).assert().isNull()

        log.createSchema()
        counters(context).countDocuments().assert().isEqualTo(64)
        marker(context)!!.getInteger(MongoEventLog.PARTITIONS).assert().isEqualTo(64)
        held.partitionsOf(context).assert().isEqualTo(64)
    }

    @Test
    fun `an existing log keeps its count under every ddl, and appends, reads and tails with it`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val order = AggregateType(context, "order")
        MongoLogFixture.log(PARTITIONS, context, listOf(order.name))
            .append(stream("a", 1, aggregate = order)).assert().isInstanceOf(AppendOutcome.Committed::class.java)

        held.partitionsOf(context).assert().isEqualTo(PARTITIONS)
        Ddl.entries.forEachIndexed { index, ddl ->
            val restarted = open(context, ddl = ddl).also { it.createSchema() }
            restarted.partitions.assert().describedAs("$ddl").isEqualTo(PARTITIONS)
            assertServes(restarted, order, "a", version = index + 2)
        }
        counters(context).countDocuments().assert().isEqualTo(PARTITIONS.toLong())
    }

    @Test
    fun `an existing log without its marker keeps the count of its counters`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val order = AggregateType(context, "order")
        MongoLogFixture.log(PARTITIONS, context, listOf(order.name))
            .append(stream("a", 1, aggregate = order)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        registry().deleteOne(Filters.eq("_id", markerOf(context))).deletedCount.assert().isOne()

        held.partitionsOf(context).assert().isEqualTo(PARTITIONS)
        val restarted = open(context).also { it.createSchema() }
        restarted.partitions.assert().isEqualTo(PARTITIONS)
        marker(context)!!.getInteger(MongoEventLog.PARTITIONS).assert().isEqualTo(PARTITIONS)
        assertServes(restarted, order, "a", version = 2)
    }

    @Test
    fun `an existing log opened with another count is refused, its counters and marker as they were`() {
        val context = MongoLogFixture.newContext()
        MongoLogFixture.log(PARTITIONS, context)
        listOf(64, 32, 8).forEach { count ->
            assertThrows<IllegalStateException> { open(context, count).createSchema() }.message.assert()
                .isEqualTo(
                    "The log of $context has $PARTITIONS partitions, not $count: changing it is a repartition.",
                )
        }
        counters(context).countDocuments().assert().isEqualTo(PARTITIONS.toLong())
        held.partitionsOf(context).assert().isEqualTo(PARTITIONS)
    }

    @Test
    fun `a log whose persisted count is not valid is refused, not opened with the default`() {
        val marked = MongoLogFixture.newContext()
        MongoLogFixture.log(PARTITIONS, marked)
        registry().updateOne(
            Filters.eq("_id", markerOf(marked)),
            Document("\$set", Document(MongoEventLog.PARTITIONS, 3)),
        )
        held.partitionsOf(marked).assert().isNull()
        assertThrows<IllegalStateException> { open(marked).createSchema() }
            .message.assert().contains("The log of $marked has 3 partitions, not 64")

        val counted = MongoLogFixture.newContext()
        MongoLogFixture.log(PARTITIONS, counted)
        registry().deleteOne(Filters.eq("_id", markerOf(counted)))
        counters(counted).deleteOne(Filters.eq("_id", PARTITIONS - 1))
        held.partitionsOf(counted).assert().isNull()
        assertThrows<IllegalStateException> { open(counted).createSchema() }
            .message.assert().contains("The log of $counted has ${PARTITIONS - 1} partitions, not 64")
    }

    /** [log] takes the next [version] of the aggregate [id] in its partition, reads it back and tails it there. */
    private suspend fun assertServes(log: MongoEventLog, type: AggregateType, id: String, version: Int) {
        val ref = type.ref("tenant", id)
        val partition = Partitioner.partitionOf(ref, PARTITIONS)
        val committed = log.append(stream(id, version, aggregate = type)) as AppendOutcome.Committed
        committed.position.partition.assert().isEqualTo(partition)
        log.read(ref).toList().map { it.version }.assert().containsExactlyElementsOf(1..version)
        withTimeout(TAIL_TIMEOUT_MS) { log.tail(partition, null).first { it.stream.version == version } }
            .stream.ref.assert().isEqualTo(ref)
    }

    private fun registry() = database.getCollection(MongoEventLog.REGISTRY)

    private fun counters(context: String) = database.getCollection(countersCollection(context))

    private fun markerOf(context: String) = countersCollection(context) + MongoEventLog.PARTITIONS_MARKER

    private fun marker(context: String): Document? = registry().find(Filters.eq("_id", markerOf(context))).first()

    private companion object {
        const val PARTITIONS = 16
    }
}
