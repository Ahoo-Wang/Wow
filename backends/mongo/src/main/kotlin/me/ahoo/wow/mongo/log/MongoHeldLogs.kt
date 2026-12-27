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
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.CONTEXT
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITIONS
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITIONS_MARKER
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITIONS_PREFIX
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PREFIX
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REGISTRY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_KEY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TENANT_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.HeldLogsDeniedException
import org.bson.Document
import org.bson.types.Binary
import java.nio.ByteBuffer
import java.util.UUID

/**
 * The logs a MongoDB store holds ([HeldLogs]), read from the registry of log collections, then from the type's
 * collection, whatever partitions its log has: a placeholder and a void are no stream.
 *
 * A type's place is the UUID of its collection, which MongoDB gives it when it creates it: two clients of one database
 * answer the same under any address. A copy has another, unless it is made of the data files or restored with
 * `--preserveUUID`.
 *
 * MongoDB checks a privilege before it looks for a collection, so an account scoped to the snapshots is refused where no
 * log ever was too: by the grant's name.
 */
internal class MongoHeldLogs(
    private val database: MongoDatabase,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
) : HeldLogs {
    override suspend fun placeOf(type: AggregateType): UUID? = dispatcher.mongo {
        val name = MongoNames.of(PREFIX, type.context, type.name)
        val registered = Filters.and(
            Filters.eq(ID, name),
            Filters.eq(CONTEXT, type.context),
            Filters.eq(AGGREGATE, type.name),
        )
        val why = "whether the store holds commits of $type"
        val record = granted(why, "read the registry $REGISTRY", "find on $REGISTRY") {
            database.getCollection(REGISTRY).find(registered).projection(ID_ONLY).first()
        }
        val stream = record?.let {
            granted(why, "read the log collection $name", "find on $name") {
                committed(database.getCollection(name)).find(FIRST_STREAM).projection(ID_ONLY).first()
            }
        }
        stream?.let {
            val here = "the database ${database.name}"
            granted(why, "list the collections of $here", "listCollections on $here") { uuidOf(name) }
        }
    }

    override suspend fun types(): Set<AggregateType> = dispatcher.mongo {
        granted(
            "which aggregate types the store's logs recorded",
            "read the registry $REGISTRY",
            "find on $REGISTRY",
        ) {
            buildSet {
                database.getCollection(REGISTRY).find(RECORDED_TYPE).projection(TYPE_FIELDS).forEach { doc ->
                    val context = doc.getString(CONTEXT)
                    val aggregate = doc.getString(AGGREGATE)
                    if (context != null && aggregate != null) {
                        add(AggregateType(context, aggregate))
                    }
                }
            }
        }
    }

    /**
     * The registry's records of the type's collection and of its log's partition count in one read, then the first stream
     * of another tenant ([firstOutside]): no grant but `find` on the two is asked. A log records its count as it starts,
     * before it commits anything, so one without a count is taken for empty, as one without a collection's record is.
     */
    override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? = dispatcher.mongo {
        val name = MongoNames.of(PREFIX, type.context, type.name)
        val counters = MongoNames.of(PARTITIONS_PREFIX, type.context) + PARTITIONS_MARKER
        val why = "whether the store holds commits of $type outside the tenant $tenant"
        val records = granted(why, "read the registry $REGISTRY", "find on $REGISTRY") {
            database.getCollection(
                REGISTRY
            ).find(Filters.`in`(ID, name, counters)).mapClosing { it.getString(ID) to it }
        }.toMap()
        val registered = records[name]
            ?.let { it.getString(CONTEXT) == type.context && it.getString(AGGREGATE) == type.name }
        val partitions = records[counters]?.getInteger(PARTITIONS)
        if (registered != true || partitions == null) return@mongo null
        granted(why, "read the log collection $name", "find on $name") {
            hinted(name) { firstOutside(committed(database.getCollection(name)), partitions, tenant).first() }
        }?.let { type.ref(it.getString(TENANT_ID), it.getString(AGGREGATE_ID)) }
    }

    /** The count a log of [context] opened here without one takes: [MongoLogPartitions.persisted]. */
    override fun partitionsOf(context: String): Int? = MongoLogPartitions.persisted(database, context)

    /** [read], refusing a missing [REQUEST_KEY] index directly rather than as a transient failure. */
    private inline fun <T> hinted(name: String, read: () -> T): T = try {
        read()
    } catch (failure: MongoException) {
        if (!MongoFailures.isHintRefused(failure)) throw failure
        throw StorageRefusedException(
            "The log collection $name has no index $REQUEST_KEY, which the fixed-tenant start check needs. " +
                "Create the index $REQUEST_KEY on $name (Operate › MongoDB).",
            failure,
        )
    }

    /** [read], its `Unauthorized` refusal to do [what] thrown as the one that names the [grant]. */
    private inline fun <T> granted(why: String, what: String, grant: String, read: () -> T): T = try {
        read()
    } catch (failure: MongoException) {
        if (failure.code != MongoFailures.UNAUTHORIZED) throw failure
        throw HeldLogsDeniedException(
            "This store's account may not $what (${MongoFailures.summaryOf(failure)}), which tells $why. " +
                "Grant the store's account $grant.",
            failure,
        )
    }

    /** The UUID of the collection [name], however its client decodes one (`uuidRepresentation`). */
    private fun uuidOf(name: String): UUID {
        val found = database.listCollections().filter(Filters.eq("name", name)).first()
        return when (val uuid = found?.get("info", Document::class.java)?.get("uuid")) {
            is UUID -> uuid
            is Binary -> ByteBuffer.wrap(uuid.data).let { UUID(it.getLong(), it.getLong()) }
            else -> error("MongoDB gives no UUID of the log collection $name.")
        }
    }

    internal companion object {
        private val FIRST_STREAM = Filters.eq(VERSION, 1)
        private val ID_ONLY = Projections.include(ID)
        private val RECORDED_TYPE = Filters.and(Filters.exists(CONTEXT), Filters.exists(AGGREGATE))
        private val TYPE_FIELDS = Projections.fields(Projections.excludeId(), Projections.include(CONTEXT, AGGREGATE))
        private val REF_FIELDS = Projections.fields(
            Projections.excludeId(),
            Projections.include(TENANT_ID, AGGREGATE_ID)
        )

        /**
         * A stream of [log] in a tenant other than [tenant]: the ranges of the request key `(partition, tenant_id,
         * request_id)` below and above the tenant in each of the [partitions], so what it reads grows with the
         * partitions, not with the log's streams. Every partition is named, for the index to be sought in each, and
         * `request_id` is asked for, for the partial index to serve the query. Because `request_key` holds voided
         * requests too (which have no `version`), a tenant holding only voids examines those void entries; operators
         * can bypass an unfinishable probe with `allow-other-tenants=true`.
         */
        fun firstOutside(log: MongoCollection<Document>, partitions: Int, tenant: String): FindIterable<Document> =
            log.find(
                Filters.and(
                    Filters.`in`(PARTITION, (0 until partitions).toList()),
                    Filters.ne(TENANT_ID, tenant),
                    Filters.exists(REQUEST_ID),
                    Filters.exists(VERSION),
                ),
            ).projection(REF_FIELDS).hintString(REQUEST_KEY).limit(1)
    }
}
