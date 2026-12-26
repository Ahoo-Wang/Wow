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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The properties of an object of the Manifest's `$defs`, each read through how its schema happens to be written, so a
 * reader that lists them (the flat columns of a state, the inputs of a command's form) answers by the property alone:
 *
 * | Written | Read as |
 * | --- | --- |
 * | `$ref` | the definition, under the keywords written beside the reference |
 * | `allOf` | its parts, an object's (an unwrapped member's) properties among the object's own |
 * | `anyOf` or `oneOf` of `null` and one other schema | that schema, nullable |
 * | alternatives of several schemas, of one type or not | not read: which of them a value is, only the value tells |
 */
@InternalWowApi
object SchemaProperties {
    /** The `format` of the integers a `Long` holds: one of another, or of none, may be past it. */
    val LONG_FORMATS: Set<String> = setOf("int32", "int64")

    /**
     * The properties of the object [schema] describes: its own first, then its reference's and its parts', each in the
     * order written. Empty for an object that lists none, null for a schema that says no object.
     */
    fun of(schema: Schema): List<SchemaProperty>? {
        val layers = schema.layers()
        if (layers.none { JsonType.OBJECT in it.structures }) return null
        val required = layers.flatMapTo(HashSet()) { it.required }
        val objectWriteOnly = SensitiveSchemas.writeOnly(schema)
        return layers.flatMap { layer ->
            (layer.tree[SensitiveSchemas.PROPERTIES] as? Map<*, *>).orEmpty().entries.map { (name, value) ->
                name.toString() to layer.owner.of((value as? Map<*, *>).orEmpty())
            }
        }
            .groupBy({ it.first }, { it.second })
            .map { (name, declared) -> SchemaProperty(name, name in required, objectWriteOnly, declared) }
    }

    /**
     * The properties of the object [schema] describes, its references into [defs]: its own first, then its reference's
     * and its parts', each in the order written. Empty for an object that lists none, null for a schema that says no
     * object.
     */
    fun of(schema: Map<*, *>, defs: Map<String, Any?>): List<SchemaProperty>? = of(Schemas(defs).of(schema))

    /**
     * [schema] and what it is written by, each before what it refers to, so that the first that says a keyword says
     * it for the value: the schema itself, its reference's definition in [defs], its parts, and its one alternative
     * that is not null. The definitions [resolving] are not entered again.
     */
    fun layersOf(
        schema: Map<*, *>,
        defs: Map<String, Any?>,
        resolving: Set<String> = emptySet(),
    ): List<Map<*, *>> = Schemas(defs).of(schema).layers(resolving).map { it.tree }

    /** The JSON types [layer] names, or its `const`/`enum` values', or its structure's; null when it says none. */
    fun typesOf(layer: Map<*, *>): Set<String>? = when (val type = layer["type"]) {
        null -> valuesOf(layer)?.mapTo(LinkedHashSet(), ::jsonTypeOf)
            ?: SensitiveSchemas.structures(layer).takeIf { it.isNotEmpty() }
        is List<*> -> type.mapTo(LinkedHashSet()) { "$it" }
        else -> setOf("$type")
    }

    internal fun valuesOf(layer: Map<*, *>): List<Any?>? =
        if ("const" in layer) listOf(layer["const"]) else layer["enum"] as? List<*>
}

/**
 * A property of an object ([SchemaProperties.of]): its [name], whether a part of the object has it [required], and what
 * its value is, whichever of the object's parts [declared] it and however each did.
 */
@InternalWowApi
class SchemaProperty internal constructor(
    val name: String,
    val required: Boolean,
    objectWriteOnly: Boolean,
    declared: List<Schema>,
) {
    private val layers: List<Schema> = declared.flatMap { it.layers() }

    /** The JSON types of its values, `null` among them: what the first layer that names a type or a value says. */
    private val types: Set<JsonType> = layers.firstNotNullOfOrNull { it.effectiveTypes() }.orEmpty()

    /** The one type of its values that are not null, `string`, `integer`, `number` or `boolean`; null for any other. */
    val scalar: String? = (types - JsonType.NULL).singleOrNull()?.takeIf { it.isScalar }?.keyword

    /** Whether its value may be null. */
    val nullable: Boolean = JsonType.NULL in types || layers.any { layer ->
        layer.alternatives.any { it.isNullAlternative }
    }

    /** The values of an enumeration, the one of a `const` alike; null for a property that lists none. */
    val values: List<Any?>? = layers.firstNotNullOfOrNull { it.values }

    /** Whether the service writes it and never reads it (`readOnly`). */
    val readOnly: Boolean = layers.any { it.words.readOnly }

    /**
     * Whether it is never answered nor published ([SensitiveSchemas.writeOnly]): one part that marks it is enough, and
     * so is a mark on the object it is a property of, which holds for all of them.
     */
    val writeOnly: Boolean = objectWriteOnly || declared.any(SensitiveSchemas::writeOnly)

    /** What it says of [keyword]: beside its reference before in the definition. */
    operator fun get(keyword: String): Any? = layers.firstOrNull { keyword in it.tree }?.get(keyword)
}

/** The JSON type of the scalar [value] a `const` or an `enum` lists. */
internal fun jsonTypeOf(value: Any?): String = JsonType.ofValue(value).keyword
