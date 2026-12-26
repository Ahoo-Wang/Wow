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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.transport.rest5_client.low_level.Request
import co.elastic.clients.transport.rest5_client.low_level.ResponseException
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import me.ahoo.wow.spi.json.WowJson
import org.apache.hc.core5.http.ContentType
import org.apache.hc.core5.http.io.entity.EntityUtils
import org.apache.hc.core5.http.io.entity.StringEntity
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * Raw Elasticsearch HTTP index/document dump, canonicalization, restore, and isolated prefix lifecycle helpers for
 * [ElasticsearchFrozenSamplesTest] (#10425).
 */
internal object ElasticsearchFrozenSamplesIo {
    private val CLUSTER_SETTING_PREFIXES = listOf(
        "index.creation_date",
        "index.uuid",
        "index.provided_name",
        "index.version.",
        "index.number_of_shards",
        "index.number_of_replicas",
        "index.routing.",
        "index.resize.",
        "index.store.",
    )

    private val PAYLOAD_SUBTREES = setOf("state", "access", "events", "schedules")
    private const val MAX_DOCS = 100
    private const val PREFIX_SUFFIX_LENGTH = 10
    private const val HTTP_NOT_FOUND = 404

    suspend fun <T> withIsolatedPrefix(label: String, block: suspend (String) -> T): T {
        val prefix = "${label}_${UUID.randomUUID().toString().replace("-", "").take(PREFIX_SUFFIX_LENGTH)}"
        return try {
            block(prefix)
        } finally {
            deleteConcreteIndices(ElasticsearchFixture.restClient, prefix)
        }
    }

    /** Lists concrete indices under [prefix] and deletes each by exact name (safe with destructive_requires_name). */
    private fun deleteConcreteIndices(restClient: Rest5Client, prefix: String) {
        val indices = try {
            restClient.json("GET", "/${prefix}_*")
        } catch (failure: ResponseException) {
            if (failure.response.statusCode == HTTP_NOT_FOUND) return
            throw failure
        }
        indices.properties().map { it.key }.sorted().forEach { concrete ->
            try {
                restClient.performRequest(Request("DELETE", "/$concrete"))
            } catch (failure: ResponseException) {
                if (failure.response.statusCode != HTTP_NOT_FOUND) throw failure
            }
        }
    }

    fun getDocumentWithVersion(restClient: Rest5Client, index: String, id: String): Pair<Long, JsonNode> {
        val doc = restClient.json("GET", "/$index/_doc/$id?realtime=true")
        check(doc.path("found").asBoolean()) { "Expected document $id in $index" }
        return doc.path("_version").asLong() to doc.path("_source")
    }

    fun dumpIndices(restClient: Rest5Client, prefix: String): ObjectNode {
        val strippedPrefix = "${prefix}_"
        val raw = restClient.json("GET", "/${prefix}_*?flat_settings=true&include_defaults=false")
        val indices = WowJson.mapper.createObjectNode()
        raw.properties().sortedBy { it.key }.forEach { (concreteName, body) ->
            val canonicalConcrete = concreteName.removePrefix(strippedPrefix)
            val entry = WowJson.mapper.createObjectNode()
            val aliases = WowJson.mapper.createObjectNode()
            body.path("aliases").properties().sortedBy { it.key }.forEach { (aliasName, aliasConfig) ->
                aliases.set(aliasName.removePrefix(strippedPrefix), sortObjectKeys(aliasConfig))
            }
            entry.set("aliases", aliases)
            val settings = WowJson.mapper.createObjectNode()
            body.path("settings").properties().sortedBy { it.key }
                .filter { (key, _) -> CLUSTER_SETTING_PREFIXES.none { key.startsWith(it) } }
                .forEach { (key, value) -> settings.set(key, value) }
            entry.set("settings", settings)
            entry.set("mappings", sortObjectKeys(body.path("mappings")))
            indices.set(canonicalConcrete, entry)
        }
        return WowJson.mapper.createObjectNode().apply { set("indices", indices) }
    }

    fun dumpDocuments(restClient: Rest5Client, prefix: String): ObjectNode {
        val strippedPrefix = "${prefix}_"
        restClient.performRequest(Request("POST", "/${prefix}_*/_refresh"))
        val rawIndices = restClient.json("GET", "/${prefix}_*")
        val byIndex = WowJson.mapper.createObjectNode()
        rawIndices.properties().sortedBy { it.key }.forEach { (concreteName, _) ->
            val canonicalConcrete = concreteName.removePrefix(strippedPrefix)
            val searchBody = """{"size":$MAX_DOCS,"query":{"match_all":{}}}"""
            val response = restClient.json("POST", "/$concreteName/_search", searchBody)
            val docs = WowJson.mapper.createArrayNode()
            val isTableRegistry = canonicalConcrete.startsWith(ElasticsearchNames.SNAPSHOT_TABLE)
            response.path("hits").path("hits").iterator().asSequence()
                .map { hit ->
                    val rawId = hit.path("_id").asString()
                    val canonicalId = if (isTableRegistry) rawId.removePrefix(strippedPrefix) else rawId
                    canonicalId to canonicalizeDocument(hit.path("_source"))
                }
                .sortedBy { it.first }
                .forEach { (canonicalId, source) ->
                    val doc = WowJson.mapper.createObjectNode()
                    doc.put("_id", canonicalId)
                    doc.set("_source", source)
                    docs.add(doc)
                }
            byIndex.set(canonicalConcrete, docs)
        }
        return WowJson.mapper.createObjectNode().apply { set("documents", byIndex) }
    }

    fun restoreCluster(restClient: Rest5Client, prefix: String, indicesRoot: JsonNode, documentsRoot: JsonNode) {
        val fullPrefix = "${prefix}_"
        indicesRoot.path("indices").properties().forEach { (canonicalConcrete, spec) ->
            val targetConcrete = "$fullPrefix$canonicalConcrete"
            val body = WowJson.mapper.createObjectNode()
            val aliases = WowJson.mapper.createObjectNode()
            spec.path("aliases").properties().forEach { (canonicalAlias, aliasConfig) ->
                aliases.set("$fullPrefix$canonicalAlias", aliasConfig)
            }
            body.set("aliases", aliases)
            if (spec.path("settings").size() > 0) {
                body.set("settings", spec.path("settings"))
            }
            body.set("mappings", spec.path("mappings"))
            restClient.json("PUT", "/$targetConcrete", WowJson.mapper.writeValueAsString(body))
        }

        documentsRoot.path("documents").properties().forEach { (canonicalConcrete, docsNode) ->
            if (docsNode.isEmpty) return@forEach
            val targetConcrete = "$fullPrefix$canonicalConcrete"
            val isTableRegistry = canonicalConcrete.startsWith(ElasticsearchNames.SNAPSHOT_TABLE)
            val ndjson = buildString {
                docsNode.forEach { doc ->
                    val canonicalId = doc.path("_id").asString()
                    val targetId = if (isTableRegistry) "$fullPrefix$canonicalId" else canonicalId
                    val action = WowJson.mapper.createObjectNode().apply {
                        putObject("index").put("_id", targetId)
                    }
                    append(WowJson.mapper.writeValueAsString(action)).append('\n')
                    append(WowJson.mapper.writeValueAsString(doc.path("_source"))).append('\n')
                }
            }
            val response = restClient.json(
                "POST",
                "/$targetConcrete/_bulk?refresh=true",
                ndjson,
                ContentType.create("application/x-ndjson"),
            )
            check(!response.path("errors").asBoolean()) {
                "Bulk restore failed for $targetConcrete: $response"
            }
        }
    }

    private fun Rest5Client.json(
        method: String,
        endpoint: String,
        body: String? = null,
        contentType: ContentType = ContentType.APPLICATION_JSON,
    ): JsonNode {
        val request = Request(method, endpoint).apply {
            if (body != null) {
                entity = StringEntity(body, contentType)
            }
        }
        val response = performRequest(request)
        val text = EntityUtils.toString(response.entity)
        return WowJson.mapper.readTree(text)
    }

    private fun sortObjectKeys(node: JsonNode): JsonNode = when {
        node.isObject -> {
            val sorted = WowJson.mapper.createObjectNode()
            node.properties().sortedBy { it.key }.forEach { (key, value) ->
                sorted.set(key, sortObjectKeys(value))
            }
            sorted
        }

        node.isArray -> {
            val array: ArrayNode = WowJson.mapper.createArrayNode()
            node.forEach { array.add(sortObjectKeys(it)) }
            array
        }

        else -> node
    }

    private fun canonicalizeDocument(node: JsonNode): JsonNode {
        if (!node.isObject) return node
        val sorted = WowJson.mapper.createObjectNode()
        node.properties().sortedBy { it.key }.forEach { (key, value) ->
            sorted.set(key, if (key in PAYLOAD_SUBTREES) value else canonicalizeDocument(value))
        }
        return sorted
    }
}
