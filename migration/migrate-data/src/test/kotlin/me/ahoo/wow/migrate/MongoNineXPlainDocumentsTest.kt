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

import com.mongodb.DBRef
import com.mongodb.ReadPreference
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoDatabase
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.spi.json.WowJson
import org.bson.Document
import org.bson.RawBsonDocument
import org.bson.codecs.configuration.CodecRegistry
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.TimeUnit

/**
 * Every 9.x MongoDB handle (`MongoNineXEventSource`, `MongoNineXSnapshotSource`, `MongoNineXReservationSource`,
 * `MongoNineXCompensationSource`, `MongoNineXEventTarget`, and `MongoCheckpointTable`) decodes stored documents with
 * `MongoDatabases.plainDocuments(...)`, so `{"$ref", "$id"}` sub-documents round-trip intact instead of being turned
 * into `com.mongodb.DBRef` and silently stringified by `NineXBson.toNode` (#9297).
 */
class MongoNineXPlainDocumentsTest {
    private fun databaseOf(store: Any): MongoDatabase = store.javaClass.declaredFields
        .single { MongoDatabase::class.java.isAssignableFrom(it.type) }
        .apply { isAccessible = true }
        .get(store) as MongoDatabase

    private fun inventoryDatabaseOf(source: MongoNineXEventSource): MongoDatabase {
        val inventory = source.javaClass.declaredFields
            .single { it.type == MongoNineXInventory::class.java }
            .apply { isAccessible = true }
            .get(source)
        return databaseOf(inventory)
    }

    private fun roundTrip(registry: CodecRegistry, document: Document): Document {
        val codec = registry.get(Document::class.java)
        return RawBsonDocument(document, codec).decode(codec)
    }

    private fun streamDocument(payloadJson: String): Document {
        val bsonEventBody = NineXBson.bsonOf(WowJson.mapper.readTree(payloadJson)) as Document
        return Document("_id", "stream-1")
            .append("contextName", "shop")
            .append("aggregateName", "order")
            .append("aggregateId", "o-1")
            .append("tenantId", "t-1")
            .append("version", 1)
            .append("commandId", "cmd-1")
            .append("requestId", "req-1")
            .append("createTime", 1_000L)
            .append("header", Document())
            .append(
                "body",
                listOf(
                    Document("id", "e-1")
                        .append("name", "order_created")
                        .append("revision", "1.0.0")
                        .append("body", bsonEventBody),
                ),
            )
    }

    private fun snapshotDocument(payloadJson: String): Document {
        val bsonState = NineXBson.bsonOf(WowJson.mapper.readTree(payloadJson)) as Document
        return Document("_id", "o-1")
            .append("contextName", "shop")
            .append("aggregateName", "order")
            .append("tenantId", "t-1")
            .append("version", 1)
            .append("eventId", "e-1")
            .append("firstOperator", "u-1")
            .append("operator", "u-1")
            .append("firstEventTime", 1_000L)
            .append("eventTime", 1_000L)
            .append("snapshotTime", 1_000L)
            .append("deleted", false)
            .append("state", bsonState)
    }

    private fun reservationDocument(payloadJson: String): Document =
        Document("_id", "key-1").append("value", NineXBson.bsonOf(WowJson.mapper.readTree(payloadJson)))

    private fun compensationDocument(extraPayloadJson: String): Document {
        val extra = NineXBson.bsonOf(WowJson.mapper.readTree(extraPayloadJson)) as Document
        return Document("_id", "exec-1")
            .append("contextName", MongoNineXCompensationSource.CONTEXT)
            .append("aggregateName", "execution_failed")
            .append("version", 1)
            .append("deleted", false)
            .append(
                "state",
                Document("id", "exec-1")
                    .append("status", "FAILED")
                    .append("recoverable", "RECOVERABLE")
                    .append("executeAt", 1_000L)
                    .append(
                        "eventId",
                        Document("id", "e-1")
                            .append(
                                "aggregateId",
                                Document("contextName", "shop")
                                    .append("aggregateName", "order")
                                    .append("aggregateId", "o-1")
                                    .append("tenantId", "(0)"),
                            )
                            .append("version", 1),
                    )
                    .append(
                        "function",
                        Document("functionKind", "EVENT")
                            .append("contextName", "shop")
                            .append("processorName", "OrderSaga")
                            .append("name", "onEvent"),
                    )
                    .append(
                        "error",
                        Document("errorCode", "Conflict")
                            .append("errorMsg", "conflict")
                            .append("bindingErrors", listOf(extra)),
                    )
                    .append(
                        "retrySpec",
                        Document("maxRetries", 5).append("minBackoff", 60).append("executionTimeout", 30)
                    )
                    .append("retryState", Document("retries", 1).append("retryAt", 1_000L)),
            )
    }

