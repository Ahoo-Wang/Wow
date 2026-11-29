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
 * [DECLARED_FIELD] holds `true` under each declared attribute the document's stamp holds, a null one included: the
 * attributes its model declared when it was stamped (#7370). Elasticsearch indexes nothing for a null, so it alone
 * tells an attribute declared without a value from one declared since, which `EXISTS` (a policy's `IS_NULL` among
 * them) reads as there and not there ([declaredOf]), as MongoDB and PostgreSQL read a key. The built-in owner and
 * space are not marked: those stores leave a null built-in out, so `EXISTS` of one reads its value, here as there. A
 * document written before the marker holds no attribute as declared until it is written again: an `IS_NULL` matches
 * none of its attributes, less than it should, never more.
 */
internal object ElasticsearchAccessPresence {
    /** The field of the attributes present. */
    const val FIELD = "accessPresent"

    /** The field of the attributes declared: every attribute the document's stamp holds, null or not. */
    const val DECLARED_FIELD = "accessDeclared"

    private const val ACCESS_PREFIX = "access."

    /** The attributes of [access] present, each `true`. */
    fun of(access: Map<String, Any?>): Map<String, Boolean> =
        access.filterValues { it != null }.mapValues { true }

    /** [of] as the JSON object a document holds under [FIELD]. */
    fun json(access: Map<String, Any?>): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
        of(access).keys.forEach { name -> node.put(name, true) }
    }

    /** The declared attributes of [access], each `true`: every one it holds, null or not, but the built-ins. */
    fun declared(access: Map<String, Any?>): Map<String, Boolean> =
        AccessValues.declared(access).keys.associateWith { true }

    /** [declared] as the JSON object a document holds under [DECLARED_FIELD]. */
    fun declaredJson(access: Map<String, Any?>): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
        AccessValues.declared(access).keys.forEach { name -> node.put(name, true) }
    }

    /**
     * The marker of whether the declared attribute `access.<name>` is there, null or not, for [marker] its presence's;
     * null for any other path, a built-in's included, whose presence is its value's.
     */
    fun declaredOf(marker: String): String? = valuesOf(marker)?.removePrefix(ACCESS_PREFIX)
        ?.takeUnless { it == AccessValues.OWNER || it == AccessValues.SPACE }
        ?.let { "$DECLARED_FIELD.$it" }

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
