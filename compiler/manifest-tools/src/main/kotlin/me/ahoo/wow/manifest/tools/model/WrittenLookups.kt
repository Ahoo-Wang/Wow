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

package me.ahoo.wow.manifest.tools.model

import com.fasterxml.jackson.annotation.JsonFormat
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.json.JsonMapper

/**
 * What a walk of the model ([WrittenModelWalk]) asks [writer] and [reader] to build, through their contexts [writing]
 * and [reading], each in [built]: the serializer the writer finds at a position, kept with its refusal and why; the
 * plain serializer of a type; the reader's deserializer of a type.
 */
internal class WrittenLookups(
    private val writer: JsonMapper,
    private val reader: JsonMapper,
    private val writing: SerializationContext,
    private val reading: DeserializationContext,
) {
    /** The serializer found for each type, property and placing ([found]), none where Jackson refused to build one. */
    private val foundBy = HashMap<Triple<JavaType, AnnotatedMember?, Boolean>, ValueSerializer<*>?>()

    /** The deserializer found for each type and reading property ([readerOf]), none where Jackson refused to build one. */
    private val readerBy = HashMap<Pair<JavaType, AnnotatedMember?>, ValueDeserializer<*>?>()

    /** Those of [foundBy] Jackson refused as its stack ended ([built]). */
    private val overflowed = HashSet<Triple<JavaType, AnnotatedMember?, Boolean>>()

    /** How many times Jackson's stack ended as it built for this walk ([built]). */
    private var overflows = 0

    /**
     * The serializer the writer finds for a value of [type] as it writes it: [property]'s own value's, or its
     * container's or reference's [content], the property's annotations applied. Found once for each property and type,
     * a refusal included: Jackson builds another instance at each call, which would never end a recursive type's walk,
     * and its stack would end again at each.
     */
    fun found(type: JavaType, property: BeanProperty?, content: Boolean = false): ValueSerializer<*>? {
        val key = Triple(type, property?.member, content)
        if (key in foundBy) return foundBy[key]
        val before = overflows
        return built {
            when {
                property == null -> writing.findRootValueSerializer(type)
                content -> writing.findContentValueSerializer(type, property)
                else -> writing.findPrimaryPropertySerializer(type, property)
            }
        }.also { found ->
            foundBy[key] = found
            if (overflows != before) overflowed += key
        }
    }

    /** Why the writer has no serializer of [type] at [property]: its stack ended as it built one, or it refused. */
    fun refusedFor(type: JavaType, property: BeanProperty?): String =
        if (Triple(type, property?.member, true) in overflowed) WRITER_OVERFLOWED else NO_SERIALIZER

    /**
     * Whether [serializer], Jackson's own array's or collection's at [property], writes one that holds a single element
     * as that element alone: as those serializers decide it, by `WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED` in the property's
     * format over its handled type's, else by the writer's own feature.
     */
    fun unwrapsSingle(serializer: ValueSerializer<*>, property: BeanProperty?): Boolean {
        val handled = serializer.handledType()
        val format = property?.findPropertyFormat(writing.config, handled)
            ?: writing.config.getDefaultPropertyFormat(handled)
        return format.getFeature(JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED)
            ?: writing.isEnabled(SerializationFeature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED)
    }

    /** The serializer the writer has of a value of [type] itself, no property's annotations applied. */
    fun plainOf(type: JavaType): ValueSerializer<*>? = built { writing.findValueSerializer(type) }

    /**
     * The reader's deserializer of a value of [type] at [property] (null at the root), with the property's contextual
     * annotations (`@JsonIgnoreProperties`, `@JsonIncludeProperties`, ...) applied (#9195). Found once per type and
     * property member so recursive types reuse the same instance.
     */
    fun readerOf(type: JavaType, property: BeanProperty?): ValueDeserializer<*>? {
        val key = type to property?.member
        if (key in readerBy) return readerBy[key]
        return built(clearWriterOnException = false) {
            reading.findContextualValueDeserializer(type, property)
        }.also { readerBy[key] = it }
    }

    /**
     * Whether the reader can deserialize a map key of [keyType] at [property]: via a property-level deserializer,
     * converter, or `@JsonDeserialize(keyUsing = …)` on [members], else via Jackson's key deserializer lookup.
     */
    fun hasKeyReader(
        keyType: JavaType,
        property: BeanProperty?,
        members: List<AnnotatedMember>,
    ): Boolean {
        val introspector = reading.annotationIntrospector
        val config = reading.config
        val fromMember = members.any { member ->
            attempt {
                introspector.findDeserializer(config, member) != null ||
                    introspector.findDeserializationConverter(config, member) != null ||
                    introspector.findKeyDeserializer(config, member)
                        ?.let { reading.keyDeserializerInstance(member, it) } != null
            } == true
        }
        if (fromMember) return true
        return built(clearWriterOnException = false) { reading.findKeyDeserializer(keyType, property) } != null
    }

    /**
     * What Jackson builds in [block], a serializer or a deserializer, or null where it refuses to: by an exception, or
     * by overflowing its own stack on a class that holds a type whose arguments grow ([GrowingTypes]), as it resolves
     * the serializers of a final class's properties and every property's deserializer at once, a level deeper each
     * time. A serializer build failure clears the writer's caches, because Jackson caches a serializer before it
     * resolves it and keeps it when resolution fails (by exception or overflow, #8096 item 1), so a later walk would
     * otherwise find it half built. An overflow is counted ([overflows]) and clears the reader's caches too, because
     * without it a run of this module's tests, which overflows many times, ran out of its heap; Jackson's deserializer
     * cache drops a half-built deserializer itself.
     */
    // The one error caught, at every call that builds, [GrowingTypes]' own serializers included. The walk itself never
    // recurses without end: it answers a type whose arguments grow ([GrowingTypes]) before it goes on to its
    // properties, so an overflow met here is Jackson's own.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    fun <T> built(clearWriterOnException: Boolean = true, block: () -> T): T? = try {
        block()
    } catch (refused: Exception) {
        if (clearWriterOnException) writer.clearCaches()
        null
    } catch (refused: StackOverflowError) {
        overflows++
        writer.clearCaches()
        reader.clearCaches()
        null
    }

    private companion object {
        /** Why a value is unknown where the writer refuses to build a serializer of it, by an exception. */
        const val NO_SERIALIZER = "the writer finds no serializer of it"

        /** Why a value is unknown where the writer's stack ends as it builds a serializer of it ([built]). */
        const val WRITER_OVERFLOWED = "the writer's stack ends as it builds a serializer of it"
    }
}