    @Test
    fun `raw driver codec corrupts $ref+$id into DBRef string while ConfiguredConnections 9x handles decode plain Documents (#9297)`() {
        val payloadJson = """{"ref":{"${'$'}ref":"x","${'$'}id":1,"extra":"kept"}}"""
        val streamDoc = streamDocument(payloadJson)

        // Confirm the raw client exhibits DocumentToDBRefTransformer, which NineXBson.toNode refuses as unsupported.
        MongoClients.create("mongodb://localhost:1").use { rawClient ->
            val rawDecoded = roundTrip(rawClient.getDatabase("nine_x_db").codecRegistry, streamDoc)
            val rawBody = (rawDecoded.getList("body", Document::class.java).single()["body"] as Document)
            rawBody["ref"].assert().isInstanceOf(DBRef::class.java)
            assertThrows<MigrationException> { NineXBson.toNode(rawDecoded) }
                .message.assert().contains("com.mongodb.DBRef")
        }

        val config = MigrationConfig(
            map = "migration-map.json",
            manifests = emptyList(),
            source = SourceConfig("mongodb://localhost:1", "nine_x_db"),
            target = TargetConfig(TargetConfig.POSTGRES, jdbcUrl = "jdbc:postgresql://localhost:1/wow"),
            compensation = CompensationConfig(database = "comp_db", service = "demo-service"),
        )
        ConfiguredConnections(config).use { connections ->
            val handles = listOf(
                "source" to databaseOf(connections.source),
                "source.inventories" to inventoryDatabaseOf(connections.source),
                "snapshots" to databaseOf(connections.snapshots),
                "reservations" to databaseOf(connections.reservations),
                "compensation" to databaseOf(connections.compensation!!),
                "nineXTarget" to databaseOf(connections.nineXTarget),
            )
            handles.forEach { (label, db) ->
                listOf(db.codecRegistry, db.getCollection("order_event_stream").codecRegistry).forEach { registry ->
                    val decoded = roundTrip(registry, streamDoc)
                    val decodedBody = decoded.getList("body", Document::class.java).single()["body"] as Document
                    decodedBody["ref"].assert().describedAs(
                        "$label decoded ref type"
                    ).isInstanceOf(Document::class.java)
                    val parsed = NineXStream.parse(NineXBson.toNode(decoded))
                    WowJson.mapper.writeValueAsString(parsed.events.single().body)
                        .assert()
                        .describedAs("Decoded event body via $label")
                        .isEqualTo(payloadJson)
                }
            }
        }
    }

