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

import com.mongodb.MongoException
import com.mongodb.MongoSocketReadTimeoutException
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.InsertManyOptions
import com.mongodb.client.model.ReplaceOneModel
import com.mongodb.client.model.ReplaceOptions
import com.mongodb.client.model.WriteModel
import com.mongodb.client.result.InsertManyResult
import com.mongodb.client.result.InsertOneResult
import com.mongodb.client.result.UpdateResult
import me.ahoo.wow.mongo.MongoFailures
import org.bson.Document
import org.bson.conversions.Bson
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The fixture's client whose log collections run each insert through [insert], given the document and the real
 * insert to call or not: a fault injected where a stream or a placeholder is written. A stream's or a void's write, an
 * upsert of its document ([MongoLogWrites]), goes through [insert] too, and a group's bulk write through [many]. [find] is called before each
 * read of a log collection by a filter, [reserve] before each reservation of a block in the partition counters, and
 * [record] before each insert of a record into the log's or the timers' registry: each throws to fail it. [slowed]
 * gives the filter such a read sends, to which a test adds a wait on the server (a `$where` that sleeps). [majority]
 * gives the filter a majority read of a log collection sends (`readConcern: majority`, its `committed` handle): a
 * test narrows it to hide a document the primary holds, as a majority that does not hold it yet would. [real] is the
 * client faulted: the fixture's, or one that counts its commands.
 */
internal fun faulty(
    many: (List<Document>, (List<Document>) -> Unit) -> Unit = { documents, insert -> insert(documents) },
    find: (Bson) -> Unit = {},
    slowed: (Bson) -> Bson = { it },
    reserve: () -> Unit = {},
    record: (Document) -> Unit = {},
    majority: (Bson) -> Bson = { it },
    real: MongoClient = MongoLogFixture.client,
    insert: (Document, () -> Unit) -> Unit = { _, write -> write() },
): MongoClient {
    val faults = Faults(insert, many, find, slowed, reserve, record, majority)
    return object : MongoClient by real {
        override fun getDatabase(databaseName: String): MongoDatabase =
            FaultyDatabase(real.getDatabase(databaseName), faults)
    }
}

private class Faults(
    val insert: (Document, () -> Unit) -> Unit,
    val many: (List<Document>, (List<Document>) -> Unit) -> Unit,
    val find: (Bson) -> Unit,
    val slowed: (Bson) -> Bson,
    val reserve: () -> Unit,
    val record: (Document) -> Unit,
    val majority: (Bson) -> Bson,
)

/**
 * A database whose aggregate log collections are [Faulty] and whose partition counters are [FaultyCounters], also once
 * it is given a timeout, a write concern or a read preference (`MongoDatabases.of` gives all three).
 */
private class FaultyDatabase(private val real: MongoDatabase, private val faults: Faults) : MongoDatabase by real {
    override fun withTimeout(timeout: Long, timeUnit: TimeUnit): MongoDatabase =
        FaultyDatabase(real.withTimeout(timeout, timeUnit), faults)

    override fun withWriteConcern(writeConcern: WriteConcern): MongoDatabase =
        FaultyDatabase(real.withWriteConcern(writeConcern), faults)

    override fun withReadPreference(readPreference: ReadPreference): MongoDatabase =
        FaultyDatabase(real.withReadPreference(readPreference), faults)

    override fun getCollection(collectionName: String): MongoCollection<Document> {
        val collection = real.getCollection(collectionName)
        return when {
            collectionName in REGISTRIES -> FaultyRegistry(collection, faults)
            collectionName.startsWith("wow_log_partition__") -> FaultyCounters(collection, faults)
            collectionName.startsWith("wow_log__") -> Faulty(collection, faults)
            else -> collection
        }
    }
}

