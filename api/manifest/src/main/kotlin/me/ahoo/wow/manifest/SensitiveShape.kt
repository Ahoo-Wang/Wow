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

/** What a typed [Schema]'s values are, as far as string masking tells them apart. */
internal sealed interface SensitiveShape {
    /** Strings, or arrays of them at any depth, or alternatives of those: what a mask rule sits on. */
    fun isStrings(): Boolean = false

    /** Whether a read masks these values. */
    fun admitted(): Boolean = isStrings()

    /** Where a rule on these values lands from [path]: on strings there, a map's values, each alternative. */
    fun landings(path: String): List<String> = listOf(path)

    fun describe(): String

    data object Unknown : SensitiveShape {
        override fun describe() = "values of no known type"
    }

    data object Null : SensitiveShape {
        override fun describe() = "nulls"
    }

    data class Scalar(val types: Set<String>) : SensitiveShape {
        override fun isStrings() = types == setOf("string")

        /** This and [other], parts of one schema: what `type` names narrowed by what a `const` or `enum` does. */
        fun merge(other: Scalar) = Scalar(types intersect other.types)

        override fun describe() = "${types.joinToString(" or ")} values"
    }

    data class Array(val items: SensitiveShape) : SensitiveShape {
        override fun isStrings() = items.isStrings()

        override fun describe() = "an array of ${items.describe()}"
    }

    data class Object(val named: Boolean, val values: SensitiveShape?) : SensitiveShape {
        private val map: SensitiveShape? get() = values?.takeIf { !named }

        override fun admitted() = map?.admitted() == true

        override fun landings(path: String): List<String> = map?.landings("$path{}") ?: listOf(path)

        override fun describe() = map?.let { "a map of ${it.describe()}" } ?: "objects"
    }

    data class Union(val alternatives: List<SensitiveShape>) : SensitiveShape {
        override fun isStrings() = alternatives.all { it.isStrings() }

        override fun admitted() = alternatives.all { it.admitted() }

        override fun landings(path: String): List<String> = alternatives.flatMap { it.landings(path) }.distinct()

        override fun describe() = "alternatives of ${alternatives.joinToString(" and ") { it.describe() }}"
    }

    companion object {
        /** The [SensitiveShape] of a typed [Schema], combining its `type`, `$ref`, `allOf`, `anyOf` and `oneOf`. */
        fun of(schema: Schema, resolving: Set<String>): SensitiveShape {
            val parts = buildList {
                structure(schema, resolving)?.let(::add)
                schema.refKey?.let { key ->
                    add(
                        if (key in resolving) {
                            Unknown
                        } else {
                            schema.owner[key]?.let { of(it, resolving + key) } ?: Unknown
                        },
                    )
                }
                (schema["allOf"] as? List<*>)?.forEach { add(ofRaw(it, schema.owner, resolving)) }
                SensitiveSchemas.ALTERNATIVES.forEach { keyword ->
                    (schema[keyword] as? List<*>)?.takeIf { it.isNotEmpty() }?.let { branches ->
                        add(anyOf(branches.map { ofRaw(it, schema.owner, resolving) }))
                    }
                }
            }
            return parts.reduceOrNull(::merge) ?: Unknown
        }

        private fun ofRaw(node: Any?, owner: Schemas, resolving: Set<String>): SensitiveShape =
            (node as? Map<*, *>)?.let { of(owner.of(it), resolving) } ?: Unknown

        private fun structure(schema: Schema, resolving: Set<String>): SensitiveShape? {
            val rawType = schema["type"]
            if (rawType !is String && rawType !is List<*>) return untyped(schema, resolving)
            val types = schema.types
            val shapes = buildList {
                types.filter { it.isScalar }.mapTo(LinkedHashSet()) { it.keyword }
                    .takeIf { it.isNotEmpty() }?.let { add(Scalar(it)) }
                if (JsonType.OBJECT in types) add(obj(schema, resolving))
                if (JsonType.ARRAY in types) add(array(schema, resolving))
                if (JsonType.NULL in types) add(Null)
            }
            return anyOf(shapes)
        }

        /** A schema without `type`: of the kinds its keywords say, else a scalar its values narrow. */
        private fun untyped(schema: Schema, resolving: Set<String>): SensitiveShape? {
            val kinds = schema.structures
            val listed = schema.constValue?.let(::listOf) ?: schema.enumValues
            return when {
                kinds.isNotEmpty() ->
                    anyOf(kinds.map { if (it == JsonType.OBJECT) obj(schema, resolving) else array(schema, resolving) })
                listed != null -> Scalar(listed.map { JsonType.ofValue(it).keyword }.toSet())
                else -> null
            }
        }

        private fun array(schema: Schema, resolving: Set<String>): SensitiveShape {
            val rawPrefix = (schema[SensitiveSchemas.PREFIX_ITEMS] as? List<*>).orEmpty()
            val positions = (rawPrefix + listOfNotNull(schema[SensitiveSchemas.ITEMS])).map {
                ofRaw(it, schema.owner, resolving)
            }
            return Array(if (positions.isEmpty()) Unknown else anyOf(positions))
        }

        private fun obj(schema: Schema, resolving: Set<String>): SensitiveShape = Object(
            named = schema.properties.isNotEmpty(),
            values = when (val values = schema.additional) {
                is Additional.Of -> of(values.schema, resolving)
                Additional.Open -> Unknown
                Additional.Closed, Additional.Unsaid -> null
            },
        )

        private fun anyOf(branches: List<SensitiveShape>): SensitiveShape {
            val values = branches.filter { it != Null }
            return when (values.size) {
                0 -> Null
                1 -> values.single()
                else -> Union(values)
            }
        }

        /** Two parts of one schema (`allOf`, a `$ref` beside its keywords) as one; of two kinds, as no known one. */
        private fun merge(left: SensitiveShape, right: SensitiveShape): SensitiveShape = when {
            left == Unknown || left == Null -> right
            right == Unknown || right == Null || left == right -> left
            left is Scalar && right is Scalar -> left.merge(right)
            left is Array && right is Array -> Array(merge(left.items, right.items))
            left is Object && right is Object -> Object(
                left.named || right.named,
                listOfNotNull(left.values, right.values).reduceOrNull(::merge),
            )
            else -> Unknown
        }
    }
}
