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

import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.json.WowJson
import org.bson.BsonDocument
import org.bson.BsonDocumentWrapper
import org.bson.Document
import org.bson.codecs.DocumentCodec
import tools.jackson.core.JacksonException
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.InvalidTypeIdException

/**
 * A schedule's rule as the MongoDB stores keep it: the sub-document Wow's JSON writes it as, `{type,...
 * }` (`{type: "after", millis: 600000}`). The timers and the snapshots write it alike.
 */
internal object MongoRules {
    /** [rule] as its sub-document. */
    fun document(rule: ScheduleRule): Document = Document(WowJson.mapper.convertValue(rule, MAP))

    /** [rule] as its BSON sub-document, its values as [document] gives them. */
    fun bson(rule: ScheduleRule): BsonDocument = BsonDocumentWrapper(document(rule), DOCUMENT_CODEC)

    /** The rule [document] holds. */
    fun of(document: Document): ScheduleRule = reader.convertValue(document, ScheduleRule::class.java)

    /**
     * The field and value of a stored rule that [failure] says this version cannot read, for WARN logs without quoting
     * raw rule text: a later version's rule type (`<prefix>.type`), an unknown enumeration value (`<prefix>.misfire`),
     * or the exception's simple name.
     */
    fun unreadableForWarning(failure: JacksonException, prefix: String): Pair<String, String> = when (failure) {
        is InvalidTypeIdException -> "$prefix.type" to failure.typeId.toString()
        is InvalidFormatException -> {
            val path = failure.path.joinToString(".") { it.propertyName ?: "${it.index}" }
            val field = if (path.isEmpty()) prefix else "$prefix.$path"
            val value = if (failure.targetType?.isEnum == true) "${failure.value}" else failure.javaClass.simpleName
            field to value
        }
        else -> prefix to failure.javaClass.simpleName
    }

    private val reader = WowJson.readerBuilder().build()

    private val DOCUMENT_CODEC = DocumentCodec()

    @Suppress("UNCHECKED_CAST")
    private val MAP: Class<Map<String, Any?>> = Map::class.java as Class<Map<String, Any?>>
}
