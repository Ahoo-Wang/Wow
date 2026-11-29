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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.bson.Document
import org.junit.jupiter.api.Test

/**
 * #7425, measured on the M5 Max (DO NOT MERGE): a MongoDB snapshot names the declared attributes it holds as null in
 * its marker (`accessNull`), set at every save and unset when there is none, so that it never names an attribute that
 * has a value since; and the test-only backfill marks, in place, the snapshots a store wrote without it.
 */
class MongoAccessNullMarkerTest {
    private val context = MongoLogFixture.newContext("marker")
    private val type = AggregateType(context, "document")
    private val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
        .also { it.createCollection(type.name) }
    private val collection: MongoCollection<Document> = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        .getCollection(MongoSnapshotStore.collectionName(context, type.name))

    private fun snapshot(id: String, version: Int, access: Map<String, Any?>) = SnapshotRecord.of(
        type.ref("tenant", id),
        version,
        "fingerprint",
        "{}",
        firstEventTime = 0,
        lastEventTime = version.toLong(),
        access = access,
    )

    private fun marker(id: String): List<String>? = collection.find(Document("aggregate_id", id)).first()
        ?.getList(MongoSnapshotWrites.ACCESS_NULL, String::class.java)

    @Test
    fun `each save names the declared nulls, and unsets the marker when there is none`(): Unit = runBlocking {
        store.save(snapshot("d-1", 1, mapOf("region" to null, "department" to null, "level" to 2L))).assert().isTrue()
        marker("d-1").assert().containsExactly("department", "region")
        store.save(snapshot("d-1", 2, mapOf("region" to "eu", "department" to null, "level" to 2L))).assert().isTrue()
        marker("d-1").assert().containsExactly("department")
        store.save(snapshot("d-1", 3, mapOf("region" to "eu", "department" to "sales", "level" to 2L)))
            .assert().isTrue()
        marker("d-1").assert().isNull()
        // The access walk's rewrite writes it too.
        store.rewrite(snapshot("d-1", 3, mapOf("region" to "eu", "department" to "sales", "level" to null)))
        marker("d-1").assert().containsExactly("level")
    }

    @Test
    fun `the backfill marks exactly the declared nulls of the snapshots written without the marker`(): Unit =
        runBlocking {
            store.save(snapshot("d-1", 1, mapOf("region" to null, "department" to "sales"))).assert().isTrue()
            store.save(snapshot("d-2", 1, mapOf("region" to "eu", "department" to "hr"))).assert().isTrue()
            store.save(snapshot("d-3", 1, mapOf("department" to null))).assert().isTrue()
            // As a version before the marker wrote them.
            collection.updateMany(Document(), Document("\$unset", Document(MongoSnapshotWrites.ACCESS_NULL, "")))
            listOf("d-1", "d-2", "d-3").map(::marker).assert().containsExactly(null, null, null)
            MongoAccessNullBackfill.backfill(collection).assert().isEqualTo(2L)
            marker("d-1").assert().containsExactly("region")
            marker("d-2").assert().isNull()
            marker("d-3").assert().containsExactly("department")
            // Once marked, nothing more.
            MongoAccessNullBackfill.backfill(collection).assert().isEqualTo(0L)
        }
}

/**
 * #7425, test-only (DO NOT MERGE): gives [MongoSnapshotWrites.ACCESS_NULL], in place and with no replay, to the
 * snapshots a store wrote before the marker, by one pipeline update that names the declared attributes `access` holds
 * as null and writes nothing where there is none. The measurement's probe runs it over data an earlier arm wrote.
 */
object MongoAccessNullBackfill {
    fun backfill(collection: MongoCollection<Document>): Long {
        val names = Document(
            "\$map",
            Document(
                "input",
                Document(
                    "\$filter",
                    Document("input", Document("\$objectToArray", "\$access"))
                        .append("cond", Document("\$eq", listOf("\$\$this.v", null))),
                ),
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