    @Test
    fun `direct constructors of 9x MongoDB sources and target wrap plainDocuments and preserve database settings, as the checkpoint table does not (#9297)`() {
        val payloadJson = """{"ref":{"${'$'}ref":"x","${'$'}id":1,"extra":"kept"}}"""
        val invalidDbRefJson = """{"ref":{"${'$'}ref":123,"${'$'}id":null,"${'$'}db":456}}"""

        MongoClients.create("mongodb://localhost:1/?readPreference=secondaryPreferred&w=1").use { client ->
            val rawDb = client.getDatabase("nine_x_db")
            val eventSource = MongoNineXEventSource(rawDb)
            val snapshotSource = MongoNineXSnapshotSource(rawDb)
            val reservationSource = MongoNineXReservationSource(rawDb)
            val compensationSource = MongoNineXCompensationSource(rawDb)
            val eventTarget = MongoNineXEventTarget(rawDb)
            val checkpointTable = MongoCheckpointTable(client, "wow_target")

            val dbs = listOf(
                "MongoNineXEventSource" to databaseOf(eventSource),
                "MongoNineXEventSource.inventories" to inventoryDatabaseOf(eventSource),
                "MongoNineXSnapshotSource" to databaseOf(snapshotSource),
                "MongoNineXReservationSource" to databaseOf(reservationSource),
                "MongoNineXCompensationSource" to databaseOf(compensationSource),
                "MongoNineXEventTarget" to databaseOf(eventTarget),
            )
            dbs.forEach { (label, db) ->
                db.readPreference.assert().describedAs("$label readPreference")
                    .isEqualTo(ReadPreference.secondaryPreferred())
                db.writeConcern.assert().describedAs("$label writeConcern")
                    .isEqualTo(WriteConcern.W1)
            }
            // The checkpoints are the V10 target's, held to what every store of it is whatever its URI says (#10688).
            databaseOf(checkpointTable).also {
                it.readPreference.assert().isEqualTo(ReadPreference.primary())
                it.writeConcern.assert().isEqualTo(WriteConcern.MAJORITY)
                it.getTimeout(TimeUnit.MILLISECONDS).assert().isEqualTo(MongoTimeouts.OPERATION.inWholeMilliseconds)
            }

            // Event stream round-trip
            val eventDecoded = roundTrip(databaseOf(eventSource).codecRegistry, streamDocument(payloadJson))
            WowJson.mapper.writeValueAsString(NineXStream.parse(NineXBson.toNode(eventDecoded)).events.single().body)
                .assert().isEqualTo(payloadJson)

            // Snapshot state round-trip
            val snapshotDecoded = roundTrip(databaseOf(snapshotSource).codecRegistry, snapshotDocument(payloadJson))
            WowJson.mapper.writeValueAsString(NineXSnapshot.parse(NineXBson.toNode(snapshotDecoded)).state)
                .assert().isEqualTo(payloadJson)

            // Reservation value round-trip
            val reservationDecoded = roundTrip(
                databaseOf(reservationSource).codecRegistry,
                reservationDocument(payloadJson)
            )
            WowJson.mapper.writeValueAsString(NineXBson.toNode(reservationDecoded["value"]))
                .assert().isEqualTo(payloadJson)

            // Compensation snapshot round-trip (including non-string $ref / null $id that would throw in default codec)
            val compDecoded = roundTrip(
                databaseOf(compensationSource).codecRegistry,
                compensationDocument(invalidDbRefJson)
            )
            val execution = NineXExecutionFailed.parse(NineXBson.toNode(compDecoded))
            execution.id.assert().isEqualTo("exec-1")
            execution.errorCode.assert().isEqualTo("Conflict")

            // Event target & checkpoint table round-trip
            listOf(eventTarget, checkpointTable).forEach { store ->
                val decoded = roundTrip(databaseOf(store).codecRegistry, reservationDocument(payloadJson))
                WowJson.mapper.writeValueAsString(NineXBson.toNode(decoded["value"]))
                    .assert().isEqualTo(payloadJson)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"${'$'}ref":"x","${'$'}id":1}""",
            """{"ref":{"${'$'}ref":"x","${'$'}id":1}}""",
            """{"ref":{"${'$'}ref":"x","${'$'}id":1,"${'$'}db":"other"}}""",
            """{"ref":{"${'$'}ref":"x","${'$'}id":1,"extra":"kept"}}""",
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
    fun `9x MongoDB sources round-trip DBRef-shaped and dollar-keyed payloads without losing fields or throwing (#9297)`(
        payloadJson: String,
    ) {
        MongoClients.create("mongodb://localhost:1").use { client ->
            val rawDb = client.getDatabase("nine_x_db")
            val eventSource = MongoNineXEventSource(rawDb)
            val snapshotSource = MongoNineXSnapshotSource(rawDb)
            val reservationSource = MongoNineXReservationSource(rawDb)
            val compensationSource = MongoNineXCompensationSource(rawDb)

            val eventDecoded = roundTrip(databaseOf(eventSource).codecRegistry, streamDocument(payloadJson))
            WowJson.mapper.writeValueAsString(NineXStream.parse(NineXBson.toNode(eventDecoded)).events.single().body)
                .assert().isEqualTo(payloadJson)

            val snapshotDecoded = roundTrip(databaseOf(snapshotSource).codecRegistry, snapshotDocument(payloadJson))
            WowJson.mapper.writeValueAsString(NineXSnapshot.parse(NineXBson.toNode(snapshotDecoded)).state)
                .assert().isEqualTo(payloadJson)

            val reservationDecoded = roundTrip(
                databaseOf(reservationSource).codecRegistry,
                reservationDocument(payloadJson)
            )
            WowJson.mapper.writeValueAsString(NineXBson.toNode(reservationDecoded["value"]))
                .assert().isEqualTo(payloadJson)

            val compDecoded = roundTrip(databaseOf(compensationSource).codecRegistry, compensationDocument(payloadJson))
            val execution = NineXExecutionFailed.parse(NineXBson.toNode(compDecoded))
            execution.id.assert().isEqualTo("exec-1")
        }
    }
}
