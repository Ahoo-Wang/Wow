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

import com.mongodb.ClientSessionOptions
import com.mongodb.client.ClientSession
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessWalk
import org.bson.BsonDocument
import org.bson.BsonTimestamp
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.types.Decimal128
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A registry document's `access_walk`: a walk read back as written, one that is malformed refused by its field, and
 * whole-record CAS replace.
 */
class MongoAccessWalksTest {
    @Test
    fun `a walk reads back as written, its cursor null too`() {
        val heads = mapOf(1 to 4L, 0 to 9L)
        val walk =
            AccessWalk(
                "region:string",
                epoch = 3,
                heads = heads,
                cursor = "0/1:at",
                walked = 12,
                completed = true,
                crossings = 2
            )
        val type = AggregateType("shop", "order")
        MongoLogAccess.walkOf(MongoLogAccess.documentOf(walk), type).assert().isEqualTo(walk)
        val begun = AccessWalk.first("region:string", mapOf(0 to 0L))
        MongoLogAccess.walkOf(MongoLogAccess.documentOf(begun), type).assert().isEqualTo(begun)
    }

    @Test
    fun `replace matches absence for a first claim and fences subsequent updates on every field`(): Unit =
        runBlocking {
            val type = AggregateType("shop", "order")
            var capturedFilter: Bson? = null
            var matched = 1L
            val walks = mockk<MongoCollection<Document>>(relaxed = true) {
                every { updateOne(any<Bson>(), any<Bson>()) } answers {
                    capturedFilter = firstArg()
                    UpdateResult.acknowledged(matched, matched, null)
                }
            }
            val collections = mockk<MongoLogCollections>(relaxed = true) {
                every { registryOf(type) } returns Filters.eq("_id", "wow_log__shop__order")
            }
            val access = MongoLogAccess(
                mockk(),
                standalone = true,
                Dispatchers.Unconfined,
                collections,
                mockk(relaxed = true),
                walks,
                partitions = 2,
            )

            val first = AccessWalk.first("region:string", mapOf(1 to 2L, 0 to 1L))
            access.replace(type, before = null, after = first).assert().isTrue()
            checkNotNull(capturedFilter).toBsonDocument().toJson().assert()
                .contains("\"access_walk\": null")

            val stepped = first.copy(cursor = "0/3:a-1t", walked = 1)
            access.replace(type, before = first, after = stepped).assert().isTrue()
            val filterJson = checkNotNull(capturedFilter).toBsonDocument().toJson()
            filterJson.assert()
                .contains("\"access_walk.schema\": \"region:string\"")
                .contains("\"access_walk.epoch\": 1")
                .contains("\"access_walk.completed\": false")
                .contains("\"access_walk.cursor\": null")
                .contains("\"access_walk.walked\": 0")
                .contains("\"access_walk.crossings\": 0")

            matched = 0L
            access.replace(type, before = first, after = stepped).assert().isFalse()
        }

    @Test
    fun `walk and claimPoint throw structured format errors naming registry, aggregate type, and missing or malformed field (#11540)`() {
        val type = AggregateType("shop", "order")
        malformedWalkCases().forEach { (problem, malformed) ->
            refusalsOf(malformed).forEach { refusal ->
                refusal.message.assert()
                    .contains("The registry wow_log_aggregate holds a malformed access walk for shop.order")
                    .contains(problem)
                    .contains("remove access_walk from the document so that a node claims a fresh walk")
            }
            assertThrownBy<IllegalStateException> { MongoLogAccess.walkOf(malformed, type) }
                .message()
                .contains("The registry wow_log_aggregate holds a malformed access walk for shop.order: $problem")
        }

        refusalsOf("corrupted").forEach { refusal ->
            refusal.message.assert()
                .contains("The registry wow_log_aggregate holds a malformed access walk for shop.order")
                .contains("access_walk is of type String, not a document")
                .doesNotContain("corrupted")
        }
    }

