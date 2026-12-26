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

import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.IndexOptions
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.FIXED_TIME
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.OrderState
import me.ahoo.wow.spi.json.WowJson
import org.bson.BsonArray
import org.bson.BsonBoolean
import org.bson.BsonDateTime
import org.bson.BsonDocument
import org.bson.BsonObjectId
import org.bson.BsonString
import org.bson.BsonValue
import org.bson.Document
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings
import org.bson.types.ObjectId
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.TimeUnit

/** Raw MongoDB index dumping, Canonical Extended JSON normalization, and lossless restore for [MongoFrozenSamplesTest]. */
internal object MongoFrozenSamplesIo {
    private val EXTENDED_JSON: JsonWriterSettings = JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build()
    private val PRESERVED_SUBTREES = setOf("_id", "events", "state", "access", "headers", "schedules", "rule")

    /** Dumps every collection's non-`_id_` index definitions in deterministic collection and index-name order. */
    fun dumpIndexes(database: MongoDatabase): ObjectNode {
        val root = WowJson.mapper.createObjectNode()
        val collections = database.listCollectionNames().into(mutableListOf()).sorted()
        collections.forEach { name ->
            val indexes = database.getCollection(name).listIndexes()
                .into(mutableListOf())
                .filterNot { it.getString("name") == "_id_" }
                .sortedBy { it.getString("name") }
            val array = WowJson.mapper.createArrayNode()
            indexes.forEach { index ->
                val spec = Document()
                spec["name"] = index.getString("name")
                spec["key"] = index.get("key", Document::class.java)
                if (index.getBoolean("unique", false)) spec["unique"] = true
                if (index.getBoolean("sparse", false)) spec["sparse"] = true
                index.get("partialFilterExpression", Document::class.java)?.let {
                    spec["partialFilterExpression"] = it
                }
                index["expireAfterSeconds"]?.let { spec["expireAfterSeconds"] = it }
                array.add(WowJson.mapper.readTree(spec.toBsonDocument().toJson(EXTENDED_JSON)))
            }
            root.set(name, array)
        }
        return root
    }

    /**
     * Dumps every collection's raw BSON documents as Canonical Extended JSON, normalizing only store-drawn fields:
     * `claimed_at` on creation claims, `blocks[].node` / `gap_node` sequencer UUIDs, and auto-generated `ObjectId`
     * `_id` values.
     */
    fun dumpCollections(database: MongoDatabase, expectedState: OrderState): ObjectNode {
        val root = WowJson.mapper.createObjectNode()
        root.set("expected_state", WowJson.mapper.valueToTree(expectedState))
        val collectionsNode = WowJson.mapper.createObjectNode()
        val nodeMap = linkedMapOf<String, String>()
        val collections = database.listCollectionNames().into(mutableListOf()).sorted()
        collections.forEach { name ->
            val rawDocs = database.getCollection(name, BsonDocument::class.java).find().into(mutableListOf())
            val sortedRaw = rawDocs.sortedBy { rawSortKeyOf(it) }
            val normalized = sortedRaw.map { doc ->
                canonicalizeKeys(normalizeStoreDrawn(name, doc.clone(), nodeMap))
            }
            val sorted = normalized.sortedBy { sortKeyOf(it) }
            var syntheticId = 0
            val array = WowJson.mapper.createArrayNode()
            sorted.forEach { doc ->
                if (doc["_id"] is BsonObjectId) {
                    syntheticId++
                    doc["_id"] = BsonObjectId(ObjectId(syntheticId.toString(16).padStart(24, '0')))
                }
                array.add(WowJson.mapper.readTree(doc.toJson(EXTENDED_JSON)))
            }
            collectionsNode.set(name, array)
        }
        root.set("collections", collectionsNode)
        return root
    }

