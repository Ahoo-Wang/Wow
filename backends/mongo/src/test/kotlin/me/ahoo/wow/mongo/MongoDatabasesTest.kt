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

import com.mongodb.DBRef
import com.mongodb.MongoClientSettings
import com.mongodb.ReadPreference
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClients
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.query.MongoEventQueryStorage
import me.ahoo.wow.mongo.query.MongoSnapshotQueryStorage
import org.bson.BsonArray
import org.bson.BsonDocument
import org.bson.Document
import org.bson.RawBsonDocument
import org.bson.UuidRepresentation
import org.bson.codecs.BsonArrayCodec
import org.bson.codecs.BsonDocumentCodec
import org.bson.codecs.configuration.CodecRegistry
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/** The database handle every store reads and writes through: the client's defaults cannot weaken it. */
class MongoDatabasesTest {
    private fun roundTrip(registry: CodecRegistry, bodyJson: String): Document {
        val envelope = Document("body", ExactBson.document(bodyJson))
        val codec = registry.get(Document::class.java)
        return RawBsonDocument(envelope, codec).decode(codec)
    }

    @Test
    fun `a store's handle reads the primary and writes to a majority, whatever the client's defaults`() {
        // No server is needed: the client connects lazily, and only the handle's settings are read.
        MongoClients.create("mongodb://localhost:1/?readPreference=secondaryPreferred&w=1").use { client ->
            client.getDatabase("wow").readPreference.assert().isEqualTo(ReadPreference.secondaryPreferred())
            val database = MongoDatabases.of(client, "wow")
            database.readPreference.assert().isEqualTo(ReadPreference.primary())
            database.writeConcern.assert().isEqualTo(WriteConcern.MAJORITY)
            database.getCollection("wow_log").readPreference.assert().isEqualTo(ReadPreference.primary())
        }
    }

    @Test
    fun `plainDocuments keeps the database's read preference, write concern, BsonValue codecs and UUID representation`() {
        val settings = MongoClientSettings.builder()
            .uuidRepresentation(UuidRepresentation.STANDARD)
            .readPreference(ReadPreference.secondaryPreferred())
            .writeConcern(WriteConcern.W1)
            .build()
        MongoClients.create(settings).use { client ->
            val plain = MongoDatabases.plainDocuments(client.getDatabase("wow"))
            plain.readPreference.assert().isEqualTo(ReadPreference.secondaryPreferred())
            plain.writeConcern.assert().isEqualTo(WriteConcern.W1)
            plain.codecRegistry.get(BsonDocument::class.java).assert().isInstanceOf(BsonDocumentCodec::class.java)
            plain.codecRegistry.get(BsonArray::class.java).assert().isInstanceOf(BsonArrayCodec::class.java)

            // Standard UUID binary subtype 4 decodes back to UUID rather than Binary.
            val uuid = UUID.randomUUID()
            val codec = plain.codecRegistry.get(Document::class.java)
            val decoded = RawBsonDocument(Document("id", uuid), codec).decode(codec)
            decoded["id"].assert().isEqualTo(uuid)
        }
    }

    @Test
    fun `default driver codec turns a $ref+$id sub-document into DBRef while store and query registries decode plain Documents (#9194)`() {
        val payload = """{"ref":{"${'$'}ref":"x","${'$'}id":1}}"""
        MongoClients.create("mongodb://localhost:1").use { client ->
            // Confirm the raw client exhibits the driver's DocumentToDBRefTransformer behavior.
            val rawDecoded = roundTrip(client.getDatabase("wow").codecRegistry, payload)
            rawDecoded.get("body", Document::class.java)["ref"].assert().isInstanceOf(DBRef::class.java)

            val type = AggregateType("shop", "order")
            val registries = listOf(
                MongoDatabases.of(client, "wow").codecRegistry,
                MongoDatabases.of(client, "wow").getCollection("wow_log__shop__order").codecRegistry,
                MongoEventQueryStorage(client, "wow", "shop").collectionOf(type).codecRegistry,
                MongoSnapshotQueryStorage(client, "wow", "shop").collectionOf(type).codecRegistry,
            )
            registries.forEach { registry ->
                val decoded = roundTrip(registry, payload)
                val body = decoded.get("body", Document::class.java)
                body["ref"].assert().isInstanceOf(Document::class.java)
                ExactBson.json(body).assert().isEqualTo(payload)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"${'$'}ref":"x","${'$'}id":1}""",
            """{"ref":{"${'$'}ref":"x","${'$'}id":1}}""",
            """{"ref":{"${'$'}ref":"x","${'$'}id":1,"${'$'}db":"other"}}""",
            """{"ref":{"${'$'}id":1,"${'$'}ref":"x","extra":"kept"}}""",
            """{"ref":{"${'$'}ref":123,"${'$'}id":1}}""",
            """{"ref":{"${'$'}ref":"x","${'$'}id":1,"${'$'}db":456}}""",
            """{"ref":{"${'$'}ref":null,"${'$'}id":1}}""",
            """{"ref":{"${'$'}ref":"x","${'$'}id":null,"${'$'}db":null}}""",
            """{"ref":{"${'$'}ref":"a","${'$'}id":{"${'$'}ref":"b","${'$'}id":2.50}}}""",
            """{"items":[{"${'$'}ref":"x","${'$'}id":1},[{"${'$'}ref":"y","${'$'}id":2,"${'$'}db":"z"}]]}""",
            """{"onlyRef":{"${'$'}ref":"x"},"onlyId":{"${'$'}id":1},"onlyDb":{"${'$'}db":"d"},"refAndDb":{"${'$'}ref":"x","${'$'}db":"d"}}""",
        ],
    )
    fun `store registry round-trips DBRef-shaped and dollar-keyed JSON payloads without losing fields or order (#9194)`(
        json: String,
    ) {
        MongoClients.create("mongodb://localhost:1").use { client ->
            val registry = MongoDatabases.of(client, "wow").codecRegistry
            val decoded = roundTrip(registry, json)
            val body = decoded.get("body", Document::class.java)
            ExactBson.json(body).assert().isEqualTo(json)
        }
    }
}
