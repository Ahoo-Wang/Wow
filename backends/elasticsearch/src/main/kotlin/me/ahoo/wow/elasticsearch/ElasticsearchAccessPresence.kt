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

import me.ahoo.wow.spi.access.AccessValues
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * Which access attributes a document holds, apart from their values. Elasticsearch indexes nothing for an empty array
 * or a null, so under `access` a multiple attribute that is present and empty reads as one the document lacks, where
 * a policy tells them apart (an empty set does not contain a value; a missing attribute never grants).
 *
 * [FIELD] holds `true` under each attribute present: a single one with a value, a multiple one, empty or not. The
 * presence of `access.<name>` reads `accessPresent.<name>` ([markerOf]), on a snapshot's document and on a stream's. A
 * document written before an attribute was declared lacks it there too, as the attribute is missing from it, until the
 * next write of its aggregate (a commit, or the access walk's rewrite) records it.
 *
 * [NULL_FIELD] (#7425, measured on the M5 Max, DO NOT MERGE; in place of #7370's marker of every declared attribute)
 * names each declared attribute the document's stamp holds as an explicit null, as a keyword array. Elasticsearch
 * indexes nothing for a null, so it alone tells an attribute declared without a value from one declared since: a
 * declared attribute is there when [FIELD] marks a value or [NULL_FIELD] names it ([declaredNameOf]), as MongoDB and
 * PostgreSQL read a key, and a policy's `IS_NULL` of one is the one term of [NULL_FIELD]. The built-in owner and space
 * are not named: those stores leave a null built-in out, so `EXISTS` of one reads its value, here as there. A document
 * written before the marker names none until it is written again: an `IS_NULL` matches none of its attributes, less
 * than it should, never more.
 */
internal object ElasticsearchAccessPresence {
    /** The field of the attributes present. */
    const val FIELD = "accessPresent"

    /** The field of the declared attributes the document's stamp holds as null, by name. */
    const val NULL_FIELD = "accessNull"

    private const val ACCESS_PREFIX = "access."

    /** The attributes of [access] present, each `true`. */
    fun of(access: Map<String, Any?>): Map<String, Boolean> =
        access.filterValues { it != null }.mapValues { true }

    /** [of] as the JSON object a document holds under [FIELD]. */
    fun json(access: Map<String, Any?>): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
        of(access).keys.forEach { name -> node.put(name, true) }
    }

    /** The declared attributes [access] holds as null, sorted, the built-ins left out. */
    fun nulls(access: Map<String, Any?>): List<String> =
        AccessValues.declared(access).filterValues { it == null }.keys.sorted()

    /** [nulls] as the JSON array a document holds under [NULL_FIELD]. */
    fun nullsJson(access: Map<String, Any?>): ArrayNode = JsonNodeFactory.instance.arrayNode().also { node ->
        nulls(access).forEach(node::add)
    }

    /**
     * The name of the declared attribute `access.<name>` whose presence [marker] marks; null for any other path, a
     * built-in's included, whose presence is its value's.
     */
    fun declaredNameOf(marker: String): String? = valuesOf(marker)?.removePrefix(ACCESS_PREFIX)
        ?.takeUnless { it == AccessValues.OWNER || it == AccessValues.SPACE }

    /** The attribute `access.<name>` whose presence [marker] marks; null for a path that is no marker. */
    fun valuesOf(marker: String): String? {
        val name = marker.removePrefix("$FIELD.")
        return if (name != marker && name.isNotEmpty() && '.' !in name) "$ACCESS_PREFIX$name" else null
    }

    /** The marker of the presence of [source], an attribute `access.<name>`; null for any other path. */
    fun markerOf(source: String): String? {
        val name = source.removePrefix(ACCESS_PREFIX)
        return if (name != source && name.isNotEmpty() && '.' !in name) "$FIELD.$name" else null
    }
}
