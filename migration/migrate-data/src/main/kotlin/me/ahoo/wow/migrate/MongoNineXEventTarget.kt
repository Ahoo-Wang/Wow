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

package me.ahoo.wow.migrate

import com.mongodb.ErrorCategory
import com.mongodb.MongoBulkWriteException
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.InsertManyOptions
import me.ahoo.wow.migrate.NineXBson.bsonOf
import me.ahoo.wow.migrate.NineXMongoFields.AGGREGATE_ID
import me.ahoo.wow.migrate.NineXMongoFields.AGGREGATE_NAME
import me.ahoo.wow.migrate.NineXMongoFields.BODY
import me.ahoo.wow.migrate.NineXMongoFields.BODY_TYPE
import me.ahoo.wow.migrate.NineXMongoFields.COMMAND_ID
import me.ahoo.wow.migrate.NineXMongoFields.CONTEXT_NAME
import me.ahoo.wow.migrate.NineXMongoFields.CREATE_TIME
import me.ahoo.wow.migrate.NineXMongoFields.EVENT_NAME
import me.ahoo.wow.migrate.NineXMongoFields.EVENT_REVISION
import me.ahoo.wow.migrate.NineXMongoFields.HEADER
import me.ahoo.wow.migrate.NineXMongoFields.ID
import me.ahoo.wow.migrate.NineXMongoFields.TENANT_ID
import me.ahoo.wow.migrate.NineXMongoFields.VERSION
import me.ahoo.wow.mongo.MongoDatabases
import org.bson.Document
import java.util.concurrent.ConcurrentHashMap

/**
 * The 9.x MongoDB event store of [database] written as 9.x's `MongoEventStore` writes it: one document per stream in
 * `<aggregateName>_event_stream`, the stream's id as `_id`, its event count as `size`, each event with the `bodyType`
 * 9.x recorded for its name and revision (9.x resolves an event's class by its name first, so a type it never stored
 * keeps the event's name), decimals as `Decimal128` so they read back exact.
 *
 * A stream is written only into a collection that has 9.x's unique `(aggregateId, version)` index, which 9.x's schema
 * initializer creates: the index is what makes a stream the store already holds a duplicate instead of a second copy.
 */
internal class MongoNineXEventTarget(database: MongoDatabase) : NineXEventTarget {
    private val database: MongoDatabase = MongoDatabases.plainDocuments(database)
    private val bodyTypes = ConcurrentHashMap<NineXAggregate, Map<NineXEventType, String?>>()
    private val indexed = ConcurrentHashMap.newKeySet<NineXAggregate>()

    override fun stored(
        aggregate: NineXAggregate,
        keys: Collection<NineXStreamKey>,
    ): Map<NineXStreamKey, NineXStoredStream> {
        if (keys.isEmpty()) {
            return emptyMap()
        }
        val filter = Filters.or(
            keys.map { Filters.and(Filters.eq(AGGREGATE_ID, it.aggregateId), Filters.eq(VERSION, it.version)) }
        )
        return collectionOf(aggregate).find(filter)
            .projection(
                Document(AGGREGATE_ID, 1).append(VERSION, 1).append(TENANT_ID, 1).append(COMMAND_ID, 1)
                    .append(CONTEXT_NAME, 1),
            )
            .cursor()
            .use { cursor -> cursor.asSequence().associate(::storedOf) }
    }

    private fun storedOf(document: Document): Pair<NineXStreamKey, NineXStoredStream> {
        val subject = "9.x stream ${document[ID]}"
        document.requireTextTenant(subject)
        val node = nodeOf(document)
        val aggregateId = node.optionalText(AGGREGATE_ID, subject)?.takeIf { it.isNotBlank() }
            ?: throw MigrationException("$subject has no $AGGREGATE_ID.")
        val version = node.requiredInt(VERSION, subject)
        val tenantId = node.optionalText(TENANT_ID, subject).orEmpty()
        val commandId = node.optionalText(COMMAND_ID, subject).orEmpty()
        val context = node.optionalText(CONTEXT_NAME, subject)
        return NineXStreamKey(aggregateId, version) to NineXStoredStream(tenantId, commandId, context)
    }

