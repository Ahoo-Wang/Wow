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

import me.ahoo.wow.manifest.tools.schema.WriteOnlyAttributes
import me.ahoo.wow.manifest.tools.schema.WriteOnlyMarks
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.util.IgnorePropertiesUtil

/**
 * What Wow's JSON reads and writes of a class, as Jackson's own descriptions of it say, with the class's ignorals and
 * inclusions it applies when it builds the class's deserializer and serializer (#7835, #7849): the one answer the
 * build's checks ask, the write-only marks ([WriteOnlyMarks]), the payloads that read what their writer leaves out
 * ([UnwrittenReads]) and the access attributes that are write-only values ([WriteOnlyAttributes]).
 */
internal object JacksonReads {
    /** Jackson's description of [type] as [mapper] reads it, its creator and the properties it sets. */
    fun reading(type: Class<*>, mapper: JsonMapper = WowJson.mapper): BeanDescription {
        val config = mapper.deserializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        return introspector.introspectForDeserialization(javaType, introspector.introspectClassAnnotations(javaType))
    }

    /** Jackson's description of [type] as [mapper] writes it, the properties it gets. */
    fun writing(type: Class<*>, mapper: JsonMapper = WowJson.mapper): BeanDescription {
        val config = mapper.serializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        return introspector.introspectForSerialization(javaType, introspector.introspectClassAnnotations(javaType))
    }

    /**
     * Whether Wow's JSON reads [property], of a description for reading, from a body: Jackson leaves it a constructor
     * parameter, a setter or a field to set it by. A field Jackson keeps is one it reads into, whether or not it deems
     * the field visible: a `val`'s private field beside a getter, which Wow's JSON reads into
     * (`ALLOW_FINAL_FIELDS_AS_MUTATORS`), a write-only getter's among them. Not `couldDeserialize()`, which counts such
     * a field only when it is visible.
     */
    fun reads(property: BeanPropertyDefinition): Boolean =
        property.hasConstructorParameter() || property.hasSetter() || property.hasField()

    /** The names the class of [description], one for reading, tells Wow's JSON to leave out (`@JsonIgnoreProperties`). */
    fun ignored(description: BeanDescription, mapper: JsonMapper = WowJson.mapper): Set<String> =
        mapper.deserializationConfig().getDefaultPropertyIgnorals(description.beanClass, description.classInfo)
            ?.findIgnoredForDeserialization().orEmpty()

    /**
     * The other names each property of [description], one for reading, is read from (`@JsonAlias`): none for a class
     * read through a builder, whose own names count. One the class computes, gives up or does not include is among them,
     * though Wow's JSON may not read it: [UnheldEventMembers] refuses an event's.
     */
    fun aliases(description: BeanDescription, mapper: JsonMapper = WowJson.mapper): Map<String, List<String>> {
        val config = mapper.deserializationConfig()
        if (config.annotationIntrospector.findPOJOBuilder(config, description.classInfo) != null) return emptyMap()
        return description.findProperties().filter(::reads)
            .associate { property -> property.name to property.findAliases().map { it.simpleName } - property.name }
            .filterValues { it.isNotEmpty() }
    }

    /** Whether Wow's JSON writes [property], of a description for writing: Jackson leaves it a getter or a field. */
    fun writes(property: BeanPropertyDefinition): Boolean = property.couldSerialize()

    /**
     * Whether Wow's JSON reads the property of [description], one for reading, that Jackson holds under the internal
     * [name] (the field's, or the name its accessors imply): any property of that name ([reads]) that the class's
     * ignorals and inclusions leave ([kept]). Jackson splits a property whose accessors it names apart into one of each
     * name.
     */
    fun reads(description: BeanDescription, name: String, mapper: JsonMapper = WowJson.mapper): Boolean {
        builderSettableNames(description, mapper)?.let { settable ->
            return description.findProperties().any { it.internalName == name && it.name in settable }
        }
        val config = mapper.deserializationConfig()
        val ignored = config.getDefaultPropertyIgnorals(description.beanClass, description.classInfo)
            ?.findIgnoredForDeserialization()
        return description.findProperties()
            .any { it.internalName == name && reads(it) && kept(config, description, it, ignored) }
    }

    /**
     * When [description]'s class is deserialized through a `@JsonDeserialize(builder = …)` builder, returns the wire
     * names that Jackson's [BeanDeserializerBase] actually sets on that builder (#7852); null for non-builder types.
     */
    private fun builderSettableNames(description: BeanDescription, mapper: JsonMapper): Set<String>? {
        val config = mapper.deserializationConfig()
        if (config.annotationIntrospector.findPOJOBuilder(config, description.classInfo) == null) return null
        val deserializer = runCatching {
            mapper._deserializationContext().findRootValueDeserializer(description.type)
        }.getOrNull() as? BeanDeserializerBase ?: return null
        return (deserializer.properties().asSequence() + deserializer.creatorProperties().asSequence())
            .mapTo(HashSet()) { it.name }
    }

    /**
     * The property of [description], one for reading, that Wow's JSON reads under the JSON wire [wireName] ([reads]
     * and [kept]); null when Wow's JSON reads nothing back for that wire name (#8048).
     */
    fun readPropertyByWireName(
        description: BeanDescription,
        wireName: String,
        mapper: JsonMapper = WowJson.mapper,
    ): BeanPropertyDefinition? {
        val config = mapper.deserializationConfig()
        val ignored = config.getDefaultPropertyIgnorals(description.beanClass, description.classInfo)
            ?.findIgnoredForDeserialization()
        return description.findProperties()
            .firstOrNull { it.name == wireName && reads(it) && kept(config, description, it, ignored) }
    }

    /**
     * Whether Wow's JSON writes the property of [description], one for writing, of the internal [name] ([writes]) that
     * the class's ignorals and inclusions leave ([kept]).
     */
    fun writes(description: BeanDescription, name: String, mapper: JsonMapper = WowJson.mapper): Boolean {
        val config = mapper.serializationConfig()
        val ignored = config.getDefaultPropertyIgnorals(description.beanClass, description.classInfo)
            ?.findIgnoredForSerialization()
        return description.findProperties()
            .any { it.internalName == name && writes(it) && kept(config, description, it, ignored) }
    }

    /**
     * Whether the class's `@JsonIgnoreProperties` ([ignored], for reading or for writing: none of the names
     * `allowSetters` or `allowGetters` lets through) and `@JsonIncludeProperties` leave [property], by the name Jackson
     * writes it under, as Jackson applies them when it builds the class's deserializer or serializer, not in its
     * descriptions: `@JsonIgnoreProperties(value = ["pin"], allowSetters = true)` is the usual write-only property.
     */
    private fun kept(
        config: MapperConfig<*>,
        description: BeanDescription,
        property: BeanPropertyDefinition,
        ignored: Set<String>?,
    ): Boolean {
        val included = config.getDefaultPropertyInclusions(description.beanClass, description.classInfo)?.included
        return !IgnorePropertiesUtil.shouldIgnore(property.name, ignored, included)
    }
}
