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

package me.ahoo.wow.openapi

/** The pieces of the document's JSON tree: objects in insertion order, and references into its components. */
internal object Json {
    const val SCHEMAS: String = "schemas"
    const val PARAMETERS: String = "parameters"
    const val HEADERS: String = "headers"
    const val REF: String = "\$ref"

    /**
     * The extension that marks what may still change in a 10.x minor (`@ExperimentalWowApi` on the Kotlin side): an
     * operation or a schema with `"x-wow-experimental": true`. A client generator may leave it out or flag it.
     */
    const val EXPERIMENTAL: String = "x-wow-experimental"

    /** The OpenAPI operation extension describing a command's wire metadata (`x-wow-command`). */
    const val COMMAND: String = "x-wow-command"

    /** The OpenAPI response extension listing Wow error codes answered with a status (`x-wow-error-codes`). */
    const val ERROR_CODES: String = "x-wow-error-codes"

    /** The OpenAPI content extension describing a server-sent event stream (`x-wow-events`). */
    const val EVENTS: String = "x-wow-events"

    /** The OpenAPI operation extension describing a service route's metadata (`x-wow-route`). */
    const val ROUTE: String = "x-wow-route"

    /** [schema] marked [EXPERIMENTAL]. */
    fun experimental(schema: Map<String, Any?>): Map<String, Any?> = schema + (EXPERIMENTAL to true)
    private const val COMPONENTS = "#/components/"

    /** A JSON object of the non-null [entries], in their order. */
    fun obj(vararg entries: Pair<String, Any?>): Map<String, Any?> =
        entries.filter { it.second != null }.toMap(LinkedHashMap())

    /** A reference to the component [name] of the [kind] (`schemas`, `parameters`, `headers`). */
    fun ref(kind: String, name: String): Map<String, Any?> = mapOf(REF to "$COMPONENTS$kind/$name")

    fun schemaRef(name: String): Map<String, Any?> = ref(SCHEMAS, name)

    /** The schema of a JSON type, nullable when [nullable]: `{"type": ["string", "null"]}`. */
    fun type(type: String, nullable: Boolean = false, description: String? = null): Map<String, Any?> =
        obj("type" to if (nullable) listOf(type, "null") else type, "description" to description)

    /** [schema], or null. */
    fun nullable(schema: Map<String, Any?>): Map<String, Any?> = obj("anyOf" to listOf(schema, type("null")))

    fun array(items: Map<String, Any?>): Map<String, Any?> = obj("type" to "array", "items" to items)

    /** An object of [properties], the [required] ones required. */
    fun objectSchema(
        properties: Map<String, Any?>,
        required: List<String> = emptyList(),
        description: String? = null,
    ): Map<String, Any?> = obj(
        "type" to "object",
        "description" to description,
        "properties" to properties,
        "required" to required.takeIf { it.isNotEmpty() },
    )

    /** A strict object of [properties] that refuses unknown keys (`additionalProperties: false`). */
    fun closedObject(
        properties: Map<String, Any?>,
        required: List<String> = emptyList(),
        description: String? = null,
    ): Map<String, Any?> = objectSchema(properties, required, description) + ("additionalProperties" to false)

    /** A JSON string equal to [value]. */
    fun constString(value: String): Map<String, Any?> = obj("type" to "string", "const" to value)

    /** A closed JSON string enumeration of [values]. */
    fun enumString(values: List<String>, description: String? = null): Map<String, Any?> =
        obj("type" to "string", "enum" to values, "description" to description)

    /**
     * A value its Kotlin type keeps open, whose cases a minor may add to (#7317): a string with its known [values], so
     * that a client a generator builds reads a later minor's value. Written as a plain `string`, which every generator
     * reads as open, with the values in `examples` (JSON Schema 2020-12, OpenAPI 3.1's) and in the description: an
     * `enum` would close it, and an `anyOf` of an `enum` and a `string` is read unevenly.
     */
    fun open(values: List<String>, what: String): Map<String, Any?> = obj(
        "type" to "string",
        "description" to "$what Known values: ${values.joinToString { "`$it`" }}. $OPEN_VALUE",
        "examples" to values,
    )

    /** An object whose every value is [values]: a map. */
    fun map(values: Map<String, Any?>): Map<String, Any?> = obj("type" to "object", "additionalProperties" to values)

    /** The sentence every open value's description ends with ([open]). */
    private const val OPEN_VALUE =
        "A later minor may add a value, which a client reads leniently, as one it does not know."
}
