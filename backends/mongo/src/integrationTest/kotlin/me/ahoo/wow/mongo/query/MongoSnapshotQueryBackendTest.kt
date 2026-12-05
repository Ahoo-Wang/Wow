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

import com.mongodb.client.model.Indexes
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.query.tck.SnapshotDateBucketCases.Companion.GAP_MID_UNIT
import me.ahoo.wow.query.tck.SnapshotDateBucketCases.Companion.GAP_START
import me.ahoo.wow.query.tck.SnapshotMatrixCases.Companion.SEARCH_UNDER_OR_REFUSED
import me.ahoo.wow.spi.snapshot.SnapshotRecord

/** The query backend contract against MongoDB: each test's fresh context is a fresh snapshot collection. */
class MongoSnapshotQueryBackendTest : QueryBackendSpec() {
    override val matrixColumn: String = "mongo"

    /**
     * The snapshots, in a collection with a text index on `state.name`, as an operator gives one (MongoDB searches only
     * where a collection has one, and grants `FULL_TEXT_TERMS` from it): the search cases and the matrix's search rows
     * run on MongoDB's `$text` rather than being refused for want of an index.
     */
    override suspend fun store(snapshots: List<SnapshotRecord>) {
        val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
        store.createCollection(type.name)
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoSnapshotStore.collectionName(type.context, type.name))
            .createIndex(Indexes.text("state.name"))
        snapshots.forEach { store.save(it) }
    }

    // MongoDB's time zone offsets are whole minutes: Africa/Monrovia's -00:44:30 reads as -00:44, so its buckets on the
    // day of its 1972 change start 30 seconds off, and those of the gap at the minute the change skipped to.
    override val semanticDivergences: Set<String> = setOf(GAP_START, GAP_MID_UNIT, SEARCH_UNDER_OR_REFUSED)

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
        MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context).binding(type)!!
}
