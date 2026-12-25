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

package me.ahoo.wow.mongo.reservation

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.losingFirstMongoWrite
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.tck.reservation.ReservationStoreSpec
import org.bson.Document
import org.junit.jupiter.api.Test

class MongoReservationStoreTest : ReservationStoreSpec() {
    override fun createStore(): ReservationStore = store()

    override fun losingAnswer(lost: () -> Unit): ReservationStore {
        createStore()
        return MongoReservationStore(losingFirstMongoWrite("wow_reservation__", lost), MongoLogFixture.DATABASE)
    }

    private fun store(ddl: Ddl = Ddl.AUTO) =
        MongoReservationStore(MongoLogFixture.client, MongoLogFixture.DATABASE, ddl = ddl)

    private fun names(type: AggregateType) = ReservationScope(type, "t", "names")

    private fun collectionOf(type: AggregateType) = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        .getCollection(MongoNames.of("wow_reservation", type.context, type.name))

    @Test
    fun `a type's collection is created on its first use, once`(): Unit = runBlocking {
        val type = AggregateType(MongoLogFixture.newContext("reservation_first"), "user")
        val scope = names(type)
        store().replace(scope, scope.digestOf("k"), null, "row").assert().isTrue()
        store().read(scope, scope.digestOf("k")).assert().isEqualTo("row")
        // Every operation finds a reservation by its key: no index but the _id's (and the shard key's when sharded).
        collectionOf(type).listIndexes().map { it.getString("name") }.toList()
            .assert().containsExactlyInAnyOrderElementsOf(listOf("_id_") + MongoLogFixture.shardIndexes)
    }

    @Test
    fun `a collection without a format record, or of another format, is refused`() {
        val unrecorded = AggregateType(MongoLogFixture.newContext("reservation_unrecorded"), "user")
        MongoLogFixture.createUnrecorded(MongoNames.of("wow_reservation", unrecorded.context, unrecorded.name))
        assertThrownBy<IllegalStateException> {
            runBlocking { store().read(names(unrecorded), names(unrecorded).digestOf("k")) }
        }
        val newer = AggregateType(MongoLogFixture.newContext("reservation_newer"), "user")
        runBlocking { store().read(names(newer), names(newer).digestOf("k")) }
        MongoLogFixture.bumpFormat(MongoNames.of("wow_reservation", newer.context, newer.name))
        assertThrownBy<IllegalStateException> {
            runBlocking { store().read(names(newer), names(newer).digestOf("k")) }
        }
    }

    /** Documents without the string `reservation` field would otherwise make a held key look free. */
    @Test
    fun `a reservation document without the reservation text is refused as its collection is opened`(): Unit = runBlocking {
        val type = AggregateType(MongoLogFixture.newContext("reservation_invalid"), "user")
        val scope = names(type)
        // A valid reservation document is accepted when a store opens the collection after it.
        store().replace(scope, scope.digestOf("bob"), null, "row").assert().isTrue()
        store().read(scope, scope.digestOf("bob")).assert().isEqualTo("row")

        val collection = collectionOf(type)
        fun held(key: String) = Document("_id", Document("t", "t").append("n", "names").append("k", key))
            .append("tenant_id", "t")
        fun Document.owned() = append("aggregate", Document("tenant_id", "t").append("id", "u-1"))
            .append("expires_at", null).append("holds", emptyList<Document>()).append("version", 1)
        listOf(
            held("alice").append("key", "alice").owned(),
            held(scope.digestOf("alice")).append("key_digest", scope.digestOf("alice")).owned(),
        ).forEach { invalid ->
            collection.deleteMany(Document())
            collection.insertOne(invalid)
            Ddl.entries.forEach { ddl ->
                assertThrownBy<IllegalStateException> {
                    runBlocking { store(ddl).replace(scope, scope.digestOf("alice"), null, "row") }
                }.hasMessageContaining(collection.namespace.collectionName)
                    .hasMessageContaining("reservation")
                    .hasMessageNotContaining("alice").hasMessageNotContaining(scope.digestOf("alice"))
            }
            collection.countDocuments().assert().isEqualTo(1)
        }
    }

    /** One such document beside valid ones, as a restored backup brings: it is refused where it is met. */
    @Test
    fun `a reservation document without the reservation text is refused when it is read, after the collection was opened`():
        Unit = runBlocking {
        val type = AggregateType(MongoLogFixture.newContext("reservation_mixed"), "user")
        val scope = names(type)
        val store = store()
        store.replace(scope, scope.digestOf("bob"), null, "row").assert().isTrue()
        val digest = scope.digestOf("alice")
        collectionOf(type).insertOne(
            Document("_id", Document("t", "t").append("n", "names").append("k", digest))
                .append("tenant_id", "t").append("key_digest", digest).append("version", 1),
        )
        assertThrownBy<IllegalStateException> { runBlocking { store.read(scope, digest) } }
            .hasMessageContaining(collectionOf(type).namespace.collectionName).hasMessageNotContaining(digest)
        // The insert finds the key taken, and never writes over it.
        store.replace(scope, digest, null, "row").assert().isFalse()
        store.read(scope, scope.digestOf("bob")).assert().isEqualTo("row")
    }

    @Test
    fun `a text that looks like a field path or an operator is stored as it is`(): Unit = runBlocking {
        val type = AggregateType("ctx", "\$aggregate")
        val scope = ReservationScope(type, "\$tenant.x", "field-path-" + System.nanoTime())
        val digest = scope.digestOf("\$key")
        store().replace(scope, digest, null, "\$row").assert().isTrue()
        store().replace(scope, digest, "\$row", "\$other.row").assert().isTrue()
        store().read(scope, digest).assert().isEqualTo("\$other.row")
        store().replace(scope, digest, "\$other.row", null).assert().isTrue()
        store().read(scope, digest).assert().isNull()
    }
}
