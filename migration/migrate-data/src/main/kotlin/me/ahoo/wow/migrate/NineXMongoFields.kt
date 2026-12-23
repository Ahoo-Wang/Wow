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

import com.mongodb.client.model.Filters
import org.bson.Document
import org.bson.conversions.Bson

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

/**
 * The stream this document of an event stream collection holds ([NineXStream.parse]). A tenant is refused by its type in
 * the store: one that only becomes a text as JSON, an `ObjectId` say, is not the one the walk reads its streams by.
 */
internal fun Document.toStream(): NineXStream {
    get(NineXMongoFields.TENANT_ID)?.takeUnless { it is String }?.let {
        val shown = RefusedIds.shown("$it (${it.javaClass.simpleName})")
        throw noText("9.x stream ${get(NineXMongoFields.ID)}", NineXMongoFields.TENANT_ID, shown)
    }
    return NineXStream.parse(NineXBson.toNode(this))
}
