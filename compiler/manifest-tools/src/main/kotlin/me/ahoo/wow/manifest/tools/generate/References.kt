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

import me.ahoo.wow.manifest.tools.schema.WireTypes
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType

/**
 * The references (an `Optional`, an `AtomicReference`, an `OptionalInt`) Wow's JSON writes as what they refer to, by
 * Jackson's own answer for each type.
 */
internal object References {
    /** Whether Wow's JSON writes a value of [type] as what it refers to. */
    fun isReference(type: SchemaType): Boolean = javaTypeOf(type).isReferenceType

    /**
     * What a value of [type] refers to: its one argument, or the scalar a type of none refers to; null for a type that
     * is no reference, or whose referent no schema tells.
     */
    fun referentOf(type: SchemaType): SchemaType? {
        val reference = javaTypeOf(type)
        if (!reference.isReferenceType) return null
        val referenced = reference.referencedType
        val argument = type.arguments.singleOrNull()?.takeIf { javaTypeOf(it) == referenced }
        return when {
            argument != null -> argument.takeUnless { isReference(it.value) }
            type.arguments.isNotEmpty() -> null
            else -> referenced.rawClass.takeIf { it.isPrimitive || it in WireTypes.SCALARS }?.let(SchemaTypes::of)
        }
    }

    /** Whether the values of [type] hold a reference, through their containers. */
    fun isAmongValues(type: SchemaType): Boolean {
        var current = type.value
        val seen = HashSet<SchemaType>()
        while (seen.add(current)) {
            if (isReference(current)) return true
            val contained = when {
                current.component != null -> current.component
                current.isMap -> SchemaTypes.argumentFor(current, Map::class.java, 1)
                current.isCollection -> SchemaTypes.argumentFor(current, Collection::class.java, 0)
                isIterated(current.raw) -> current.arguments.singleOrNull()
                else -> null
            } ?: return false
            current = contained.value
        }
        return false
    }

    /**
     * Whether a value declared as [type] itself, not as a class that implements it, is written as its elements: an
     * `Iterable` or a `Sequence`.
     */
    fun isIterated(type: Class<*>): Boolean = type == Iterable::class.java || type == Sequence::class.java

    private fun javaTypeOf(type: SchemaType): JavaType {
        val factory = StateJson.mapper.typeFactory
        return when {
            type.component != null -> factory.constructArrayType(javaTypeOf(type.component))
            type.arguments.isEmpty() -> factory.constructType(type.raw)
            else -> factory.constructParametricType(type.raw, *type.arguments.map(::javaTypeOf).toTypedArray())
        }
    }
}
