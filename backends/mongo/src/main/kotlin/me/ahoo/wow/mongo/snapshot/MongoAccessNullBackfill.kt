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

package me.ahoo.wow.mongo.snapshot

import com.mongodb.client.MongoCollection
import me.ahoo.wow.spi.access.AccessValues
import org.bson.Document

/**
 * In-place backfill of [MongoSnapshotWrites.ACCESS_NULL] for snapshots written before this version (#7425): one
 * aggregation-pipeline `updateMany` over documents lacking `accessNull` that computes the sorted list of declared
 * attributes held as explicit `null` in `access` (excluding built-ins) and omits the field when none exist.
 *
 * A second pass still scans the 90–99% of snapshots with no declared null (they never hold `accessNull`), so callers
 * gate this pass behind the `nulls_marked` done-flag on `wow_snapshot_table` ([MongoSnapshotTables]).
 */
internal object MongoAccessNullBackfill {
    private val BUILT_INS = listOf(AccessValues.OWNER, AccessValues.SPACE)

    /** Marks every snapshot in [collection] lacking `accessNull` that holds one or more declared nulls; returns modified count. */
    fun backfill(collection: MongoCollection<Document>): Long {
        val cond = Document(
            "\$and",
            listOf(
                Document("\$eq", listOf("\$\$this.v", null)),
                Document("\$not", listOf(Document("\$in", listOf("\$\$this.k", BUILT_INS)))),
            ),
        )
        val entries = Document("\$objectToArray", Document("\$ifNull", listOf("\$access", Document())))
        val names = Document(
            "\$map",
            Document(
                "input",
                Document("\$filter", Document("input", entries).append("cond", cond)),
            ).append("in", "\$\$this.k"),
        )
        val sorted = Document("\$sortArray", Document("input", names).append("sortBy", 1))
        val some = Document("\$gt", listOf(Document("\$size", "\$\$n"), 0))
        val marker = Document(
            "\$let",
            Document("vars", Document("n", sorted))
                .append("in", Document("\$cond", listOf(some, "\$\$n", "\$\$REMOVE"))),
        )
        return collection.updateMany(
            Document(MongoSnapshotWrites.ACCESS_NULL, Document("\$exists", false)),
            listOf(Document("\$set", Document(MongoSnapshotWrites.ACCESS_NULL, marker))),
        ).modifiedCount
    }
}