/** A log collection; [majority] when its reads are `readConcern: majority`, whose filters [Faults.majority] narrows. */
private class Faulty(
    private val real: MongoCollection<Document>,
    private val faults: Faults,
    private val majority: Boolean = false,
) : MongoCollection<Document> by real {
    override fun withWriteConcern(writeConcern: WriteConcern) =
        Faulty(real.withWriteConcern(writeConcern), faults, majority)

    override fun withReadConcern(readConcern: ReadConcern) =
        Faulty(real.withReadConcern(readConcern), faults, readConcern == ReadConcern.MAJORITY)

    override fun withReadPreference(readPreference: ReadPreference) =
        Faulty(real.withReadPreference(readPreference), faults, majority)

    override fun withTimeout(timeout: Long, timeUnit: TimeUnit) =
        Faulty(real.withTimeout(timeout, timeUnit), faults, majority)

    override fun insertMany(documents: List<Document>, options: InsertManyOptions): InsertManyResult {
        var result: InsertManyResult? = null
        faults.many(documents) { written -> result = real.insertMany(written, options) }
        return result ?: throw MongoSocketReadTimeoutException("no reply", ServerAddress(), IOException("timed out"))
    }

    override fun insertOne(document: Document): InsertOneResult {
        var result: InsertOneResult? = null
        faults.insert(document) { result = real.insertOne(document) }
        return result ?: throw MongoSocketReadTimeoutException("no reply", ServerAddress(), IOException("timed out"))
    }

    /** A stream's or a void's write ([MongoLogWrites]), faulted as an insert of its document is. */
    override fun replaceOne(filter: Bson, replacement: Document, options: ReplaceOptions): UpdateResult {
        var result: UpdateResult? = null
        faults.insert(replacement) { result = real.replaceOne(filter, replacement, options) }
        return result ?: throw MongoSocketReadTimeoutException("no reply", ServerAddress(), IOException("timed out"))
    }

    /** A group's writes ([MongoLogWrites]), faulted as an `insertMany` of their documents is. */
    override fun bulkWrite(
        requests: List<WriteModel<out Document>>,
        options: BulkWriteOptions,
    ): BulkWriteResult {
        @Suppress("UNCHECKED_CAST") // The log's bulk writes are its streams' replacements alone.
        val byDocument = requests.associateBy { (it as ReplaceOneModel<Document>).replacement }
        var result: BulkWriteResult? = null
        faults.many(byDocument.keys.toList()) { written ->
            result = real.bulkWrite(written.map { checkNotNull(byDocument[it]) }, options)
        }
        return result ?: throw MongoSocketReadTimeoutException("no reply", ServerAddress(), IOException("timed out"))
    }

    override fun find(filter: Bson): FindIterable<Document> {
        faults.find(filter)
        return real.find(faults.slowed(if (majority) faults.majority(filter) else filter))
    }
}

/** The partition counters, whose block reservations (a pipeline `findOneAndUpdate`) go through [Faults.reserve]. */
private class FaultyCounters(
    private val real: MongoCollection<Document>,
    private val faults: Faults,
) : MongoCollection<Document> by real {
    override fun withWriteConcern(writeConcern: WriteConcern) =
        FaultyCounters(real.withWriteConcern(writeConcern), faults)

    override fun withReadConcern(readConcern: ReadConcern) = FaultyCounters(real.withReadConcern(readConcern), faults)

    override fun withTimeout(timeout: Long, timeUnit: TimeUnit) =
        FaultyCounters(real.withTimeout(timeout, timeUnit), faults)

    override fun findOneAndUpdate(filter: Bson, update: List<Bson>, options: FindOneAndUpdateOptions): Document? {
        faults.reserve()
        return real.findOneAndUpdate(filter, update, options)
    }
}

/** The log's and the timers' registries, whose records' inserts go through [Faults.record] first: it throws to fail one. */
private class FaultyRegistry(
    private val real: MongoCollection<Document>,
    private val faults: Faults,
) : MongoCollection<Document> by real {
    override fun withWriteConcern(
        writeConcern: WriteConcern
    ) = FaultyRegistry(real.withWriteConcern(writeConcern), faults)

    override fun withReadConcern(readConcern: ReadConcern) = FaultyRegistry(real.withReadConcern(readConcern), faults)

    override fun withTimeout(timeout: Long, timeUnit: TimeUnit) = FaultyRegistry(
        real.withTimeout(timeout, timeUnit),
        faults
    )

    override fun insertOne(document: Document): InsertOneResult {
        faults.record(document)
        return real.insertOne(document)
    }
}

private val REGISTRIES = setOf("wow_log_aggregate", "wow_timer_aggregate")

/**
 * A server's refusal of an attempt it says wrote nothing (labelled `NoWritesPerformed`): an append throws it, where a
 * refusal that may hide an applied attempt is unknown (#8079).
 */
internal fun wroteNothing(): MongoException =
    MongoException(QUOTA_EXCEEDED, "refused").apply { addLabel(MongoFailures.NO_WRITES_PERFORMED) }

/** A server error the driver does not take as a write of unknown outcome. */
private const val QUOTA_EXCEEDED = 12_501
