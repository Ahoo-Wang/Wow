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
 * The closed vocabulary of the JSON Schema dialect the Manifest's `$defs` and inline service-route schemas are written
 * in: every keyword a definition may carry, each with the [Role] it plays, JSON Schema 2020-12's and Wow's own
 * `x-wow-*` alike. The readers of a definition take the keywords of a role from here ([keywords]), the runtime doors
 * validate against the same table ([problems]), and [ManifestSchema] publishes it to `manifest.schema.json`.
 */
@InternalWowApi
object SchemaDialect {
    /** The prefix of every Wow-specific JSON Schema keyword in `$defs`. */
    const val WOW_PREFIX: String = "x-wow-"

    /** The JVM binary class name a definition describes (`x-wow-class`). */
    const val CLASS: String = "x-wow-class"

    /** Property names a class gives up via `@JsonIgnoreProperties` (`x-wow-given-up`). */
    const val GIVEN_UP: String = "x-wow-given-up"

    /** Former property names read via `@JsonAlias` (`x-wow-json-alias`). */
    const val JSON_ALIAS: String = "x-wow-json-alias"

    /** Non-plain Jackson reader shape (`x-wow-json-reader`). */
    const val JSON_READER: String = "x-wow-json-reader"

    /** Field sensitivity classification (`x-wow-sensitive`). */
    const val SENSITIVE: String = "x-wow-sensitive"

    /** Masking rule for a sensitive field (`x-wow-mask`). */
    const val MASK: String = "x-wow-mask"

    /** Temporal representation metadata (`x-wow-temporal`). */
    const val TEMPORAL: String = "x-wow-temporal"

    /** Exact decimal scale metadata (`x-wow-decimal`). */
    const val DECIMAL: String = "x-wow-decimal"

    /** Monetary amount metadata (`x-wow-money`). */
    const val MONEY: String = "x-wow-money"

    /** Duration unit metadata (`x-wow-duration`). */
    const val DURATION: String = "x-wow-duration"

    /** Aggregate reference metadata (`x-wow-reference`). */
    const val REFERENCE: String = "x-wow-reference"

    /** Query field aliases (`x-wow-alias`). */
    const val ALIAS: String = "x-wow-alias"

    /** Full-text searchable string marker (`x-wow-text`). */
    const val TEXT: String = "x-wow-text"

    /** Declared state query indexes (`x-wow-index`). */
    const val INDEX: String = "x-wow-index"

    /** Per-value descriptions of an enumeration (`x-wow-enum-descriptions`), keyed by wire value. */
    const val ENUM_DESCRIPTIONS: String = "x-wow-enum-descriptions"

    /** Where a polymorphic union carries its type id (`x-wow-type-id`). */
    const val TYPE_ID: String = "x-wow-type-id"

    /** What a keyword of a definition does. */
    @InternalWowApi
    enum class Role {
        /** The definition another names (`$ref`). */
        REFERENCE,

        /** What a value is: its type, its values, its properties, its items, its map values and their keys. */
        SHAPE,

        /** A tuple's positions (`prefixItems`), read at the array's path. */
        POSITION,

        /** Schemas a value matches all of (`allOf`), read at the path they are at. */
        PART,

        /** Schemas a value matches one of (`anyOf`, `oneOf`), read at the path they are at. */
        ALTERNATIVE,

        /** The properties an object holds (`required`). */
        STRUCTURE,

        /** What a value is said to be, which no rule of its values reads: a title, a description, `readOnly`. */
        ANNOTATION,

        /** A bound a larger value of narrows: a raised one accepts fewer values. */
        LOWER_BOUND,

        /** A bound a smaller value of narrows: a lowered one accepts fewer values. */
        UPPER_BOUND,

        /** Another constraint a value is checked against as it is written: a pattern, a multiple. */
        CONSTRAINT,

        /** How a value is decoded (`format`). */
        FORMAT,

