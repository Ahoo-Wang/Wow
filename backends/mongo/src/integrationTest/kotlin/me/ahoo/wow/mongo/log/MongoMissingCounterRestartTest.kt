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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * #8736: a missing partition counter under surviving entries is a damaged store, never an empty partition starting at
 * sequence 0. Starting a [MongoEventLog] over a missing counter document (or dropped/emptied counter collection) fails
 * fast without recreating the counter at 0, while genuinely empty partitions and fresh starts still succeed.
 */
class MongoMissingCounterRestartTest : MongoLogFixtures() {
    @Test
    fun `start refuses a missing partition counter when its partition still holds streams`(): Unit = runBlocking {
        val log = createLog(context, 1)
        for (version in 1..5) {
            log.append(stream("a-$version", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

        val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(countersCollection(context))
        counters.deleteOne(Filters.eq(MongoEventLog.ID, 0))

        val restarted = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, context, 1)
        val refusal = assertThrows<IllegalStateException> { restarted.createSchema() }
        refusal.message.assert()
            .contains(context)
            .contains("partition 0")
            .contains(collection(context, "aggregate"))
            .contains("sequence 5")
            .contains("refusing to recreate the counter at sequence 0")
        counters.find(Filters.eq(MongoEventLog.ID, 0)).first().assert().isNull()
    }

    @Test
    fun `start refuses a dropped counter collection under surviving entries across multiple partitions`(): Unit =
        runBlocking {
            val ctx = MongoLogFixture.newContext("missing-counters")
            val log = MongoLogFixture.log(4, ctx)
            val order = AggregateType(ctx, "order")
            val ref = order.ref("tenant", "o-1")
            val partition = Partitioner.partitionOf(ref, 4)
            log.append(stream(ref)).assert().isInstanceOf(AppendOutcome.Committed::class.java)

            val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(countersCollection(ctx))
            counters.drop()

            val restarted = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, ctx, 4)
            val refusal = assertThrows<IllegalStateException> { restarted.createSchema() }
            refusal.message.assert()
                .contains(ctx)
                .contains("partition $partition")
                .contains(collection(ctx, "order"))
                .contains("sequence 1")
            counters.countDocuments().assert().isZero()
        }

    @Test
    fun `start refuses a missing counter when the partition holds only a placeholder`(): Unit = runBlocking {
        val ctx = MongoLogFixture.newContext("placeholder-only")
        val log = MongoLogFixture.log(1, ctx)
        val order = AggregateType(ctx, "order")
        // Voiding a request writes no sequence; appending that request allocates sequence 1, collides on the request
        // key, and leaves a failed placeholder at sequence 1 with no committed streams in the partition.
        log.voidRequest(order.ref("tenant", "a"), "req-void")
        log.append(stream("a", 1, requestId = "req-void", aggregate = order)).assert().isEqualTo(AppendOutcome.Voided)

        val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(countersCollection(ctx))
        counters.deleteOne(Filters.eq(MongoEventLog.ID, 0))

        val restarted = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, ctx, 1)
        val refusal = assertThrows<IllegalStateException> { restarted.createSchema() }
        refusal.message.assert()
            .contains(ctx)
            .contains("partition 0")
            .contains(collection(ctx, "order"))
            .contains("sequence 1")
        counters.find(Filters.eq(MongoEventLog.ID, 0)).first().assert().isNull()
    }

    @Test
    fun `start refuses an emptied counter collection under ddl validate and ddl none when entries survive`(): Unit =
        runBlocking {
            val ctx = MongoLogFixture.newContext("validate-empty")
            val log = MongoLogFixture.log(1, ctx)
            log.append(stream("a", 1, aggregate = AggregateType(ctx, "order")))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)

            val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(countersCollection(ctx))
            counters.deleteMany(Filters.empty())

            listOf(Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val restarted = MongoEventLog(
                    MongoLogFixture.client,
                    MongoLogFixture.DATABASE,
                    ctx,
                    1,
                    options = MongoEventLogOptions(ddl = ddl),
                )
                assertThrows<IllegalStateException> { restarted.createSchema() }.message.assert()
                    .contains(ctx)
                    .contains("partition 0")
                    .contains("refusing to recreate the counter at sequence 0")
                counters.countDocuments().assert().isZero()
            }
        }

    @Test
    fun `start recreates a missing counter for a genuinely empty partition while another partition holds entries`(): Unit =
        runBlocking {
            val ctx = MongoLogFixture.newContext("empty-partition")
            val log = MongoLogFixture.log(2, ctx)
            val order = AggregateType(ctx, "order")
            val ref = generateSequence(0) { it + 1 }.map { order.ref("tenant", "o-$it") }
                .first { Partitioner.partitionOf(it, 2) == 0 }
            log.append(stream(ref)).assert().isInstanceOf(AppendOutcome.Committed::class.java)

            // Partition 1 has no entries at all; deleting its counter can be recreated cleanly at sequence 0.
            val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(countersCollection(ctx))
            counters.deleteOne(Filters.eq(MongoEventLog.ID, 1))

            val restarted = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, ctx, 2)
            restarted.createSchema()
            restarted.head(0).assert().isEqualTo(1L)
            restarted.head(1).assert().isNull()
        }
}
