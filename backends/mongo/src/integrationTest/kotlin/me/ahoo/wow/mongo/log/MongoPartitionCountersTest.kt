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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.unwritten
import me.ahoo.wow.spi.log.AppendOutcome
import org.bson.Document
import org.junit.jupiter.api.Test

/** The counter document of a partition: what it holds, and that a partition without it takes no stream. */
class MongoPartitionCountersTest : MongoLogFixtures() {
    @Test
    fun `a counter holds its partition's sequence, and its open blocks once one was reserved`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val log = MongoLogFixture.log(2, context)
        val counters = counters(context)
        counters.find().sort(Document("_id", 1)).toList().assert().containsExactly(
            Document("_id", 0).append("sequence", 0L),
            Document("_id", 1).append("sequence", 0L),
        )
        val committed = log.append(stream("a", 1, aggregate = AggregateType(context, "order")))
        val partition = (committed as AppendOutcome.Committed).position.partition
        counters.find(Filters.eq("_id", partition)).first()!!.keys.assert()
            .containsExactlyInAnyOrder("_id", "sequence", "blocks")
    }

    /**
     * A node appends from its open block without reading the counter, so the block is sealed first: then its next
     * insert meets a taken position, and the sequence it needs instead comes from the counter alone.
     */
    @Test
    fun `an append to a partition without its counter commits nothing once its open block is sealed`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val log = MongoLogFixture.log(1, context, listOf(order.name))
            log.append(stream("held", 1, aggregate = order)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val other = SealNode(MongoLogFixture.client, context, "other")
            other.placeholders.seal(0, other.blocks().single())
            counters(context).deleteOne(Filters.eq("_id", 0))

            // The first is sent once, into the sealed block, so nothing after it calls it unwritable; the block given
            // up, the others are never sent.
            (log.append(stream("held", 2, aggregate = order)) as AppendOutcome.Unknown)
                .cause.message.assert().contains("Partition 0 has no counter")
            log.append(stream("alone", 1, aggregate = order)).unwritten<IllegalStateException>()
                .message.assert().contains("Partition 0 has no counter")
            log.appendAll(group(context, "a", "b")).assert().hasSize(2).allSatisfy {
                it.unwritten<IllegalStateException>().message.assert().contains("Partition 0 has no counter")
            }

            log.read(order.ref("tenant", "held")).toList().map { it.version }.assert().containsExactly(1)
            MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection(context, "order"))
                .countDocuments(Filters.exists(MongoEventLog.AGGREGATE_ID)).assert().isOne()
            counters(context).countDocuments().assert().isZero()
        }

    private fun counters(context: String) =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(countersCollection(context))
}