    override fun insert(aggregate: NineXAggregate, streams: List<NineXStream>): Set<NineXStreamKey> {
        if (streams.isEmpty()) {
            return emptySet()
        }
        requireUniqueIndex(aggregate)
        val types = bodyTypes.computeIfAbsent(aggregate, ::bodyTypesOf)
        return try {
            collectionOf(
                aggregate
            ).insertMany(streams.map { documentOf(it, types) }, InsertManyOptions().ordered(false))
            emptySet()
        } catch (failure: MongoBulkWriteException) {
            if (failure.writeConcernError != null) {
                throw failure
            }
            val duplicates = failure.writeErrors.filter { ErrorCategory.fromErrorCode(it.code) == ErrorCategory.DUPLICATE_KEY }
            if (duplicates.size != failure.writeErrors.size) {
                throw failure
            }
            duplicates.map {
                streams[it.index].let { stream ->
                    NineXStreamKey(
                        stream.aggregateId.id,
                        stream.version
                    )
                }
            }.toSet()
        }
    }

    private fun requireUniqueIndex(aggregate: NineXAggregate) {
        if (aggregate in indexed) {
            return
        }
        val collection = collectionOf(aggregate)
        val unique = collection.listIndexes().any(MongoNineXIndexes::isUniqueVersions)
        if (!unique) {
            throw MigrationException(
                "The 9.x collection ${collection.namespace.collectionName} has no unique (aggregateId, version) index, " +
                    "which 9.x creates at its start: start 9.x once, or create it with " +
                    "db.getCollection(\"${collection.namespace.collectionName}\").createIndex(" +
                    "{ $AGGREGATE_ID: 1, $VERSION: 1 }, { unique: true }), then export again.",
            )
        }
        indexed += aggregate
    }

    override fun revisionsOf(aggregate: NineXAggregate, name: String): List<String> =
        bodyTypes.computeIfAbsent(aggregate, ::bodyTypesOf).keys.filter { it.name == name }.map { it.revision }

    override fun count(aggregate: NineXAggregate, excluded: Set<String>): Long = collectionOf(aggregate).countDocuments(
        Filters.and(Filters.eq(CONTEXT_NAME, aggregate.context), butOf(excluded)),
    )

    /** The `bodyType` 9.x last recorded for each event name and revision of [aggregate]; null when that is no text. */
    private fun bodyTypesOf(aggregate: NineXAggregate): Map<NineXEventType, String?> {
        val type = Document("name", "\$$BODY.$EVENT_NAME").append("revision", "\$$BODY.$EVENT_REVISION")
        val groups = collectionOf(aggregate).aggregate(
            listOf(
                Document("\$match", Document(CONTEXT_NAME, aggregate.context)),
                Document("\$match", Document("\$expr", Document("\$isArray", "\$$BODY"))),
                Document("\$unwind", "\$$BODY"),
                Document("\$group", Document("_id", type).append(BODY_TYPE, Document("\$last", "\$$BODY.$BODY_TYPE"))),
            ),
        )
        // An event without a revision is of the default one, as another group may be: a group with a type comes last.
        return groups.sortedBy { it.textOrNull(BODY_TYPE) != null }
            .associate { it.get("_id", Document::class.java).eventType() to it.textOrNull(BODY_TYPE) }
    }

    private fun documentOf(stream: NineXStream, types: Map<NineXEventType, String?>): Document = Document(ID, stream.id)
        .append(CONTEXT_NAME, stream.aggregate.context)
        .append(AGGREGATE_NAME, stream.aggregate.name)
        .append(HEADER, Document(stream.header))
        .append(AGGREGATE_ID, stream.aggregateId.id)
        .append(TENANT_ID, stream.aggregateId.tenantId)
        .append("ownerId", stream.ownerId)
        .append("spaceId", stream.spaceId)
        .append(COMMAND_ID, stream.commandId)
        .append("requestId", stream.requestId)
        .append(VERSION, stream.version)
        .append(
            BODY,
            stream.events.map { event ->
                Document("id", event.id)
                    .append(EVENT_NAME, event.name)
                    .append(EVENT_REVISION, event.revision)
                    .append(BODY_TYPE, types[NineXEventType(event.name, event.revision)] ?: event.name)
                    .append(
                        BODY,
                        bsonOf(
                            event.body,
                            context = "${stream.aggregate} ${stream.aggregateId} v${stream.version} " +
                                "event ${event.name}@${event.revision}",
                        ),
                    )
            },
        )
        .append(CREATE_TIME, stream.createTime)
        .append("size", stream.events.size)

    private fun collectionOf(aggregate: NineXAggregate): MongoCollection<Document> =
        database.getCollection(aggregate.name + MongoNineXEventSource.SUFFIX)
}
