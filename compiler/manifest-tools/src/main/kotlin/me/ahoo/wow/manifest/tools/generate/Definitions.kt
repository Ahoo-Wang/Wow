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

package me.ahoo.wow.manifest.tools.generate

import tools.jackson.databind.node.ObjectNode

/**
 * What a definition describes: the [type], as the stages after [after] write it ([Stage]), all of them for null. A
 * class of a type id has two: its value with the id around it, and the object inside.
 */
internal data class DefinitionKey(val type: SchemaType, val after: Stage?)

/**
 * The definitions a run writes, and the places that refer to each. A definition referred to once is written in its
 * place; any other is one of `$defs`, under its type's name, and each place refers to it.
 */
internal class Definitions {
    /** A type's [schema], and the places that hold a value of the type ([direct]) or a value or null ([nullable]). */
    private class Definition(var schema: ObjectNode) {
        val direct = mutableListOf<ObjectNode>()
        val nullable = mutableListOf<ObjectNode>()

        val isShared: Boolean get() = direct.size + nullable.size > 1
    }

    /**
     * The [schemas] of `$defs` by their names, once every reference is written. [nullableOnly] names those each place
     * of which takes null, where the schema itself could say so by its type: what such a place repeats of its
     * definition is left out of it.
     */
    class Resolved(val schemas: Map<String, ObjectNode>, val nullableOnly: Set<String>)

    private val definitions = LinkedHashMap<DefinitionKey, Definition>()

    operator fun contains(key: DefinitionKey): Boolean = key in definitions

    /** A new schema that defines [key], instead of the one it may have, whose references stay. */
    fun define(key: DefinitionKey): ObjectNode {
        val schema = Json.node()
        definitions.getOrPut(key) { Definition(schema) }.schema = schema
        return schema
    }

    /** Has [place] refer to the definition of [key], as a value or null when [nullable]. */
    fun refer(key: DefinitionKey, place: ObjectNode, nullable: Boolean) {
        val definition = definitions.getValue(key)
        (if (nullable) definition.nullable else definition.direct).add(place)
    }

    /** Writes each reference, and answers the definitions that are referred to more than once. */
    fun resolve(): Resolved {
        val names = names()
        val schemas = LinkedHashMap<String, ObjectNode>()
        val nullableOnly = LinkedHashSet<String>()
        definitions.forEach { (key, definition) ->
            val name = names[key]
            if (name == null) {
                writeInPlace(definition)
            } else {
                schemas[name] = definition.schema
                if (definition.direct.isEmpty() && SchemaMerging.takesNullByType(definition.schema)) {
                    nullableOnly += name
                }
                writeReferences(definition, SchemaMerging.DEFINITIONS + name)
            }
        }
        return Resolved(schemas, nullableOnly)
    }

    private fun writeInPlace(definition: Definition) {
        definition.direct.forEach { SchemaMerging.mergeMissing(it, definition.schema) }
        definition.nullable.forEach { SchemaMerging.mergeMissing(it, SchemaMerging.nullable(definition.schema)) }
    }

    private fun writeReferences(definition: Definition, reference: String) {
        definition.direct.forEach { it.put(SchemaMerging.REF, reference) }
        definition.nullable.forEach {
            SchemaMerging.mergeMissing(it, SchemaMerging.nullable(Json.node().put(SchemaMerging.REF, reference)))
        }
    }

    /** The name of each shared definition: its type's, numbered where two of them describe one type. */
    private fun names(): Map<DefinitionKey, String> =
        definitions.filterValues { it.isShared }.keys.groupBy { it.type.name.replace(NO_KEY, "") }
            .flatMap { (name, keys) ->
                keys.mapIndexed { index, key -> key to if (keys.size == 1) name else "$name-${index + 1}" }
            }.toMap()

    private companion object {
        /** What of a type's name no definition's key holds: the marks of an array's (`[La.b.Item;`) among it. */
        val NO_KEY = Regex("[^a-zA-Z0-9._$*(),?-]+")
    }
}
