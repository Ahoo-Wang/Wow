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
package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.manifest.tools.probe.JacksonReads
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.isReadOnly
import tools.jackson.databind.node.ObjectNode

/**
 * The names a stored object may hold that its class has no property of, and answers for all the same (#10338): Wow's JSON
 * leaves out a name a class does not have, without a word, so the class says of a property it lost what becomes of the
 * values stored under it. The check of the stored history asks the schema for both.
 *
 * - [GIVEN_UP], the names the class's `@JsonIgnoreProperties` lists and Wow's JSON does not read: their values are
 *   left out on purpose. `ignoreUnknown = true` names nothing, so it says nothing here, and a name `allowSetters` lets
 *   through is read.
 * - [JSON_ALIAS], the other names each property is read from (`@JsonAlias`), by the property's name: its values are
 *   taken over.
 *
 * Both are Jackson's answer for the class as Wow's JSON reads it, a superclass's and a mix-in's annotations taken.
 */
internal object StoredNames {
    const val GIVEN_UP = "x-wow-given-up"
    const val JSON_ALIAS = "x-wow-json-alias"

    /** Writes what [type] says of such names into its object schema [attributes]; nothing for a class that says none. */
    fun describe(attributes: ObjectNode, type: Class<*>) {
        if (WireTypes.isPlatform(type)) return
        val description = JacksonReads.reading(type)
        val givenUp = JacksonReads.ignored(description)
        if (givenUp.isNotEmpty()) attributes.putArray(GIVEN_UP).let { names -> givenUp.sorted().forEach(names::add) }
        val aliases = JacksonReads.aliases(description)
        if (aliases.isNotEmpty()) {
            val byProperty = attributes.putObject(JSON_ALIAS)
            aliases.toSortedMap().forEach { (name, others) ->
                byProperty.putArray(name).let { names -> others.sorted().forEach(names::add) }
            }
        }
    }

    /** The names an object of [parts], its schema's, gives up. */
    fun givenUp(parts: List<Map<*, *>>): Set<String> =
        parts.flatMapTo(LinkedHashSet()) { part -> (part[GIVEN_UP] as? List<*>).orEmpty().map { "$it" } }

    /**
     * The property that reads each name an object of [parts] and [properties], its schema's, takes over ([JSON_ALIAS]):
     * a name one of its own properties reads is that one's, whatever another lists, and one it only computes is not.
     */
    fun takenOver(parts: List<Map<*, *>>, properties: Map<String, Any?>, defs: Map<String, Any?>): Map<String, String> =
        parts.flatMap { (it[JSON_ALIAS] as? Map<*, *>).orEmpty().entries }
            .filter { (property) -> "$property" in properties }
            .flatMap { (property, names) -> (names as? List<*>).orEmpty().map { "$it" to "$property" } }
            .filter { (name) -> name !in properties || isReadOnly(properties[name], defs) }
            .toMap()
}
