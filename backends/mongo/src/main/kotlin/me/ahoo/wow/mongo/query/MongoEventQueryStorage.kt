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

import com.mongodb.ReadPreference
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoAccess
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoLogDocuments
import me.ahoo.wow.mongo.log.committed
import me.ahoo.wow.query.backend.CachedQueryBindings
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.log.Partitioner
import org.bson.Document
import org.bson.conversions.Bson
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * The `events` query storage of one bounded context on MongoDB: the [MongoSnapshotQueryBackend] of
 * each of its aggregate types over that aggregate's own log collection (`wow_log__<ctx>__<agg>`), which
 * `MongoEventLog` appends to, its documents read as streams ([MongoEventDocuments]), with the facts of
 * [MongoEventStorageAdapter]. One record per stream, as stored.
 *
 * The log is the write store: its indexes are `(partition, aggregate_id, tenant_id, version)`,
 * `(partition, tenant_id, request_id)`, `(partition, sequence)` and those of the access attributes, partial on the
 * streams ([MongoQueryIndexes.planLog]). A query that pins its tenant and aggregates is given their partitions, by
 * the log's own partition function over the log's partition count ([partitions]), so it reads the version key; a
 * query under an access policy uses its attributes' indexes, and any other scans the aggregate type's collection. The entry's budget bounds it (`maxTimeMS`, sizes, the count limit). [readPreference] moves the reads
 * off the primary (`secondaryPreferred`, say), at the cost of reading a little behind the appends; the primary's by
 * default. An analytics-heavy deployment serves the model from Elasticsearch (`query.events.store`), whose sink
 * indexes the streams.
 */
@InternalWowApi
class MongoEventQueryStorage @JvmOverloads constructor(
    client: MongoClient,
    databaseName: String,
    val context: String,
    /** How many documents a streamed list fetches at a time. */
    private val fetchSize: Int = MongoSnapshotQueryBackend.DEFAULT_FETCH_SIZE,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    private val readPreference: ReadPreference? = null,
    /** The partition count of the context's log, when this node has it open; without it no query is given partitions. */
    private val partitions: () -> Int? = { null },
) : CachedQueryBindings<AggregateType>({ it }) {
    init {
        MongoSnapshotQueryBackend.requireFetchSize(fetchSize)
    }

    private val database = MongoDatabases.plainDocuments(client.getDatabase(databaseName))

    /** The log collection of [aggregateName]. */
    fun collection(aggregateName: String): String = MongoNames.of(MongoEventLog.PREFIX, context, aggregateName)

    /**
     * The log collection [type]'s queries read: what a majority has committed, as every reader of the log reads it
     * ([committed]), so a query never shows a stream a failover rolls back; then off the primary when [readPreference]
     * says so. The snapshots' queries keep the client's read concern ([MongoSnapshotQueryStorage]).
     */
    internal fun collectionOf(type: AggregateType): MongoCollection<Document> =
        committed(database.getCollection(collection(type.name)))
            .let { collection -> readPreference?.let(collection::withReadPreference) ?: collection }

    override fun createBinding(key: AggregateType): QueryBackendBinding<MongoSnapshotQueryBackend> {
        require(key.context == context) { "$key is not in context $context." }
        return QueryBackendBinding(
            MongoSnapshotQueryBackend(
                QueryModelRef.Events(key),
                collectionOf(key),
                fetchSize,
                dispatcher,
                MongoEventStreams(key, partitions),
            ),
            MongoEventStorageAdapter,
        )
    }
}

/**
 * A stream document `MongoEventLog` writes, as the `events` model reads it: each system field
 * of a stream a top-level field under its stored name ([PHYSICAL]), the operator the document `{id, tenant_id,
 * acted_elsewhere}` or absent, the access attributes the document `access` or absent when not stamped,
 * and the events the array `events`, each `{name, revision, body}`, as a record names them. The position, append id,
 * causation, headers, key changes and transport are never part of a record.
 *
 * Its [tieBreakers] stay null, so a list or an offset page ends its sort with the admitted model's
 * ([me.ahoo.wow.query.admission.AdmittedQuery.tieBreakers]): `(aggregate_id, version)` under a pinned tenant,
 * `(tenant_id, aggregate_id, version)` otherwise. They do not lead with `partition`, though every index of the
 * collection does: a partition is a hash of the aggregate modulo the log's partition count, so an order led by it would
 * change with that count and differ from the other backends'. A query across partitions may sort in memory for the
 * model's order; one of a single pinned aggregate need not ([MongoEventStreams]).
 */
internal object MongoEventDocuments : MongoQueryDocuments {
    /** The stored name of each top-level field of a stream record, in the record's order. */
    private val PHYSICAL: Map<String, String> = linkedMapOf(
        EventStreamFields.AGGREGATE_ID to "aggregate_id",
        EventStreamFields.TENANT_ID to "tenant_id",
        EventStreamFields.VERSION to "version",
        EventStreamFields.COMMIT_TIME to "commit_time",
        EventStreamFields.COMMAND_ID to "command_id",
        EventStreamFields.REQUEST_ID to "request_id",
        EventStreamFields.COMMAND_TYPE to "command_type",
        EventStreamFields.OWNER_ID to "owner_id",
        EventStreamFields.SPACE_ID to "space_id",
        EventStreamFields.OPERATOR to "operator",
        EventStreamFields.ACCESS to "access",
        EventStreamFields.EVENTS to "events",
    )
    private val LOGICAL: Map<String, String> = PHYSICAL.entries.associate { (logical, physical) -> physical to logical }

