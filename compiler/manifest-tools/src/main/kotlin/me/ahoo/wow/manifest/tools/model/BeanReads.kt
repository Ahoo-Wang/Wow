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

import com.fasterxml.jackson.annotation.Nulls
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.PropertyMetadata
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.deser.AbstractDeserializer
import tools.jackson.databind.deser.SettableBeanProperty
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.impl.NullsAsEmptyProvider
import tools.jackson.databind.deser.impl.NullsConstantProvider
import tools.jackson.databind.deser.impl.ObjectIdValueProperty
import tools.jackson.databind.deser.std.ContainerDeserializerBase
import tools.jackson.databind.deser.std.StdConvertingDeserializer
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.util.Converter
import tools.jackson.databind.util.IgnorePropertiesUtil
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

// What a bean's reader reads, as the walk of what is written and read asks it ([WrittenModelWalk]): its kind, what it
// sets, how it handles a null, and the ignorals and inclusions its holder declares.

/** Whether Jackson has no deserializer for a value, only [AbstractDeserializer], or an uninstantiable container reader. */
internal fun isUnreadable(raw: ValueDeserializer<*>?): Boolean = when (raw) {
    null, is AbstractDeserializer -> true
    is ContainerDeserializerBase<*> -> raw.valueInstantiator?.let { !it.canInstantiate() } == true
    else -> false
}

internal fun readerKindOf(raw: ValueDeserializer<*>?, bean: BeanDeserializerBase?): Node.ReaderKind = when {
    isUnreadable(raw) -> Node.ReaderKind.UNREADABLE
    bean == null -> Node.ReaderKind.CUSTOM
    readsProperties(bean) -> Node.ReaderKind.PROPERTIES
    else -> Node.ReaderKind.DELEGATING
}

/** The class [raw], a converter's deserializer, reads by its properties before it converts; null for any other. */
internal fun convertedFrom(raw: ValueDeserializer<*>?): JavaType? =
    ((raw as? StdConvertingDeserializer<*>)?.delegatee as? BeanDeserializerBase)?.valueType

/** Whether [settable] reads its value through [AbstractDeserializer] or an uninstantiable container reader with no type id. */
internal fun hasAbstractDeserializer(settable: SettableBeanProperty?): Boolean =
    settable != null && !settable.hasValueTypeDeserializer() && isUnreadable(settable.valueDeserializer)

/** Whether [member] names a concrete value reader (`@JsonDeserialize(as|using|converter)`). */
internal fun hasValueReader(member: AnnotatedMember?): Boolean {
    val ann = member?.getAnnotation(JsonDeserialize::class.java) ?: return false
    return ann.`as`.java != Void::class.java ||
        ann.using.java != ValueDeserializer.None::class.java ||
        ann.converter.java != Converter.None::class.java
}

/** Whether [member] names a concrete content reader (`@JsonDeserialize(contentAs|contentUsing|contentConverter)`). */
internal fun hasContentReader(member: AnnotatedMember?): Boolean {
    val ann = member?.getAnnotation(JsonDeserialize::class.java) ?: return false
    return ann.contentAs.java != Void::class.java ||
        ann.contentUsing.java != ValueDeserializer.None::class.java ||
        ann.contentConverter.java != Converter.None::class.java
}

/**
 * Whether [raw] can read a JSON object: true for any non-bean deserializer (custom, converter, enum, etc.), or for a
 * [BeanDeserializerBase] whose `ValueInstantiator` has a delegate creator taking a non-scalar/custom-deserialized type
 * (Jackson prefers a delegate creator over properties/default), or otherwise a properties or default creator; false
 * when Jackson's bean deserializer only accepts scalars (including `UUID`, `Instant`, `enum`, etc.) or nothing.
 */
internal fun canReadObject(
    raw: ValueDeserializer<*>?,
    reading: DeserializationContext,
    lookups: WrittenLookups,
): Boolean {
    val bean = raw as? BeanDeserializerBase ?: return true
    val creators = bean.valueInstantiator ?: return false
    if (creators.canCreateUsingDelegate()) {
        val delegate = creators.getDelegateType(reading.config) ?: return true
        val delegateRaw = delegate.rawClass
        if (!delegateRaw.isEnum && delegateRaw !in WireScalars.SCALARS) return true
        val delegateReader = lookups.readerOf(delegate, null) ?: return false
        val name = delegateReader.javaClass.name
        return !name.startsWith("tools.jackson.") && !name.startsWith("me.ahoo.wow.spi.json.")
    }
    return creators.canCreateFromObjectWith() || creators.canCreateUsingDefault()
}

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

/**
 * Whether the container reader of a property of [metadata] refuses a JSON `null` element or map value. Jackson gives the
 * property's one answer to the reader of each container nested in it, whatever that one's own type says.
 */
internal fun refusesNullContent(metadata: PropertyMetadata?): Boolean = metadata?.contentNulls == Nulls.FAIL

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