    /** Creates every collection and index from [indexes] and inserts every raw BSON document from [records]. */
    fun restoreDatabase(database: MongoDatabase, indexes: JsonNode, records: JsonNode) {
        (indexes as ObjectNode).properties().forEach { (collectionName, indexArray) ->
            database.createCollection(collectionName)
            val collection = database.getCollection(collectionName)
            (indexArray as ArrayNode).forEach { specNode ->
                val spec = BsonDocument.parse(WowJson.mapper.writeValueAsString(specNode))
                val key = spec.getDocument("key")
                val options = IndexOptions().name(spec.getString("name").value)
                if (spec.getBoolean("unique", BsonBoolean.FALSE).value) options.unique(true)
                if (spec.getBoolean("sparse", BsonBoolean.FALSE).value) options.sparse(true)
                if (spec.containsKey("partialFilterExpression")) {
                    options.partialFilterExpression(spec.getDocument("partialFilterExpression"))
                }
                if (spec.containsKey("expireAfterSeconds")) {
                    options.expireAfter(spec.getNumber("expireAfterSeconds").longValue(), TimeUnit.SECONDS)
                }
                collection.createIndex(key, options)
            }
        }

        val collectionsNode = records.get("collections") as ObjectNode
        collectionsNode.properties().forEach { (collectionName, docsNode) ->
            val docs = buildList {
                (docsNode as ArrayNode).forEach { docNode ->
                    add(BsonDocument.parse(WowJson.mapper.writeValueAsString(docNode)))
                }
            }
            if (docs.isNotEmpty()) {
                database.getCollection(collectionName, BsonDocument::class.java).insertMany(docs)
            }
        }
    }

    private fun canonicalizeKeys(doc: BsonDocument, preserveOrder: Boolean = false): BsonDocument {
        val result = BsonDocument()
        val keys = if (preserveOrder) {
            doc.keys.toList()
        } else {
            doc.keys.sortedWith(compareBy<String> { if (it == "_id") 0 else 1 }.thenBy { it })
        }
        keys.forEach { key ->
            result[key] = canonicalizeValue(
                doc.getValue(key),
                preserveOrder = preserveOrder || key in PRESERVED_SUBTREES,
            )
        }
        return result
    }

    private fun canonicalizeValue(value: BsonValue, preserveOrder: Boolean): BsonValue = when {
        value.isDocument -> canonicalizeKeys(value.asDocument(), preserveOrder = preserveOrder)
        value.isArray -> BsonArray(value.asArray().map { canonicalizeValue(it, preserveOrder) })
        else -> value
    }

    private fun normalizeStoreDrawn(
        collection: String,
        doc: BsonDocument,
        nodeMap: MutableMap<String, String>,
    ): BsonDocument {
        if (collection.startsWith("wow_claim__") && doc.containsKey("claimed_at")) {
            doc["claimed_at"] = BsonDateTime(FIXED_TIME)
        }
        if (doc.containsKey("gap_node") && doc["gap_node"]?.isString == true) {
            val raw = doc.getString("gap_node").value
            doc["gap_node"] = BsonString(nodeMap.getOrPut(raw) { "node-${nodeMap.size + 1}" })
        }
        if (doc.containsKey("blocks") && doc["blocks"]?.isArray == true) {
            doc.getArray("blocks").forEach { elem ->
                if (elem.isDocument) {
                    val block = elem.asDocument()
                    if (block.containsKey("node") && block["node"]?.isString == true) {
                        val raw = block.getString("node").value
                        block["node"] = BsonString(nodeMap.getOrPut(raw) { "node-${nodeMap.size + 1}" })
                    }
                }
            }
        }
        return doc
    }

    private fun rawSortKeyOf(doc: BsonDocument): String {
        val id = doc["_id"]
        return when {
            id == null || id is BsonObjectId -> "z:" + sortKeyOf(doc)
            id.isInt32 -> "a:%020d".format(id.asInt32().value)
            id.isInt64 -> "b:%020d".format(id.asInt64().value)
            else -> "c:" + id.toString()
        }
    }

    private fun sortKeyOf(doc: BsonDocument): String {
        val copy = doc.clone()
        if (copy["_id"] is BsonObjectId) {
            copy.remove("_id")
        }
        return copy.toJson(EXTENDED_JSON)
    }
}