    /** The streams of a log collection, not its placeholders or the voids of requests, which have no version. */
    override val scope: Bson = Filters.exists("version")

    private val ABSENT_AS_NULL = setOf(
        EventStreamFields.OWNER_ID,
        EventStreamFields.SPACE_ID,
        EventStreamFields.OPERATOR,
        EventStreamFields.ACCESS,
    )
    private val nodes: JsonNodeFactory = JsonNodeFactory.instance

    /**
     * The log's own fields of a stream: its position, the ids of the append that wrote it and of its command's source
     * commit, causation, headers, the keys
     * its commit reserved and released, the version and the tenant-scoped keys of its access attributes, and its
     * transport bytes.
     */
    override val unread: List<String> = listOf(
        MongoEventLog.PARTITION,
        MongoEventLog.SEQUENCE,
        MongoLogDocuments.APPEND_ID,
        MongoLogDocuments.SOURCE_APPEND_ID,
        MongoEventLog.CAUSATION,
        MongoEventLog.HEADERS,
        MongoEventLog.KEY_CHANGES,
        MongoEventLog.ACCESS_VERSION,
        MongoEventLog.ACCESS_AS_OF_EPOCH,
        MongoEventLog.ACCESS_KEY,
        MongoEventLog.TRANSPORT,
    )

    private val LOGICAL_OPERATORS: Set<String> = setOf(EventStreamFields.OPERATOR)
    private val PHYSICAL_OPERATORS: Set<String> = setOf(MongoEventLog.OPERATOR)

    // The log stores an event's data under `body`, as the model names it: a path below it needs no translation.
    override fun physical(path: QueryPathTemplate): QueryPathTemplate =
        renamePath(path, PHYSICAL, LOGICAL_OPERATORS, MongoOperators.PHYSICAL)

    override fun logical(path: QueryPathTemplate): QueryPathTemplate =
        renamePath(path, LOGICAL, PHYSICAL_OPERATORS, MongoOperators.LOGICAL)

    override fun record(document: Document): ObjectNode = nodes.objectNode().apply {
        PHYSICAL.forEach { (logical, physical) ->
            if (!document.containsKey(physical)) {
                // A stream of an anonymous caller stores no operator, one not stamped no access attributes, one
                // without an owner or a space neither. One the query does not project is taken out after it.
                if (logical in ABSENT_AS_NULL) putNull(logical)
                return@forEach
            }
            when (logical) {
                EventStreamFields.EVENTS -> {
                    val events = putArray(logical)
                    document.getList(physical, Document::class.java).forEach { event ->
                        events.addObject()
                            .put(EventFields.NAME, event.getString(EventFields.NAME))
                            .put(EventFields.REVISION, event.getInteger(EventFields.REVISION))
                            .set(EventFields.BODY, ExactBson.node(event[MongoEventLog.BODY]))
                    }
                }
                EventStreamFields.OPERATOR ->
                    set(logical, MongoOperators.record(document.get(physical, Document::class.java)))
                EventStreamFields.ACCESS -> {
                    val access = checkNotNull(document.get(physical, Document::class.java))
                    set(logical, ExactBson.node(MongoAccess.restored(access)))
                }
                else -> set(logical, ExactBson.node(document[physical]))
            }
        }
    }
}

/**
 * The streams of one aggregate type's log collection: [MongoEventDocuments], and the partition a stream of a pinned
 * aggregate is in, which leads every index of the collection.
 *
 * A query of one pinned aggregate holds the first three keys of `version_key` (`partition, aggregate_id, tenant_id,
 * version`) equal to a value each, so what is left of the index's order is the version's: the tie-breakers
 * `(aggregate_id, version)`, and a sort by the version, read it forward or backward with no sort in memory (#10716).
 */
internal class MongoEventStreams(
    private val type: AggregateType,
    private val partitions: () -> Int?,
) : MongoQueryDocuments by MongoEventDocuments {
    /**
     * The partitions of [tenantId]'s aggregates [aggregateIds]: an equality when they share one, a membership when they
     * do not. Null when no aggregate is pinned, or when this node does not know the log's partition count.
     */
    override fun keysOf(tenantId: String, aggregateIds: Collection<String>): Bson? {
        if (aggregateIds.isEmpty()) return null
        val count = partitions() ?: return null
        val pinned = aggregateIds.map { Partitioner.partitionOf(type.ref(tenantId, it), count) }.distinct()
        return if (pinned.size == 1) {
            Filters.eq(MongoEventLog.PARTITION, pinned.single())
        } else {
            Filters.`in`(MongoEventLog.PARTITION, pinned)
        }
    }
}

/**
 * What a log collection proves about an `events` query model, for the collection `MongoEventLog` creates: each logical
 * path bound to its document path ([MongoEventDocuments.physical]), compiled as a snapshot collection's facts are
 * ([MongoQuerySchemaAdapter.facts]).
 */
internal object MongoEventStorageAdapter : QueryStorageAdapter {
    override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts =
        MongoQuerySchemaAdapter.facts(logicalSchema, emptyList(), documents = MongoEventDocuments)
}