    private fun malformedWalkCases(): List<Pair<String, Document>> {
        val valid = MongoLogAccess.documentOf(
            AccessWalk(
                schema = "region:string",
                epoch = 2,
                heads = mapOf(0 to 9L),
                cursor = null,
                walked = 3L,
                completed = false,
                crossings = 0,
            ),
        )
        return listOf(
            "access_walk.epoch is missing" to Document(valid).apply { remove("epoch") },
            "access_walk.epoch is missing" to Document(valid).append("epoch", null),
            "access_walk.epoch is of type String" to Document(valid).append("epoch", "two"),
            "access_walk.epoch is 0" to Document(valid).append("epoch", 0),
            "access_walk.epoch is 1.5" to Document(valid).append("epoch", 1.5),
            "access_walk.epoch is NaN" to Document(valid).append("epoch", Double.NaN),
            "access_walk.epoch is 2147483648" to Document(valid).append("epoch", Int.MAX_VALUE + 1L),
            "access_walk.schema is missing" to Document(valid).apply { remove("schema") },
            "access_walk.schema is 1" to Document(valid).append("schema", 1),
            "access_walk.heads is missing" to Document(valid).apply { remove("heads") },
            "access_walk.heads is of type ArrayList" to Document(valid).append("heads", arrayListOf(1L)),
            "access_walk.heads has the key 'bad-partition'" to
                Document(valid).append("heads", Document("bad-partition", 1L)),
            "access_walk.heads has the key '-1'" to Document(valid).append("heads", Document("-1", 1L)),
            // Wow writes 0: a walk read from 00 would match no replace, and never advance.
            "access_walk.heads has the key '00'" to Document(valid).append("heads", Document("00", 1L)),
            "access_walk.heads has its partitions out of order" to
                Document(valid).append("heads", Document("1", 1L).append("0", 9L)),
            "access_walk.heads.0 is of type String" to Document(valid).append("heads", Document("0", "not-a-number")),
            "access_walk.heads.0 is missing" to Document(valid).append("heads", Document("0", null)),
            "access_walk.heads.0 is -5" to Document(valid).append("heads", Document("0", -5L)),
            "access_walk.heads.0 is 9.5" to Document(valid).append("heads", Document("0", 9.5)),
            "access_walk.cursor is 42" to Document(valid).append("cursor", 42),
            "access_walk.walked is missing" to Document(valid).apply { remove("walked") },
            "access_walk.walked is -1" to Document(valid).append("walked", -1L),
            "access_walk.walked is 0.1" to Document(valid).append("walked", Decimal128.parse("0.1")),
            "access_walk.walked is Infinity" to Document(valid).append("walked", Decimal128.POSITIVE_INFINITY),
            "access_walk.completed is missing" to Document(valid).apply { remove("completed") },
            "access_walk.completed is 1" to Document(valid).append("completed", 1),
            "access_walk.crossings is missing" to Document(valid).apply { remove("crossings") },
            "access_walk.crossings is -1" to Document(valid).append("crossings", -1),
            "access_walk.crossings is of type String" to Document(valid).append("crossings", "none"),
        )
    }

    @Test
    fun `a malformed walk's refusal quotes no more than the start of a key (#11540)`() {
        val heads = Document("k".repeat(1_000), 1L)
        val type = AggregateType("shop", "order")
        assertThrownBy<IllegalStateException> {
            MongoLogAccess.walkOf(
                MongoLogAccess.documentOf(AccessWalk.first("s", emptyMap())).append("heads", heads),
                type,
            )
        }.message().contains("'${"k".repeat(32)}'").doesNotContain("k".repeat(33))
    }

    @Test
    fun `numbers a shell wrote as other types read by their values, and no walk recorded reads as null (#11540)`() {
        // The cursor is absent, which reads as null.
        val written = Document("schema", "region:string")
            .append("epoch", 2.0)
            .append("heads", Document("0", 9.0).append("1", Decimal128.parse("4")))
            .append("walked", 3)
            .append("completed", true)
            .append("crossings", 1L)
        val read = AccessWalk("region:string", 2, mapOf(0 to 9L, 1 to 4L), null, 3L, completed = true, crossings = 1)
        readings(Document("access_walk", written)).assert().containsExactly(read, read, read)

        readings(Document("access_walk", null)).assert().containsExactly(null, null, null)
        readings(Document()).assert().containsExactly(null, null, null)
        readings(null).assert().containsExactly(null, null, null)
    }

    /** What each read of a registry document that holds [accessWalk] is refused with. */
    private fun refusalsOf(accessWalk: Any): List<IllegalStateException> =
        readsOf(Document("access_walk", accessWalk)).map { read -> assertThrows<IllegalStateException> { read() } }

    /** What each read of [registered], the type's registry document, answers. */
    private fun readings(registered: Document?): List<AccessWalk?> = readsOf(registered).map { it() }

    /** The three reads of a type's walk from [registered]: alone, and as a claim on a standalone and a replica set. */
    private fun readsOf(registered: Document?): List<() -> AccessWalk?> {
        val type = AggregateType("shop", "order")
        val found = mockk<FindIterable<Document>> {
            every { projection(any()) } returns this
            every { first() } returns registered
        }
        val walks = mockk<MongoCollection<Document>> {
            every { withReadConcern(any()) } returns this
            every { find(any<Bson>()) } returns found
            every { find(any<ClientSession>(), any<Bson>()) } returns found
        }
        val collections = mockk<MongoLogCollections> {
            every { registryOf(type) } returns Filters.eq("_id", "wow_log__shop__order")
        }
        val session = mockk<ClientSession>(relaxed = true) {
            every { clusterTime } returns BsonDocument()
            every { operationTime } returns BsonTimestamp(1, 0)
        }
        val client = mockk<MongoClient> {
            every { startSession(any<ClientSessionOptions>()) } returns session
        }

        fun accessOf(standalone: Boolean) =
            MongoLogAccess(client, standalone, Dispatchers.Unconfined, collections, mockk(), walks, partitions = 1)
        return listOf(
            { runBlocking { accessOf(standalone = true).walk(type) } },
            { runBlocking { accessOf(standalone = true).claimPoint(type).first } },
            { runBlocking { accessOf(standalone = false).claimPoint(type).first } },
        )
    }
}
