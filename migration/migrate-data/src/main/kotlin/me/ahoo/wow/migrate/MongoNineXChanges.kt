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
import org.bson.Document

/** [NineXEventSource.changedSince] over a 9.x event stream [collection]. */
internal class MongoNineXChanges(private val collection: MongoCollection<Document>) {
    /**
     * The changes of [context]'s instances since [from], those [excludes] names left out unread. A commit time that is
     * no number is not before [from], so its stream is one of them, and is refused by its name when it is read.
     */
    fun since(
        context: String,
        from: Long,
        excludes: (NineXAggregateId) -> Boolean
    ): Map<NineXAggregateId, NineXChange> =
        collection.aggregate(
            listOf(
                Aggregates.match(
                    Filters.and(Filters.eq(CONTEXT_NAME, context), Filters.not(Filters.lt(CREATE_TIME, from))),
                ),
                Document("\$group", CHANGE),
            ),
        ).allowDiskUse(true).mapNotNull { group ->
            val instance = group.get(ID, Document::class.java)
            val id = NineXAggregateId(
                instance.getString(AGGREGATE_ID).orEmpty(),
                instance.getString(TENANT_ID).orEmpty(),
            )
            if (excludes(id)) null else id to changeOf(id, group)
        }.toMap()

    private fun changeOf(id: NineXAggregateId, group: Document): NineXChange {
        val last = NineXBson.toNode(group["last"])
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