        /** That a list holds no value twice (`uniqueItems`), which Wow writes for a set. */
        UNIQUE,

        /** The class a definition describes (`x-wow-class`), and how Jackson reads an object of it. */
        WOW_CLASS,

        /** What a value means to a read: its sensitivity and mask, its semantic type. */
        WOW_VALUE,

        /** How a read names or finds a value: its earlier paths, its words, the state's indexes. */
        WOW_QUERY,

        /** A keyword of the document that holds definitions, never of a definition (`$schema`, `$id`, `$defs`). */
        DOCUMENT,
    }

    /** Every keyword of the dialect, with its role, in the order the readers walk the ones they walk. */
    val KEYWORDS: Map<String, Role> = SchemaDialectCheck.TABLE.mapValuesTo(LinkedHashMap()) { it.value.role }

    /** Every `x-wow-*` keyword of the Manifest's schema dialect, derived from [KEYWORDS]. */
    val WOW_KEYWORDS: Set<String> = KEYWORDS.keys.filterTo(LinkedHashSet()) { it.startsWith(WOW_PREFIX) }

    /** The keywords of [roles], in [KEYWORDS]' order. */
    fun keywords(vararg roles: Role): List<String> = KEYWORDS.filterValues { it in roles }.keys.toList()

    /**
     * What puts [schema] outside the Manifest's `$defs` dialect at [place]; empty when [schema] is valid (#10490).
     *
     * When [later] is null, unknown `x-wow-*` keywords, enum values, members, and shapes are refused (for a node's own
     * fragment, a declared override, or a build output). When [later] is non-null, unknown `x-wow-*` keywords and
     * forward-compatible extensions inside known `x-wow-*` keywords (unknown enum values, extra object properties, or
     * unrecognized variants) are told to [later] and accepted (for a peer's contract or fetched Manifest from a later
     * minor). Unknown plain JSON Schema keywords, invalid plain values, and wrong primitive types are always refused.
     */
    fun problems(schema: Any?, place: String = "", later: ((String) -> Unit)? = null): List<String> =
        SchemaDialectCheck.problems(schema, place, later)

    /**
     * What puts any `$defs` entry or inline service-route schema of [manifest] outside the dialect; empty when every
     * schema conforms (#10490). See [problems] for [later].
     */
    fun problems(manifest: Manifest, later: ((String) -> Unit)? = null): List<String> {
        val out = mutableListOf<String>()
        manifest.defs.forEach { (key, definition) ->
            out += problems(definition, "\$defs.$key", later)
        }
        manifest.contexts.forEach { context ->
            context.routes.forEach { route ->
                val at = "contexts[${context.name}].routes[${route.name}]"
                route.parameters.forEach { param ->
                    out += problems(param.schema, "$at.parameters[${param.name}].schema", later)
                }
                route.request?.let { out += problems(it, "$at.request", later) }
                route.response?.let { out += problems(it, "$at.response", later) }
            }
        }
        return out
    }

    /** Fails with [IllegalArgumentException] when any schema of [manifest] is outside the dialect (#10490). */
    internal fun requireValid(manifest: Manifest, later: ((String) -> Unit)? = null) {
        val problems = problems(manifest, later)
        require(problems.isEmpty()) {
            "The Manifest holds schemas outside Wow's schema dialect:\n" + problems.joinToString("\n") { "- $it" }
        }
    }

    /** The published JSON Schema 2020-12 definition of a dialect schema (`ManifestSchema.SCHEMA`). */
    internal fun definition(): Map<String, Any?> = SchemaDialectCheck.definition()

    /** Single-subschema keywords of the dialect (`items`, `additionalProperties`, `propertyNames`). */
    internal fun singleSubschemaKeywords(): Set<String> = SchemaDialectCheck.singleSubschemaKeywords()

    /** Child-schema multiplicity of every non-document dialect keyword (`one`, `list`, `named`, `value`). */
    fun childShapes(): Map<String, String> = SchemaDialectCheck.childShapes()
}
