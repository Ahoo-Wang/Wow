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

import com.fasterxml.jackson.annotation.Nulls
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.AbstractDeserializer
import tools.jackson.databind.deser.SettableBeanProperty
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.impl.NullsAsEmptyProvider
import tools.jackson.databind.deser.impl.NullsConstantProvider
import tools.jackson.databind.deser.impl.ObjectIdValueProperty
import tools.jackson.databind.deser.std.StdConvertingDeserializer
import tools.jackson.databind.util.IgnorePropertiesUtil
import me.ahoo.wow.manifest.tools.probe.WrittenNode as Node

// What a bean's reader reads, as the walk of what is written and read asks it ([WrittenModelWalk]): its kind, what it
// sets, how it handles a null, and the ignorals and inclusions its holder declares.

internal fun readerKindOf(raw: ValueDeserializer<*>?, bean: BeanDeserializerBase?): Node.ReaderKind = when {
    raw == null || raw is AbstractDeserializer -> Node.ReaderKind.UNREADABLE
    bean == null -> Node.ReaderKind.CUSTOM
    readsProperties(bean) -> Node.ReaderKind.PROPERTIES
    else -> Node.ReaderKind.DELEGATING
}

/** The class [raw], a converter's deserializer, reads by its properties before it converts; null for any other. */
internal fun convertedFrom(raw: ValueDeserializer<*>?): JavaType? =
    ((raw as? StdConvertingDeserializer<*>)?.delegatee as? BeanDeserializerBase)?.valueType

/** Whether [settable] reads its value through Jackson's placeholder [AbstractDeserializer] with no type id. */
internal fun hasAbstractDeserializer(settable: SettableBeanProperty?): Boolean =
    settable != null && !settable.hasValueTypeDeserializer() && settable.valueDeserializer is AbstractDeserializer

/**
 * Whether [deserializer] reads an object property by property, as Jackson does with no delegating creator and a
 * creator of properties or none: a delegating creator, or one only of a scalar, reads the value whole.
 */
private fun readsProperties(deserializer: BeanDeserializerBase): Boolean {
    val creators = deserializer.valueInstantiator ?: return false
    return !creators.canCreateUsingDelegate() && (creators.canCreateFromObjectWith() || creators.canCreateUsingDefault())
}

/**
 * What the bean's reader sets, by name. An object id's property is the object's identity, not a property; an
 * unwrapped creator parameter is its unwrapped property's. For a Java record, Jackson's property-based creator
 * also drops creator parameters excluded by contextual `@JsonIgnoreProperties` / `@JsonIncludeProperties`.
 */
internal fun settablesOf(
    deserializer: BeanDeserializerBase?,
    readType: JavaType,
    holderReadIgnored: Set<String>,
    holderIncluded: Set<String>?,
): List<SettableBeanProperty> = deserializer?.let { bean ->
    val creators = bean.creatorProperties().asSequence().filterNot { prop ->
        readType.isRecordType && IgnorePropertiesUtil.shouldIgnore(prop.name, holderReadIgnored, holderIncluded)
    }
    (bean.properties().asSequence() + creators)
        .filterNot { it is ObjectIdValueProperty }.distinctBy { it.name }.toList()
}.orEmpty()

/** How [settable]'s reader handles a JSON `null`: sets it, skips it (`Nulls.SKIP`), or replaces it (`Nulls.AS_EMPTY`). */
internal fun nullHandlingOf(settable: SettableBeanProperty?): Node.NullHandling {
    if (settable == null) return Node.NullHandling.SET
    val provider = attempt { settable.nullValueProvider }
    if (provider != null && NullsConstantProvider.isSkipper(provider)) return Node.NullHandling.SKIP
    if (provider is NullsAsEmptyProvider) return Node.NullHandling.AS_EMPTY
    return when (settable.metadata?.valueNulls) {
        Nulls.SKIP -> Node.NullHandling.SKIP
        Nulls.AS_EMPTY -> Node.NullHandling.AS_EMPTY
        else -> Node.NullHandling.SET
    }
}

/** How [settable]'s container reader handles a JSON `null` element or map value (`@JsonSetter(contentNulls = ...)`). */
internal fun contentNullHandlingOf(settable: SettableBeanProperty?): Node.NullHandling =
    when (settable?.metadata?.contentNulls) {
        Nulls.SKIP -> Node.NullHandling.SKIP
        Nulls.AS_EMPTY -> Node.NullHandling.AS_EMPTY
        else -> Node.NullHandling.SET
    }

internal fun holderReadIgnoredOf(
    reading: tools.jackson.databind.DeserializationContext,
    readProperty: BeanProperty?,
): Set<String> = readProperty?.member?.let { member ->
    attempt {
        reading.annotationIntrospector.findPropertyIgnoralByName(reading.config, member)
            .findIgnoredForDeserialization()
    }
}.orEmpty()

internal fun holderWriteIgnoredOf(
    config: tools.jackson.databind.SerializationConfig,
    introspector: tools.jackson.databind.AnnotationIntrospector,
    property: BeanProperty?,
): Set<String> = property?.member?.let { member ->
    attempt { introspector.findPropertyIgnoralByName(config, member).findIgnoredForSerialization() }
}.orEmpty()

/**
 * Whether [readProperty] has the class it holds pass over names that class does not know, as [reading] takes its marks: by
 * a list of what is read of it, or by `ignoreUnknown`, which only a command's reader takes.
 */
internal fun passesOverOf(
    reading: tools.jackson.databind.DeserializationContext,
    readProperty: BeanProperty?,
): Boolean = readProperty?.member?.let { member ->
    attempt {
        val introspector = reading.annotationIntrospector
        introspector.findPropertyInclusionByName(reading.config, member).included != null ||
            introspector.findPropertyIgnoralByName(reading.config, member).ignoreUnknown
    }
} == true

internal fun holderIncludedOf(
    reading: tools.jackson.databind.DeserializationContext,
    config: tools.jackson.databind.SerializationConfig,
    introspector: tools.jackson.databind.AnnotationIntrospector,
    readProperty: BeanProperty?,
    property: BeanProperty?,
): Set<String>? {
    val readIncluded = readProperty?.member?.let { member ->
        attempt { reading.annotationIntrospector.findPropertyInclusionByName(reading.config, member).included }
    }
    val writeIncluded = property?.member?.let { member ->
        attempt { introspector.findPropertyInclusionByName(config, member).included }
    }
    return IgnorePropertiesUtil.combineNamesToInclude(readIncluded, writeIncluded)
}
