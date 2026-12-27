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
import com.mongodb.MongoWriteException
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.FORMAT
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITIONS
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITIONS_MARKER
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITIONS_PREFIX
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REGISTRY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Partitioner
import org.bson.Document

/**
 * Partition counter discovery and initialization for a [MongoEventLog]: reads the persisted partition count of a
 * context's log without writing ([persisted]), and creates or verifies the partition counters at startup
 * ([ensureCounters]).
 */
internal object MongoLogPartitions {
    /**
     * The partition count [context]'s log in [database] was created with: the one the registry records, else, for a
     * log without that record, the one its counters have. Null when there is no log yet, and when what is persisted
     * is no valid count or the store's account may not read it: [ensureCounters] then refuses the start, naming the
     * cause. Any other failure is thrown, so that a log out of reach is not taken for a new one. It writes nothing.
     */
    fun persisted(database: MongoDatabase, context: String): Int? {
        val countersName = MongoNames.of(PARTITIONS_PREFIX, context)
        return try {
            val marker = database.getCollection(REGISTRY)
                .find(Filters.eq(ID, "$countersName$PARTITIONS_MARKER"))
                .first()
            if (marker == null) {
                counted(database.getCollection(countersName))
            } else {
                (marker[PARTITIONS] as? Int)?.takeIf(Partitioner::isValidPartitions)
            }
        } catch (failure: MongoException) {
            if (failure.code != MongoFailures.UNAUTHORIZED) throw failure
            null
        }
    }

    /** The count [counters] cover, from 0 to the last; null for none, for an id of no partition, or no valid count. */
    private fun counted(counters: MongoCollection<Document>): Int? {
        val ids = counters.find().projection(Projections.include(ID)).mapClosing { it[ID] }
        val valid = ids.filterIsInstance<Int>().filter { it in 0 until Partitioner.SLOTS }
        if (valid.isEmpty() || valid.size != ids.size) return null
        return (valid.max() + 1).takeIf(Partitioner::isValidPartitions)
    }

    /**
     * Creates the partition counters of [context] when missing; refuses a missing counter whose partition still has
     * entries ([MongoLogCollections.checkNoSurvivingEntries]), another partition count, or a log of another format
     * ([MongoFormat]).
     */
    fun ensureCounters(
        database: MongoDatabase,
        counters: MongoCollection<Document>,
        countersName: String,
        context: String,
        partitions: Int,
        ddl: Ddl,
        collections: MongoLogCollections,
    ) {
        MongoFormat.checkRecorded(database, countersName, FORMAT)
        MongoFormat.checkRecorded(database, REGISTRY, FORMAT)
        val existingIds = counters.find().projection(Projections.include(ID))
            .mapTo(HashSet()) { it.getInteger(ID) }
        val missing = (0 until partitions).filter { it !in existingIds }
        // Tell a damaged log apart from a fresh or smaller one before writing or raising a missing-format ddl refusal
        // (#8736, #11102, #11108). A healthy log whose counters and partition-count marker exist never lists the catalog.
        val recordedCount = if (existingIds.isEmpty()) {
            collections.checkNoSurvivingEntries(counters)
            null
        } else {
            collections.recordedPartitionsOrNull().also { marker ->
                val top = if (marker == null) maxOf(partitions, existingIds.max() + 1) else partitions
                val gaps = if (top == partitions) missing else (0 until top).filter { it !in existingIds }
                if (marker != null || top == partitions || gaps.isNotEmpty()) {
                    collections.checkNoSurvivingEntries(counters, gaps, beyond = top.takeIf { marker == null })
                }
            }
        }
        MongoFormat.claim(database, countersName, FORMAT, ddl)
        MongoFormat.claim(database, REGISTRY, FORMAT, ddl)
        // Every step is idempotent, so nodes creating a new log at once all succeed. The partition count
        // is recorded before any counter, so a node that finds counters also finds the count the log was created with
        // and refuses another one before it adds a counter.
        val count = if (existingIds.isNotEmpty()) existingIds.max() + 1 else partitions
        val recorded = recordedCount ?: if (count != partitions) count else collections.recordedPartitions(count)
        check(recorded == partitions) {
            "The log of $context has $recorded partitions, not $partitions: changing it is a repartition."
        }
        missing.forEach { createCounter(counters, it) }
        val existing = counters.countDocuments()
        check(existing == partitions.toLong()) {
            "The log of $context has $existing partitions, not $partitions: changing it is a repartition."
        }
    }

    /** Creates the counter of [partition] at sequence 0 unless it exists; a concurrent insert wins. */
    private fun createCounter(counters: MongoCollection<Document>, partition: Int) {
        try {
            counters.updateOne(
                Filters.eq(ID, partition),
                Updates.setOnInsert(SEQUENCE, 0L),
                UpdateOptions().upsert(true),
            )
        } catch (raced: MongoWriteException) {
            if (!raced.isDuplicateKey()) {
                throw raced
            }
        }
    }
}
