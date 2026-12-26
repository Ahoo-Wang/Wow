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
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Sorts
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.types.Binary
import org.bson.types.ObjectId
import org.bson.types.Symbol

/**
 * The fields of a 9.x MongoDB event-store document as 9.x's `wow-mongo` writes them, those the tool names in more
 * than one place: an event stream's (`<aggregate>_event_stream`, [MongoNineXEventSource], [MongoNineXEventTarget],
 * [MongoNineXInventory]) with the fields of each event in its [BODY], and those its snapshot (`<aggregate>_snapshot`,
 * [MongoNineXSnapshotSource]) shares. A pipeline names a field from these (`"\$$CONTEXT_NAME"`), as the
 * documents are written.
 */
internal object NineXMongoFields {
    const val ID = "_id"
    const val CONTEXT_NAME = "contextName"
    const val AGGREGATE_NAME = "aggregateName"
    const val AGGREGATE_ID = "aggregateId"
    const val TENANT_ID = "tenantId"
    const val OWNER_ID = "ownerId"
    const val VERSION = "version"
    const val CREATE_TIME = "createTime"
    const val COMMAND_ID = "commandId"
    const val HEADER = "header"
    const val BODY = "body"
    const val BODY_TYPE = "bodyType"

    /** An event's name, in [BODY]. */
    const val EVENT_NAME = "name"

    /** An event's revision, in [BODY]. */
    const val EVENT_REVISION = "revision"

    /** The streams of the empty tenant, as the walk reads them ([tenant]): of none, or of one that is no text. */
    val NO_TENANT: Bson = Filters.or(
        Filters.eq(TENANT_ID, ""),
        Filters.expr(Document("\$ne", listOf(Document("\$type", "\$$TENANT_ID"), "string"))),
    )

    /** The streams of a tenant that is a text and not blank: a pattern matches the members of an array too. */
    val A_TENANT: Bson = Filters.and(
        Filters.regex(TENANT_ID, "\\S"),
        Filters.not(Filters.type(TENANT_ID, "array")),
    )
}

/**
 * The text at [field], null when it holds none or a value of another type, on which the driver's own `getString` throws
 * without a word of the document. What counts or walks the streams goes on so; [toStream] refuses such a one by its name.
 */
internal fun Document.textOrNull(field: String): String? = get(field) as? String

/** The tenant at [field], the empty one when it is none or no text ([textOrNull]). */
internal fun Document.tenant(field: String = NineXMongoFields.TENANT_ID): String = textOrNull(field).orEmpty()

/** The event type a group is of, by its name and revision; of an empty name, which no map names, when that is no text. */
internal fun Document.eventType(): NineXEventType = NineXEventType(
    textOrNull(NineXMongoFields.EVENT_NAME).orEmpty(),
    textOrNull(NineXMongoFields.EVENT_REVISION) ?: NineXStream.DEFAULT_REVISION,
)

/** Documents whose `_id` is no text, which a text range (`$gte: ""`) never matches. */
internal val NO_TEXT_ID: Bson = Filters.not(Filters.gte(NineXMongoFields.ID, ""))

/**
 * Pages [this] matching [filter] in ascending text `_id` order after [after], up to [limit] text documents; on the
 * first page (`after == null`), every document matching [filter] whose `_id` is no text is read first so none is
 * skipped by MongoDB's BSON type bracketing.
 */
internal fun <T> MongoCollection<Document>.page(
    filter: Bson,
    after: String?,
    limit: Int,
    fields: Bson? = null,
    read: (Document) -> T,
): List<T> {
    val strays = if (after != null) {
        emptyList()
    } else {
        find(Filters.and(filter, NO_TEXT_ID)).let { fields?.let(it::projection) ?: it }.map(read).toList()
    }
    val texts = Filters.and(
        filter,
        after?.let { Filters.gt(NineXMongoFields.ID, it) } ?: Filters.gte(NineXMongoFields.ID, ""),
    )
    val paged = find(texts).let { fields?.let(it::projection) ?: it }
        .sort(Sorts.ascending(NineXMongoFields.ID))
        .limit(limit)
        .map(read)
        .toList()
    return strays + paged
}

/** The `ObjectId` whose lowercase hex is [this], or null when [this] is not a canonical `ObjectId` hex string. */
internal fun String.objectIdOrNull(): ObjectId? =
    takeIf(ObjectId::isValid)?.let(::ObjectId)?.takeIf { it.toHexString() == this }

/** A readable rendering of a raw BSON [value] for error messages (binary values render as JSON, not `Binary@...`). */
internal fun bsonShown(value: Any?): String = when (value) {
    null -> "null"
    is Binary -> RefusedIds.shown(Document("v", value).toJson().removeSurrounding("{\"v\": ", "}"))
    is Symbol -> RefusedIds.shown(value.symbol)
    else -> RefusedIds.shown(value.toString())
}

/** Refuses a `tenantId` that is present and not a BSON string (an `ObjectId` would turn into text as JSON). */
internal fun Document.requireTextTenant(subject: String) {
    get(NineXMongoFields.TENANT_ID)?.takeUnless { it is String }?.let {
        val shown = "${bsonShown(it)} (${it.javaClass.simpleName})"
        throw noText(subject, NineXMongoFields.TENANT_ID, shown)
    }
}

/**
 * The stream this document of an event stream collection holds ([NineXStream.parse]). A tenant is refused by its type in
 * the store: one that only becomes a text as JSON, an `ObjectId` say, is not the one the walk reads its streams by.
 */
internal fun Document.toStream(): NineXStream {
    requireTextTenant("9.x stream ${get(NineXMongoFields.ID)}")
    return NineXStream.parse(nodeOf(this))
}

/**
 * The snapshot this document of a snapshot collection holds ([NineXSnapshot.parse]). Its `_id` and `tenantId` are
 * refused by their BSON types in the store so an `ObjectId` or number never hides as JSON text or vanishes.
 */
internal fun Document.toSnapshot(): NineXSnapshot {
    val raw = get(NineXMongoFields.ID)
    val id = raw as? String ?: throw noText(
        "9.x snapshot ${bsonShown(raw)}",
        NineXMongoFields.ID,
        "${bsonShown(raw)} (${raw?.javaClass?.simpleName ?: "null"})",
    )
    val subject = "9.x snapshot $id"
    requireTextTenant(subject)
    return NineXSnapshot.parse(nodeOf(this, subject))
}
