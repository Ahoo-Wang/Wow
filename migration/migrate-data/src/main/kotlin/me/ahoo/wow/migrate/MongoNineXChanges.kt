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

import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Filters
import me.ahoo.wow.migrate.NineXMongoFields.AGGREGATE_ID
import me.ahoo.wow.migrate.NineXMongoFields.COMMAND_ID
import me.ahoo.wow.migrate.NineXMongoFields.CONTEXT_NAME
import me.ahoo.wow.migrate.NineXMongoFields.CREATE_TIME
import me.ahoo.wow.migrate.NineXMongoFields.ID
import me.ahoo.wow.migrate.NineXMongoFields.TENANT_ID
import me.ahoo.wow.migrate.NineXMongoFields.VERSION
import org.bson.BsonType
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.types.ObjectId
import tools.jackson.databind.JsonNode

/** The streams committed at or after [from], or after [after] when it is given, up to [until]'s commit time. */
internal fun commitRange(from: Long, after: NineXPosition?, until: NineXPosition?): Bson = Filters.and(
    after?.let {
        val tie = Filters.and(Filters.eq(CREATE_TIME, it.createTime), Filters.gt(ID, it.streamId))
        Filters.or(Filters.gt(CREATE_TIME, it.createTime), tie)
    } ?: Filters.gte(CREATE_TIME, from),
    until?.let { Filters.lte(CREATE_TIME, it.createTime) } ?: Filters.empty(),
)

/** The streams whose commit time is a finite number, which a range by commit time can hold. */
internal val PLACED: Bson =
    Filters.and(Filters.gte(CREATE_TIME, Double.NEGATIVE_INFINITY), Filters.lt(CREATE_TIME, Double.POSITIVE_INFINITY))

/**
 * The others: MongoDB compares a number with numbers alone. It holds an array by its members, so one with an old number
 * is not found unless another member is a current one or an infinity: a query for arrays would read the whole collection.
 */
private val UNTIMED: Bson = Filters.or(
    Filters.not(Filters.gte(CREATE_TIME, Double.NEGATIVE_INFINITY)),
    Filters.`in`(CREATE_TIME, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY),
)

/**
 * The streams [commitRange] can pass over ([NineXEventSource.unplaced]): those [UNTIMED], and those whose id is no text,
 * which no id of a position is compared with.
 */
internal val UNPLACED: Bson = Filters.or(UNTIMED, NO_TEXT_ID)

/**
 * [document], a 9.x stream or a part of one, as JSON. An id that is no text, but for the one mongosh gives, or a value
 * that has no JSON is refused by the stream's name.
 */
internal fun nodeOf(document: Document): JsonNode =
    nodeOf(document, "9.x stream ${textOf(document[ID], ID, "A 9.x stream", allowObjectId = true)}")

/** [value] as JSON; a BSON type without JSON is refused naming [subject]. */
internal fun nodeOf(value: Any?, subject: String): JsonNode = try {
    NineXBson.toNode(value)
} catch (unsupported: MigrationException) {
    throw MigrationException("$subject: ${unsupported.message}")
}

/**
 * The id [value] at [field] of [subject], empty for none; any other type is refused. An `ObjectId` is taken only when
 * [allowObjectId] is true: `_id` and `aggregateId` may hold one mongosh made, while a `tenantId` never reads as one
 * ([toStream]).
 */
private fun textOf(value: Any?, field: String, subject: String, allowObjectId: Boolean): String = when {
    value == null -> ""
    value is String -> value
    allowObjectId && value is ObjectId -> value.toHexString()
    else -> throw MigrationException(
        "$subject has the $field $value (${value.javaClass.simpleName}), no text, as 9.x writes it: correct it in the " +
            "9.x store.",
    )
}

/**
 * Every document but those whose aggregate id, at [field], is one of the [excluded], each as [NineXStream.parse] reads
 * it: an id that is no text, or none at all, is the empty one, and one mongosh made is its hexadecimal text.
 */
internal fun butOf(excluded: Set<String>, field: String = AGGREGATE_ID): Bson {
    val ids = excluded + excluded.mapNotNull(String::objectIdOrNull)
    return when {
        excluded.isEmpty() -> Filters.empty()
        "" in excluded -> Filters.and(
            Filters.or(Filters.gt(field, ""), Filters.type(field, BsonType.OBJECT_ID)),
            Filters.nin(field, ids),
        )
        else -> Filters.nin(field, ids)
    }
}

/** [NineXEventSource.changedSince] over a 9.x event stream [collection]. */
internal class MongoNineXChanges(private val collection: MongoCollection<Document>) {
    /** The changes of [context]'s instances since [from], and those [UNTIMED], but the [excluded] ids'. */
    fun since(context: String, from: Long, excluded: Set<String>): Map<NineXAggregateId, NineXChange> =
        collection.aggregate(
            listOf(
                Aggregates.match(
                    Filters.and(
                        Filters.eq(CONTEXT_NAME, context),
                        Filters.or(Filters.gte(CREATE_TIME, from), UNTIMED),
                        butOf(excluded),
                    ),
                ),
                Document("\$group", CHANGE),
            ),
        ).allowDiskUse(true).associate { group ->
            val instance = group.get(ID, Document::class.java)
            val subject = "9.x stream ${group.get("last", Document::class.java)[ID]}"
            val id = NineXAggregateId(
                textOf(instance[AGGREGATE_ID], AGGREGATE_ID, subject, allowObjectId = true),
                textOf(instance[TENANT_ID], TENANT_ID, subject, allowObjectId = false),
            )
            id to changeOf(id, group)
        }

    private fun changeOf(id: NineXAggregateId, group: Document): NineXChange {
        val last = nodeOf(group.get("last", Document::class.java))
        val stream = last.required(ID).asString()
        val subject = "9.x stream $stream"
        return NineXChange(
            // From the first when the lowest is no whole number: the import reads it, and refuses it by its name.
            fromVersion = NineXBson.toNode(group["first"]).wholeOrNull()?.toInt() ?: 1,
            streams = (group["streams"] as Number).toLong(),
            latest = LatestStream(
                id = stream,
                aggregateId = id,
                commandId = last.requiredField(COMMAND_ID, subject).asString(),
                version = last.requiredInt(VERSION, subject),
                createTime = last.requiredLong(CREATE_TIME, subject),
            ),
        )
    }

    private companion object {
        /** An instance's changes: documents compare by their first field, so the greatest is the latest version's. */
        val CHANGE: Document = Document(
            ID,
            Document(AGGREGATE_ID, "\$$AGGREGATE_ID").append(TENANT_ID, "\$$TENANT_ID"),
        ).append("streams", Document("\$sum", 1)).append("first", Document("\$min", "\$$VERSION")).append(
            "last",
            Document("\$max", Document(listOf(VERSION, ID, COMMAND_ID, CREATE_TIME).associateWith { "\$$it" })),
        )
    }
}
