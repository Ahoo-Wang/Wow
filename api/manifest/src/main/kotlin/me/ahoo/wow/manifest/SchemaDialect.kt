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
 * The closed vocabulary of the JSON Schema dialect the Manifest's `$defs` are written in: every keyword a definition
 * may carry, each with the [Role] it plays, JSON Schema 2020-12's and Wow's own `x-wow-*` alike. The readers of a
 * definition take the keywords of a role from here ([keywords]), so a classification of the dialect is written once,
 * and `SchemaDialectTest` (in `manifest-tools`) holds this vocabulary to the meta-schema of what the Manifest's
 * writer writes.
 */
@InternalWowApi
object SchemaDialect {
    /** Per-value descriptions of an enumeration (`x-wow-enum-descriptions`), keyed by wire value. */
    const val ENUM_DESCRIPTIONS: String = "x-wow-enum-descriptions"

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

        /** The class a definition describes (`x-wow-class`). */
        WOW_CLASS,

        /** What a value means to a read: its sensitivity and mask, its semantic type. */
        WOW_VALUE,

        /** How a read names or finds a value: its earlier paths, its words, the state's indexes. */
        WOW_QUERY,

        /** Which stored names a class answers for that it has no property of: those it gives up, those it reads as one. */
        WOW_STORED,

        /** A keyword of the document that holds definitions, never of a definition (`$schema`, `$id`, `$defs`). */
        DOCUMENT,
    }

    /** Every keyword of the dialect, with its role, in the order the readers walk the ones they walk. */
    val KEYWORDS: Map<String, Role> = linkedMapOf(
        "\$ref" to Role.REFERENCE,
        "type" to Role.SHAPE,
        "enum" to Role.SHAPE,
        "const" to Role.SHAPE,
        "properties" to Role.SHAPE,
        "items" to Role.SHAPE,
        "additionalProperties" to Role.SHAPE,
        "propertyNames" to Role.SHAPE,
        "prefixItems" to Role.POSITION,
        "allOf" to Role.PART,
        "anyOf" to Role.ALTERNATIVE,
        "oneOf" to Role.ALTERNATIVE,
        "required" to Role.STRUCTURE,
        "\$comment" to Role.ANNOTATION,
        "title" to Role.ANNOTATION,
        "description" to Role.ANNOTATION,
        ENUM_DESCRIPTIONS to Role.ANNOTATION,
        "default" to Role.ANNOTATION,
        "examples" to Role.ANNOTATION,
        "deprecated" to Role.ANNOTATION,
        "readOnly" to Role.ANNOTATION,
        "writeOnly" to Role.ANNOTATION,
        "minLength" to Role.LOWER_BOUND,
        "minItems" to Role.LOWER_BOUND,
        "minProperties" to Role.LOWER_BOUND,
        "minimum" to Role.LOWER_BOUND,
        "exclusiveMinimum" to Role.LOWER_BOUND,
        "maxLength" to Role.UPPER_BOUND,
        "maxItems" to Role.UPPER_BOUND,
        "maxProperties" to Role.UPPER_BOUND,
        "maximum" to Role.UPPER_BOUND,
        "exclusiveMaximum" to Role.UPPER_BOUND,
        "pattern" to Role.CONSTRAINT,
        "multipleOf" to Role.CONSTRAINT,
        "format" to Role.FORMAT,
        "uniqueItems" to Role.UNIQUE,
        CLASS_KEYWORD to Role.WOW_CLASS,
        "x-wow-sensitive" to Role.WOW_VALUE,
        "x-wow-mask" to Role.WOW_VALUE,
        "x-wow-temporal" to Role.WOW_VALUE,
        "x-wow-decimal" to Role.WOW_VALUE,
        "x-wow-money" to Role.WOW_VALUE,
        "x-wow-duration" to Role.WOW_VALUE,
        "x-wow-reference" to Role.WOW_VALUE,
        "x-wow-alias" to Role.WOW_QUERY,
        "x-wow-text" to Role.WOW_QUERY,
        "x-wow-index" to Role.WOW_QUERY,
        "x-wow-given-up" to Role.WOW_STORED,
        "x-wow-json-alias" to Role.WOW_STORED,
        "\$schema" to Role.DOCUMENT,
        "\$id" to Role.DOCUMENT,
        "\$defs" to Role.DOCUMENT,
    )

    /** The keywords of [roles], in [KEYWORDS]' order. */
    fun keywords(vararg roles: Role): List<String> = KEYWORDS.filterValues { it in roles }.keys.toList()
}
