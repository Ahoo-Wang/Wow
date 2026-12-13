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

import com.mongodb.client.model.Filters
import com.mongodb.client.model.ReplaceOneModel
import com.mongodb.client.model.ReplaceOptions
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_KEY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TENANT_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION_KEY
import org.bson.Document
import org.bson.types.ObjectId

/**
 * The writes of a stream and of a void, which stand on a log collection's unique keys: each the insert of its document,
 * made so that it cannot succeed into a collection without the key (#8171). MongoDB creates a dropped collection again
 * at the next write with `_id` alone, and an insert names no index; so each is an upsert of the whole document that
 * names its key as its hint ([VERSION_KEY] for a stream, [REQUEST_KEY] for a void), which the server refuses when that
 * index does not exist, writing nothing ([me.ahoo.wow.mongo.MongoFailures.isHintRefused]).
 *
 * The filter is the document's `_id` and the key's fields, all equalities, so the hinted plan reads one key at most and
 * a sharded collection's write is routed by its shard key (the partition and `_id`); with no sequence, so it matches no
 * document the log stores (each has one, a void aside, whose `_id` is drawn for it): the upsert always inserts, and a
 * position, a version or a request already taken refuses it on its index by name, as an insert's duplicate key does.
 * A replacement stores its document as it is, its fields in their order after `_id`, so what is stored is what an
 * insert of it stored. It is one `update` command, as an insert was one `insert`: no round trip more, and retried by
 * the driver as an insert is.
 */
internal object MongoLogWrites {
    /** A stream's write at its position, [document] holding its `_id`, partition, tenant, aggregate and version. */
    fun stream(document: Document): ReplaceOneModel<Document> = ReplaceOneModel(
        Filters.and(
            Filters.eq(ID, document[ID]),
            Filters.eq(PARTITION, document[PARTITION]),
            Filters.eq(TENANT_ID, document[TENANT_ID]),
            Filters.eq(AGGREGATE_ID, document[AGGREGATE_ID]),
            Filters.eq(VERSION, document[VERSION]),
            UNSTORED,
        ),
        document,
        STREAM,
    )

    /**
     * A void's write at [id], drawn for it, [document] holding its partition, tenant and request: the `_id` is the
     * filter's, which MongoDB stores first, as the `_id` the driver drew for an insert.
     */
    fun void(id: ObjectId, document: Document): ReplaceOneModel<Document> = ReplaceOneModel(
        Filters.and(
            Filters.eq(ID, id),
            Filters.eq(PARTITION, document[PARTITION]),
            Filters.eq(TENANT_ID, document[TENANT_ID]),
            Filters.eq(REQUEST_ID, document[REQUEST_ID]),
            UNSTORED,
        ),
        document,
        VOID,
    )

    /** What no document the log stores matches: none without a sequence but a void. */
    private val UNSTORED = Filters.exists(SEQUENCE, false)

    /** A stream's options, never changed: an upsert standing on the version key. */
    private val STREAM: ReplaceOptions = ReplaceOptions().upsert(true).hintString(VERSION_KEY)

    /** A void's options, never changed: an upsert standing on the request key. */
    private val VOID: ReplaceOptions = ReplaceOptions().upsert(true).hintString(REQUEST_KEY)
}
