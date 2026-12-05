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

package me.ahoo.wow.manifest.tools

import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.ser.BeanPropertyWriter

/*
 * How a property's own annotations and the mapper's configuration make Jackson write or read the property's value at
 * its position: whole, by a serializer or deserializer of the property's own, or as its declared type. The walk
 * ([WrittenModelWalk]) and [GrowingTypes] ask the same, so that the walk goes on to no type [GrowingTypes] leaves out.
 */

/**
 * Whether [writing]'s writer writes the value of the property [accessor] reads by a serializer or converter of the
 * property's own, or each element of its container by the property's `contentUsing` or content converter, building none
 * of it. Not a reference's content: the walk reads it as the content's own type.
 */
internal fun isWrittenWhole(writing: SerializationContext, accessor: AnnotatedMember?): Boolean = accessor != null &&
    attempt {
        val introspector = writing.annotationIntrospector
        val config = writing.config
        introspector.findSerializer(config, accessor)
            ?: introspector.findSerializationConverter(config, accessor)
            ?: (
                introspector.findContentSerializer(config, accessor)
                    ?: introspector.findSerializationContentConverter(config, accessor)
                )?.takeIf { accessor.type.isContainerType }
    } != null

/**
 * Whether [reading]'s reader reads a value of [type] that the property [member] sets by a deserializer or converter of
 * the property's own, or each element of its container by the property's `contentUsing` or content converter.
 */
internal fun isReadWhole(reading: DeserializationContext, member: AnnotatedMember?, type: JavaType): Boolean =
    member != null && attempt {
        val introspector = reading.annotationIntrospector
        val config = reading.config
        introspector.findDeserializer(config, member)
            ?: introspector.findDeserializationConverter(config, member)
            ?: (
                introspector.findContentDeserializer(config, member)
                    ?: introspector.findDeserializationContentConverter(config, member)
                )?.takeIf { type.isContainerType }
    } != null

/**
 * Whether [writing]'s writer writes the content of a container [property] writes as its declared type, as Jackson
 * decides there: where the property's writer has a serialization type (`PropertyBuilder`: the property's or its class's
 * `typing`, an `as`), each container in it with it; and under `USE_STATIC_TYPING`, which builds every container's
 * serializer static, a property's `typing = DYNAMIC` notwithstanding. Not from the container's serializer: Jackson
 * keeps one serializer of a container type, static or not, built for the position it resolves first, and the walk's own
 * lookups build one for a position Jackson resolves only as it writes a value.
 */
internal fun isStaticContent(writing: SerializationContext, property: BeanProperty?): Boolean =
    property is BeanPropertyWriter &&
        (property.serializationType != null || writing.isEnabled(MapperFeature.USE_STATIC_TYPING))

/**
 * Whether [writing]'s writer writes the content of a reference [property] writes as its declared type, as
 * `ReferenceTypeSerializer._useStatic` decides: where the type its serializer was built for, [referred], is static (an
 * `as`, a `typing`, as the writer resolved the reference's type first), where the property's own `typing` says so, else
 * under the mapper's `USE_STATIC_TYPING`.
 */
internal fun isStaticReference(writing: SerializationContext, referred: JavaType, property: BeanProperty?): Boolean {
    val introspector = writing.annotationIntrospector
    val typing = property?.member?.let { attempt { introspector.findSerializationTyping(writing.config, it) } }
    return referred.useStaticType() || typing == JsonSerialize.Typing.STATIC ||
        typing != JsonSerialize.Typing.DYNAMIC && writing.isEnabled(MapperFeature.USE_STATIC_TYPING)
}
