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

package me.ahoo.wow.mongo.query

import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.client.MongoClients
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.Partitioner
import org.bson.Document
import org.junit.jupiter.api.Test

/**
 * The `events` queries read the log as every reader of it does, what a majority has committed, and are given the
 * partitions of the aggregates they pin ([MongoEventStreams.keysOf]).
 */
class MongoEventQueryStorageTest {
    @Test
    fun `the log collections the events queries read are read at majority, off the primary when asked`() {
        // The client connects on its first call, which these collections never make.
        MongoClients.create("mongodb://localhost:1/?readConcernLevel=local").use { client ->
            val type = AggregateType("shop", "order")
            val primary = MongoEventQueryStorage(client, "wow", "shop").collectionOf(type)
            primary.readConcern.assert().isEqualTo(ReadConcern.MAJORITY)
            primary.namespace.collectionName.assert().isEqualTo("wow_log__shop__order")
            val secondary = MongoEventQueryStorage(
                client,
                "wow",
                "shop",
                readPreference = ReadPreference.secondaryPreferred(),
            ).collectionOf(type)
            secondary.readConcern.assert().isEqualTo(ReadConcern.MAJORITY)
            secondary.readPreference.assert().isEqualTo(ReadPreference.secondaryPreferred())
        }
    }

    @Test
    fun `a query of pinned aggregates is given their one partition by equality, several by membership`() {
        val streams = MongoEventStreams(order) { PARTITIONS }
        val (shared, elsewhere) = idsByPartition().take(2)
        fun keysOf(vararg ids: String): String? = streams.keysOf(TENANT, ids.toList())?.toBsonDocument()?.toJson()
        val one = partitionOf(shared.first())
        val other = partitionOf(elsewhere.first())

        keysOf(shared.first()).assert().isEqualTo("""{"partition": $one}""")
        // Aggregates that share a partition, and one named twice, hold it equal too.
        keysOf(shared[0], shared[1]).assert().isEqualTo("""{"partition": $one}""")
        keysOf(shared.first(), shared.first()).assert().isEqualTo("""{"partition": $one}""")
        keysOf(shared[0], elsewhere[0], shared[1]).assert()
            .isEqualTo("""{"partition": {"${'$'}in": [$one, $other]}}""")
    }

    @Test
    fun `a query of no aggregate, or on a node that does not know the partition count, is given no partition`() {
        MongoEventStreams(order) { PARTITIONS }.keysOf(TENANT, emptyList()).assert().isNull()
        MongoEventStreams(order) { null }.keysOf(TENANT, listOf("o-1")).assert().isNull()
        MongoEventStreams(order) { null }.keysOf(TENANT, emptyList()).assert().isNull()
    }

    @Test
    fun `the streams end a sort with the model's own tie-breakers, never the partition`() {
        // Null leaves them to AdmittedQuery.tieBreakers: an order that holds whatever the log's partition count.
        MongoEventDocuments.tieBreakers.assert().isNull()
        MongoEventStreams(order) { PARTITIONS }.tieBreakers.assert().isNull()
    }

    @Test
    fun `a record projected without tenant_id still renders absent nullable fields as null`() {
        val record = MongoEventDocuments.record(Document("aggregate_id", "o6").append("version", 1))
        listOf("ownerId", "spaceId", "operator", "access").forEach { field ->
            record.has(field).assert().describedAs(field).isTrue()
            record.path(field).isNull.assert().describedAs(field).isTrue()
        }
    }

    @Test
    fun `a storage refuses to fetch less than a document at a time`() {
        MongoClients.create("mongodb://localhost:1/").use { client ->
            listOf(
                { MongoEventQueryStorage(client, "wow", "shop", fetchSize = 0) },
                { MongoSnapshotQueryStorage(client, "wow", "shop", fetchSize = 0) },
            ).forEach { storage ->
                assertThrownBy<IllegalArgumentException> { storage() }.hasMessage("fetchSize must be at least 1.")
            }
        }
    }

    private fun partitionOf(id: String): Int = Partitioner.partitionOf(order.ref(TENANT, id), PARTITIONS)

    /** Aggregate ids grouped by the partition they are in, those of at least two. */
    private fun idsByPartition(): List<List<String>> =
        (1..IDS).map { "o-$it" }.groupBy(::partitionOf).values.filter { it.size >= 2 }

    private companion object {
        const val PARTITIONS = 4
        const val IDS = 100
        const val TENANT = "t1"
        val order = AggregateType("shop", "order")
    }
}
