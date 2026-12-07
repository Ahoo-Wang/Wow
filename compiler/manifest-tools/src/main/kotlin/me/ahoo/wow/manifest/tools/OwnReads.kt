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

import tools.jackson.databind.BeanDescription

/**
 * What a declared type itself reads, as Jackson describes the type and not the class it is read `as`, where
 * [UnwrittenReads.KeptAtMain.OWN_DECLARATIONS] keeps [UnwrittenReads] to it, by [writer]'s reader: each type's once
 * ([of]), what [writer] writes of it built under [lookups]' guard, and whether it reads a property of the model
 * ([reads]).
 */
internal class OwnReads(private val writer: UnwrittenReads.Writer, private val lookups: WrittenLookups) {
    private val described = HashMap<Class<*>, OwnRead>()

    /**
     * Whether [own] reads [property] as this check found it before: a property of its description under the name
     * it is read by or under the model's internal name of it (a builder's property keeps the internal name its
     * method implies, which the built class's description, where the model looks it up, does not hold), and not
     * one the declared type's own ignorals name.
     */
    fun reads(own: OwnRead, property: WrittenNode.Property): Boolean {
        if (property.name in own.ignored) return false
        val named = own.description.findProperties().filter { it.name == property.name }.map { it.internalName }
        return (named + property.internalName).any { JacksonReads.reads(own.description, it, writer.reader) }
    }

    /**
     * What [type] itself reads, as Jackson describes the type and not the class it is read `as`: its builder's
     * properties where a builder builds it, less the names the type's own `@JsonIgnoreProperties` ignores, which
     * Jackson's builder deserializer does not read and this check subtracted before, else its own; whether it has
     * an `@JsonAnySetter` of its own; whether it is read whole (a deserializer or converter of its own, or a delegating
     * creator and no creator of properties), as this check said before; whether its reader reads another class (its own
     * `as`, or the class an abstract type is mapped to); and what this writer writes of it.
     */
    fun of(type: Class<*>): OwnRead = described.getOrPut(type) {
        val config = writer.reader.deserializationConfig()
        val introspector = config.annotationIntrospector
        val description = JacksonReads.reading(type, writer.reader)
        val builder = introspector.findPOJOBuilder(config, description.classInfo)
        val read = builder?.let {
            config.classIntrospectorInstance()
                .introspectForDeserializationWithBuilder(config.constructType(it), description)
        }
        val ignored = read?.let {
            config.getDefaultPropertyIgnorals(type, description.classInfo)?.findIgnoredForDeserialization()
        }
        val readWhole = lazy {
            val creators = description.potentialCreators
            attempt { introspector.findDeserializer(config, description.classInfo) } != null ||
                attempt { introspector.findDeserializationConverter(config, description.classInfo) } != null ||
                creators.hasDelegating() && !creators.hasPropertiesBased()
        }
        val readAs = attempt {
            val own = config.constructType(type)
            val mapped = if (own.isAbstract) config.mapAbstractType(own) else own
            val annotated = config.classIntrospectorInstance().introspectClassAnnotations(mapped)
            introspector.refineDeserializationType(config, annotated, mapped).rawClass != type
        } == true
        OwnRead(
            read ?: description,
            builder,
            ignored.orEmpty(),
            description.findAnySetterAccessor() != null,
            readWhole,
            readAs,
            lazy { lookups.built { writer.declared(type) } },
        )
    }
}

/**
 * Jackson's [description] of what a declared type itself reads, its [builder]'s where one builds it, the names of it
 * the type's own ignorals excuse ([ignored]: of a builder's properties only, where its description does not apply
 * them), whether it has an [anySetter] of its own, whether it is read whole ([readWhole]) as its own description says,
 * whether its reader reads another class ([readAs]), and the names a writer writes of it ([written], null where it
 * cannot say them).
 */
internal class OwnRead(
    val description: BeanDescription,
    private val builder: Class<*>?,
    val ignored: Set<String>,
    val anySetter: Boolean,
    readWhole: Lazy<Boolean>,
    val readAs: Boolean,
    written: Lazy<Set<String>?>,
) {
    val readWhole: Boolean by readWhole
    val written: Set<String>? by written

    /**
     * Where the declared type itself reads its property [name], as this check named it before: its builder's property
     * where a builder builds it, else a constructor's parameter, a setter or a field of the class declaring it; null
     * where its description holds no property of that name read so.
     */
    fun siteOf(name: String): String? {
        builder?.let { return "a property of its builder ${it.name}" }
        val property = description.findProperties().firstOrNull { it.name == name }
        return when {
            property == null -> null
            property.hasConstructorParameter() ->
                "a constructor parameter of ${property.constructorParameter.declaringClass.name}"
            property.hasSetter() -> "a setter of ${property.setter.declaringClass.name}"
            property.hasField() -> "a field of ${property.field.declaringClass.name}"
            else -> null
        }
    }
}
