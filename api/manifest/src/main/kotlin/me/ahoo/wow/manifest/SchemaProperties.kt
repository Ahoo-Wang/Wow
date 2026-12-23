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
import me.ahoo.wow.manifest.SensitiveSchemas.list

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
     * The properties of the object [schema] describes, its references into [defs]: its own first, then its reference's
     * and its parts', each in the order written. Empty for an object that lists none, null for a schema that says no
     * object.
     */
    fun of(schema: Map<*, *>, defs: Map<String, Any?>): List<SchemaProperty>? {
        val layers = layersOf(schema, defs)
        if (layers.none { SensitiveSchemas.OBJECT in SensitiveSchemas.structures(it) }) return null
        val required = layers.flatMapTo(HashSet()) { it.list("required") }
        val objectWriteOnly = SensitiveSchemas.writeOnly(schema, defs)
        return layers.flatMap { (it[SensitiveSchemas.PROPERTIES] as? Map<*, *>).orEmpty().entries }
            .groupBy({ "${it.key}" }, { (it.value as? Map<*, *>).orEmpty() })
            .map { (name, declared) -> SchemaProperty(name, name in required, objectWriteOnly, declared, defs) }
    }

    /**
     * [schema] and what it is written by, each before what it refers to, so that the first that says a keyword says
     * it for the value: the schema itself, its reference's definition in [defs], its parts, and its one alternative
     * that is not null. The definitions [resolving] are not entered again.
     */
    internal fun layersOf(
        schema: Map<*, *>,
        defs: Map<String, Any?>,
        resolving: Set<String> = emptySet(),
    ): List<Map<*, *>> = buildList {
        add(schema)
        SensitiveSchemas.refKey(schema)?.takeIf { it !in resolving }?.let { key ->
            (defs[key] as? Map<*, *>)?.let { addAll(layersOf(it, defs, resolving + key)) }
        }
        val alternatives = SensitiveSchemas.ALTERNATIVES.mapNotNull { keyword ->
            schema.list(keyword).filterNot(SensitiveSchemas::isNullAlternative).singleOrNull()
        }
        (schema.list("allOf") + alternatives).filterIsInstance<Map<*, *>>()
            .forEach { addAll(layersOf(it, defs, resolving)) }
    }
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
    declared: List<Map<*, *>>,
    defs: Map<String, Any?>,
) {
    private val layers: List<Map<*, *>> = declared.flatMap { SchemaProperties.layersOf(it, defs) }

    /** The JSON types of its values, `null` among them: what the first layer that names a type or a value says. */
    private val types: Set<String> = layers.firstNotNullOfOrNull(::typesOf).orEmpty()

    /** The one type of its values that are not null, `string`, `integer`, `number` or `boolean`; null for any other. */
    val scalar: String? = (types - NULL).singleOrNull()?.takeIf { it in SensitiveSchemas.SCALARS }

    /** Whether its value may be null. */
    val nullable: Boolean = NULL in types || layers.any { layer ->
        SensitiveSchemas.ALTERNATIVES.any { layer.list(it).any(SensitiveSchemas::isNullAlternative) }
    }

    /** The values of an enumeration, the one of a `const` alike; null for a property that lists none. */
    val values: List<Any?>? = layers.firstNotNullOfOrNull(::valuesOf)

    /** Whether the service writes it and never reads it (`readOnly`). */
    val readOnly: Boolean = layers.any { it["readOnly"] == true }

    /**
     * Whether it is never answered nor published ([SensitiveSchemas.writeOnly]): one part that marks it is enough, and
     * so is a mark on the object it is a property of, which holds for all of them.
     */
    val writeOnly: Boolean = objectWriteOnly || declared.any { SensitiveSchemas.writeOnly(it, defs) }

    /** What it says of [keyword]: beside its reference before in the definition. */
    operator fun get(keyword: String): Any? = saying(keyword)?.get(keyword)

    /** The first of its schemas that says one of [keywords], beside a reference before in the definition. */
    fun saying(vararg keywords: String): Map<*, *>? = layers.firstOrNull { layer -> keywords.any { it in layer } }

    private companion object {
        const val NULL = "null"

        /** The types [layer] names, or its values', or its structure's; null when it says none of them. */
        fun typesOf(layer: Map<*, *>): Set<String>? = when (val type = layer["type"]) {
            null -> valuesOf(layer)?.mapTo(LinkedHashSet(), ::jsonTypeOf)
                ?: SensitiveSchemas.structures(layer).takeIf { it.isNotEmpty() }
            is List<*> -> type.mapTo(LinkedHashSet()) { "$it" }
            else -> setOf("$type")
        }

        fun valuesOf(layer: Map<*, *>): List<Any?>? =
            if ("const" in layer) listOf(layer["const"]) else layer["enum"] as? List<*>
    }
}

/** The JSON type of the scalar [value] a `const` or an `enum` lists. */
internal fun jsonTypeOf(value: Any?): String = when (value) {
    is String -> "string"
    is Boolean -> "boolean"
    is Int, is Long -> "integer"
    is Number -> "number"
    else -> "null"
}
