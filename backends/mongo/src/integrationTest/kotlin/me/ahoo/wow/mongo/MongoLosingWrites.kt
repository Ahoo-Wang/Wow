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

import com.mongodb.MongoSocketReadException
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.WriteModel
import com.mongodb.client.result.DeleteResult
import com.mongodb.client.result.InsertOneResult
import com.mongodb.client.result.UpdateResult
import me.ahoo.wow.mongo.log.MongoLogFixture
import org.bson.Document
import org.bson.codecs.configuration.CodecRegistry
import org.bson.conversions.Bson
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [real] whose first write to a collection whose name starts with [collectionPrefix] lands on MongoDB and then fails
 * as a dropped socket before the reply is read, calling [lost]: what the TCK's `losingAnswer` asks for on row stores
 * (`FailureLedger`, `ReservationStore`, `TimerStore`).
 */
internal fun losingFirstMongoWrite(
    collectionPrefix: String,
    lost: () -> Unit,
    real: MongoClient = MongoLogFixture.client,
): MongoClient {
    val first = AtomicBoolean(true)
    fun loseOnce() {
        if (first.compareAndSet(true, false)) {
            lost()
            throw MongoSocketReadException("the reply was lost", ServerAddress(), IOException("connection reset"))
        }
    }
    return object : MongoClient by real {
        override fun getDatabase(databaseName: String): MongoDatabase =
            LosingDatabase(real.getDatabase(databaseName), collectionPrefix, ::loseOnce)
    }
}

private class LosingDatabase(
    private val real: MongoDatabase,
    private val prefix: String,
    private val loseOnce: () -> Unit,
) : MongoDatabase by real {
    override fun withCodecRegistry(codecRegistry: CodecRegistry): MongoDatabase =
        LosingDatabase(real.withCodecRegistry(codecRegistry), prefix, loseOnce)

    override fun withTimeout(timeout: Long, timeUnit: TimeUnit): MongoDatabase =
        LosingDatabase(real.withTimeout(timeout, timeUnit), prefix, loseOnce)

    override fun withWriteConcern(writeConcern: WriteConcern): MongoDatabase =
        LosingDatabase(real.withWriteConcern(writeConcern), prefix, loseOnce)

    override fun withReadPreference(readPreference: ReadPreference): MongoDatabase =
        LosingDatabase(real.withReadPreference(readPreference), prefix, loseOnce)

    override fun getCollection(collectionName: String): MongoCollection<Document> {
        val collection = real.getCollection(collectionName)
        return if (collectionName.startsWith(prefix)) LosingCollection(collection, loseOnce) else collection
    }
}

private class LosingCollection(
    private val real: MongoCollection<Document>,
    private val loseOnce: () -> Unit,
) : MongoCollection<Document> by real {
    override fun withWriteConcern(writeConcern: WriteConcern) =
        LosingCollection(real.withWriteConcern(writeConcern), loseOnce)

    override fun withReadConcern(readConcern: ReadConcern) =
        LosingCollection(real.withReadConcern(readConcern), loseOnce)

    override fun withReadPreference(readPreference: ReadPreference) =
        LosingCollection(real.withReadPreference(readPreference), loseOnce)

    override fun withTimeout(timeout: Long, timeUnit: TimeUnit) =
        LosingCollection(real.withTimeout(timeout, timeUnit), loseOnce)

    override fun insertOne(document: Document): InsertOneResult = real.insertOne(document).also { loseOnce() }

    override fun updateOne(filter: Bson, update: Bson): UpdateResult = real.updateOne(
        filter,
        update
    ).also { loseOnce() }

    override fun updateOne(filter: Bson, update: Bson, updateOptions: UpdateOptions): UpdateResult =
        real.updateOne(filter, update, updateOptions).also { loseOnce() }

    override fun updateOne(filter: Bson, update: List<Bson>): UpdateResult =
        real.updateOne(filter, update).also { loseOnce() }

    override fun updateOne(filter: Bson, update: List<Bson>, updateOptions: UpdateOptions): UpdateResult =
        real.updateOne(filter, update, updateOptions).also { loseOnce() }

    override fun deleteOne(filter: Bson): DeleteResult = real.deleteOne(filter).also { loseOnce() }

    override fun bulkWrite(requests: List<WriteModel<out Document>>, options: BulkWriteOptions): BulkWriteResult =
        real.bulkWrite(requests, options).also { loseOnce() }
}
