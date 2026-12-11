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

import co.elastic.clients.elasticsearch.indices.IndexSettings
import co.elastic.clients.json.JsonpMapper
import co.elastic.clients.json.JsonpUtils
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import jakarta.json.JsonArray
import jakarta.json.JsonObject
import jakarta.json.JsonString
import jakarta.json.JsonValue
import java.io.StringReader

/**
 * An index's settings compared with the ones a layout's definition declares: every setting the declaration writes
 * (such as `index.mapping.ignore_malformed`) must be set on the index with the same value. Settings Elasticsearch
 * fills in or an operator tunes outside the declaration (`number_of_shards`, `number_of_replicas`, `refresh_interval`,
 * `creation_date`, `uuid`, `version`, `provided_name`) are not compared.
 *
 * Both sides are flattened to dotted `index.*` keys and string values so nested JSON
 * (`{"index":{"mapping":{"ignore_malformed":"true"}}}`), dotted keys (`"index.mapping.ignore_malformed": true`),
 * and unprefixed keys (`"mapping.ignore_malformed": true`) compare alike. Because `GET /<alias>` reads index settings
 * with `include_defaults=false` by default, any setting declared in a layout's definition must be non-default or
 * explicitly set on the index.
 */
internal object ElasticsearchSettingsShape {
    private val MAPPER: JsonpMapper = JacksonJsonpMapper()
    private const val INDEX_PREFIX = "index."
    private const val SETTINGS_FIELD = "settings"

    /** What differs between [actual] and the settings declared in [definition], one line each, by setting key. */
    fun differences(definition: String, actual: IndexSettings?): List<String> {
        val declared = declaredSettings(definition)
        if (declared.isEmpty()) return emptyList()
        val found = actual?.let { flatten(json(it)) }.orEmpty()
        return declared.entries.mapNotNull { (key, expected) ->
            val current = found[key]
            when {
                current == null -> "$key is not set, where this version declares \"$expected\""
                current != expected -> "$key is \"$current\", where this version declares \"$expected\""
                else -> null
            }
        }
    }

    private fun declaredSettings(definition: String): Map<String, String> {
        val root = parseObject(definition)
        val settings = root[SETTINGS_FIELD] as? JsonObject ?: return emptyMap()
        return flatten(settings)
    }

    private fun flatten(obj: JsonObject): Map<String, String> {
        val result = linkedMapOf<String, String>()
        fun visit(prefix: String, node: JsonObject) {
            for ((key, value) in node) {
                val path = if (prefix.isEmpty()) key else "$prefix.$key"
                when (value) {
                    is JsonObject -> visit(path, value)
                    JsonValue.NULL -> Unit
                    else -> {
                        val normalized = if (path.startsWith(INDEX_PREFIX)) path else "$INDEX_PREFIX$path"
                        result[normalized] = normalizeValue(value)
                    }
                }
            }
        }
        visit("", obj)
        return result
    }

    private fun normalizeValue(value: JsonValue): String = when (value) {
        is JsonString -> value.string
        is JsonArray -> value.joinToString(",", "[", "]") {
            "\"" + normalizeValue(it).replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }
        else -> value.toString()
    }

    private fun json(settings: IndexSettings): JsonObject =
        parseObject(JsonpUtils.toJsonString(settings, MAPPER))

    private fun parseObject(json: String): JsonObject =
        MAPPER.jsonProvider().createParser(StringReader(json)).use { parser ->
            parser.next()
            parser.`object`
        }
}
