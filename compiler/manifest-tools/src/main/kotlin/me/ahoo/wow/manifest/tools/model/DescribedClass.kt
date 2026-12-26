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

import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.util.IgnorePropertiesUtil

/**
 * What [mapper] reads and writes of the class [type], as Jackson's own descriptions of it say ([reading], [writing]),
 * with the class's ignorals and inclusions it applies when it builds the class's deserializer and serializer (#7835,
 * #7849): the one answer of the checks that ask about a member of a class as its source declares it, a member Jackson
 * leaves out among them, and of a class whose serializer or deserializer Jackson cannot build, neither of which a
 * [WrittenModel] holds. Each description is made when it is first asked for, and kept.
 *
 * A property is asked by its internal name, the field's or the one its accessors imply, or by its wire name, the one it
 * is read and written under. Jackson splits a property whose accessors it names apart into one of each wire name.
 */
internal class DescribedClass(val type: Class<*>, private val mapper: JsonMapper = WowJson.mapper) {
    /** Jackson's description of the class as it is read: its creator and the properties it sets. */
    val reading: BeanDescription by lazy {
        val config = mapper.deserializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        introspector.introspectForDeserialization(javaType, introspector.introspectClassAnnotations(javaType))
    }

    /** Jackson's description of the class as it is written: the properties it gets. */
    val writing: BeanDescription by lazy {
        val config = mapper.serializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        introspector.introspectForSerialization(javaType, introspector.introspectClassAnnotations(javaType))
    }

    /** The properties of [reading]. */
    val readProperties: List<BeanPropertyDefinition> get() = reading.findProperties()

    /** The properties of [writing]. */
    val writtenProperties: List<BeanPropertyDefinition> get() = writing.findProperties()

    /** The property of the internal [name] in [reading]; null for none. */
    fun readProperty(name: String): BeanPropertyDefinition? = readProperties.firstOrNull { it.internalName == name }

    /**
     * The property read for the field declared as [declaredName], preferring one Jackson sets and keeps (such as a
     * renamed `WRITE_ONLY` property whose serialization description dropped the explicit name); null for none.
     */
    fun readPropertyFor(declaredName: String): BeanPropertyDefinition? {
        val matches = readProperties.filter { it.internalName == declaredName || it.field?.name == declaredName }
        return matches.firstOrNull(::isRead) ?: matches.firstOrNull()
    }

    /** The property of the internal [name] in [writing]; null for none. */
    fun writtenProperty(name: String): BeanPropertyDefinition? =
        writtenProperties.firstOrNull { it.internalName == name }

    /**
     * Whether a property of the internal [name] is read from a body: any of that name that Jackson leaves a member to
     * set it by ([isSet]) and that the class's ignorals and inclusions leave ([isKept]).
     */
    fun reads(name: String): Boolean {
        builderNames?.let { settable -> return readProperties.any { it.internalName == name && it.name in settable } }
        return readProperties.any { it.internalName == name && isRead(it) }
    }

    /**
     * Whether a property of the internal [name] is written: any of that name that Jackson leaves a getter or a field and
     * that the class's ignorals and inclusions leave ([isKept]).
     */
    fun writes(name: String): Boolean {
        val config = mapper.serializationConfig()
        val ignored = config.getDefaultPropertyIgnorals(writing.beanClass, writing.classInfo)
            ?.findIgnoredForSerialization()
        return writtenProperties.any {
            it.internalName == name && it.couldSerialize() && isKept(config, writing, it, ignored)
        }
    }

    /** The property read under the JSON wire [name]; null when nothing is read back for it (#8048). */
    fun readUnder(name: String): BeanPropertyDefinition? = readProperties.firstOrNull { it.name == name && isRead(it) }

    /** The other names (`@JsonAlias`) of each property that is read, by the property's name; none of one without. */
    fun formerNames(): Map<String, Set<String>> = readProperties.filter { readUnder(it.name) != null }
        .associate { property -> property.name to property.findAliases().map { it.simpleName }.toSet() - property.name }
        .filterValues { it.isNotEmpty() }

    /** The names that the `@JsonIncludeProperties` list on [property], one of [reading], has; null for no list. */
    fun listed(property: BeanPropertyDefinition): Set<String>? {
        val config = mapper.deserializationConfig()
        val member = property.mutator ?: property.getter ?: return null
        return config.annotationIntrospector.findPropertyInclusionByName(config, member).included
    }

    private fun isRead(property: BeanPropertyDefinition): Boolean =
        isSet(property) && isKept(mapper.deserializationConfig(), reading, property, readIgnored)

    /** The names the class's ignorals leave out as it is read; null for none. */
    private val readIgnored: Set<String>? by lazy {
        mapper.deserializationConfig().getDefaultPropertyIgnorals(reading.beanClass, reading.classInfo)
            ?.findIgnoredForDeserialization()
    }

    /**
     * Where the class is read through a `@JsonDeserialize(builder = …)` builder, the wire names that Jackson's
     * [BeanDeserializerBase] sets on that builder (#7852); null for a class read otherwise.
     */
    private val builderNames: Set<String>? by lazy {
        val config = mapper.deserializationConfig()
        config.annotationIntrospector.findPOJOBuilder(config, reading.classInfo)?.let {
            val deserializer = runCatching {
                mapper._deserializationContext().findRootValueDeserializer(reading.type)
            }.getOrNull() as? BeanDeserializerBase
            deserializer?.let { builder ->
                (builder.properties().asSequence() + builder.creatorProperties().asSequence())
                    .mapTo(HashSet()) { it.name }
            }
        }
    }

    private companion object {
        /**
         * Whether Jackson leaves [property], of a description for reading, a constructor parameter, a setter or a field
         * to set it by. A field Jackson keeps is one it reads into, whether or not it deems the field visible: a
         * `val`'s private field beside a getter, which Wow's JSON reads into (`ALLOW_FINAL_FIELDS_AS_MUTATORS`), a
         * write-only getter's among them. Not `couldDeserialize()`, which counts such a field only when it is visible.
         */
        fun isSet(property: BeanPropertyDefinition): Boolean =
            property.hasConstructorParameter() || property.hasSetter() || property.hasField()

        /**
         * Whether the class's `@JsonIgnoreProperties` ([ignored], for reading or for writing: none of the names
         * `allowSetters` or `allowGetters` lets through) and `@JsonIncludeProperties` leave [property], by the name
         * Jackson writes it under, as Jackson applies them when it builds the class's deserializer or serializer, not in
         * its descriptions: `@JsonIgnoreProperties(value = ["pin"], allowSetters = true)` is the usual write-only
         * property.
         */
        fun isKept(
            config: MapperConfig<*>,
            description: BeanDescription,
            property: BeanPropertyDefinition,
            ignored: Set<String>?,
        ): Boolean {
            val included = config.getDefaultPropertyInclusions(description.beanClass, description.classInfo)?.included
            return !IgnorePropertiesUtil.shouldIgnore(property.name, ignored, included)
        }
    }
}
