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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.manifest.tools.schema.ValueClassJson
import me.ahoo.wow.manifest.tools.schema.ValueClassTypes
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.deser.SettableBeanProperty
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.ser.std.StdConvertingSerializer
import me.ahoo.wow.manifest.tools.probe.WrittenNode as Node

/**
 * Second-phase walk queue for the held value of each `@JvmInline value class` that Wow's JSON writes as what it holds
 * (#11248). Recording held places in phase one and walking them in phase two keeps [WrittenModel.objects] unchanged
 * for round-trip checks while letting parity walks inspect held beans, containers, and polymorphic unions at their
 * exact property positions.
 */
internal class HeldValues(
    private val writing: SerializationContext,
    private val lookups: WrittenLookups,
) {
    /** Deduplication key for a held place so recursive value classes terminate on the same [Node.Declared.ref]. */
    data class Place(
        val type: JavaType,
        val member: AnnotatedMember?,
        val readMember: AnnotatedMember?,
        val typed: Boolean,
        val checkMapKey: Boolean,
    )

    private val nodes = mutableListOf<Node?>()
    private val refs = HashMap<Place, Int>()
    private val queue = mutableListOf<Pair<Int, () -> Node>>()

    /** Whether Jackson writes [valueClass] via Wow's `ValueClasses$Writer` (as what it holds, never custom JSON). */
    fun isWrittenAsHeld(valueClass: Class<*>): Boolean =
        lookups.plainOf(writing.constructType(valueClass))?.let(WrittenModelWalkHelpers::isValueClassWriter) == true

    /** Whether [serializer] boxes a value class that Wow's `ValueClasses$Writer` writes as what it holds. */
    fun isConvertedHeld(serializer: StdConvertingSerializer): Boolean {
        val converter = serializer.converter
        val boxedClass = attempt { converter.javaClass.getMethod("getBoxedClass").invoke(converter) as? Class<*> }
        return boxedClass != null && isWrittenAsHeld(boxedClass)
    }

    /**
     * The held container type when [type] is a boxed collection or map value class written by `ValueClasses$Writer`;
     * null for every other declared value.
     */
    fun boxedContainerHeld(type: JavaType, serializer: ValueSerializer<*>, declared: Node.Declared): JavaType? {
        val isContainer = Collection::class.java.isAssignableFrom(type.rawClass) ||
            Map::class.java.isAssignableFrom(type.rawClass)
        return declared.held?.takeIf { isContainer && WrittenModelWalkHelpers.isValueClassWriter(serializer) }
    }

    /**
     * The type Jackson reads for a write-only creator parameter [settable] when [settable] is an unboxed value class
     * without a custom `@JsonDeserialize`: its single-argument `@JsonCreator` parameter type when one exists, else its
     * unboxed JVM held type. Null when boxed, non-value-class, custom-deserialized, or ambiguously constructed.
     */
    fun unboxedType(settable: SettableBeanProperty): JavaType? {
        val declared = settable.type
        if (!ValueClassTypes.isValueClass(declared)) return null
        val raw = declared.rawClass
        if (ValueClassJson.isReader(raw.getAnnotation(JsonDeserialize::class.java))) return null
        val memberType = settable.member?.type?.takeIf { it.rawClass != raw } ?: return null
        val creators = ValueClassJson.creatorsOf(raw)
        if (creators.isEmpty()) return memberType
        val creator = creators.singleOrNull()?.takeIf {
            it.parameterCount == 1 && ValueClassJson.unknownParameterOf(it) == null
        } ?: return null
        return writing.typeFactory.resolveMemberType(creator.genericParameterTypes.single(), declared.bindings)
    }

    /** Returns the index of [place]'s held node, queueing [walk] on first sight. */
    fun refAt(place: Place, walk: () -> Node): Int {
        refs[place]?.let { return it }
        val ref = nodes.size
        nodes += null
        refs[place] = ref
        queue += ref to walk
        return ref
    }

    /** Walks all queued held places (including any newly queued during phase two) and returns their nodes by index. */
    fun walked(): List<Node> {
        var index = 0
        while (index < queue.size) {
            val (ref, walk) = queue[index++]
            nodes[ref] = walk()
        }
        return nodes.requireNoNulls()
    }
}
