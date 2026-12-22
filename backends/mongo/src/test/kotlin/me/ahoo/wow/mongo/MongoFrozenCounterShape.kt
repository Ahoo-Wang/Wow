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

package me.ahoo.wow.mongo

import com.mongodb.client.MongoCollection
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.DB
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.extendedJson
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.findIterableOf
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.mockClientWithCollections
import me.ahoo.wow.mongo.log.AppendDeadline
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.log.MongoSequencer
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import org.bson.conversions.Bson

/**
 * The partition counter as [MongoFrozenShapeGuardTest] holds it: what a log of one partition writes to its counter as it
 * starts, and what the first reservation of a block adds.
 */
internal object MongoFrozenCounterShape {
    fun capture(context: String, aggregate: String): Map<String, Any?> {
        var created: Pair<Bson, Bson>? = null
        var reserved: Pair<Bson, List<Bson>>? = null
        val counters = mockk<MongoCollection<Document>>(relaxed = true) {
            every { withTimeout(any(), any()) } returns this
            every { find() } returns findIterableOf(emptyList())
            every { countDocuments() } returns 1L
            every { updateOne(any<Bson>(), any<Bson>(), any<UpdateOptions>()) } answers {
                created = firstArg<Bson>() to secondArg<Bson>()
                UpdateResult.acknowledged(0L, 0L, null)
            }
            every { findOneAndUpdate(any<Bson>(), any<List<Bson>>(), any<FindOneAndUpdateOptions>()) } answers {
                reserved = firstArg<Bson>() to secondArg<List<Bson>>()
                Document(MongoEventLog.SEQUENCE, MongoEventLog.BLOCK)
            }
        }
        val registry = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } answers {
                val marker = firstArg<Bson>().toBsonDocument().getString("_id", null)
                findIterableOf(listOfNotNull(marker?.let { Document(MongoEventLog.PARTITIONS, 1) }))
            }
        }
        val (client, _) = mockClientWithCollections(
            mapOf(
                MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context) to counters,
                MongoEventLog.REGISTRY to registry,
            ),
        )
        MongoEventLog(
            client = client,
            databaseName = DB,
            context = context,
            partitions = 1,
            dispatcher = Dispatchers.Unconfined,
            options = MongoEventLogOptions(ddl = Ddl.NONE, sharding = MongoSharding.NONE),
        ).createSchema()
        val collection = MongoNames.of(MongoEventLog.PREFIX, context, aggregate)
        MongoSequencer(counters, "node-1", MongoEventLog.BLOCK, partitions = 1).allocate(
            partition = 0,
            collection = collection,
            after = 0L,
            exact = false,
            deadline = AppendDeadline(5_000L),
        ) { listOf(collection) }
        val (createFilter, createUpdate) = checkNotNull(created)
        val (reserveFilter, reservePipeline) = checkNotNull(reserved)
        return linkedMapOf(
            "create_filter" to extendedJson(createFilter),
            "create_update" to extendedJson(createUpdate),
            "reserve_filter" to extendedJson(reserveFilter),
            "reserve_pipeline" to reservePipeline.map(::extendedJson),
        )
    }
}
