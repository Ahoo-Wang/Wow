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

package me.ahoo.wow.manifest.tools.schema

import com.github.victools.jsonschema.generator.FieldScope
import me.ahoo.wow.manifest.tools.compat.EventRead
import me.ahoo.wow.manifest.tools.probe.JacksonReads
import me.ahoo.wow.manifest.tools.probe.attempt
import me.ahoo.wow.manifest.tools.probe.isReadWhole
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.node.ObjectNode

/**
 * What a class says of how Jackson reads its object that its properties do not tell, for [EventRead] (#10338, #10399). It
 * is asked of [StateJson]'s mapper, which reads events and tells of a field an `ignoreUnknown = true` would pass over.
 */
internal object JsonReading {
    /** The [SchemaIntrospector.REVISION] that first says it: an earlier baseline does not say, which is not "none". */
    const val SINCE = 2

    /** The names the class's `@JsonIgnoreProperties` lists; `ignoreUnknown = true` names none. */
    const val GIVEN_UP = "x-wow-given-up"

    /** The other names each property is read from (`@JsonAlias`), by the property's name. */
    const val ALIAS = "x-wow-json-alias"

    /** That Jackson does not tell of each name the class lacks: [OWN] or [PARTIAL]. */
    const val READER = "x-wow-json-reader"

    /** A reader, a converter or a builder of the class's own or of the property's reads the value, and all it holds. */
    const val OWN = "own"

    /** The class passes names over: it lists those it reads (`@JsonIncludeProperties`), or writes more (`@JsonAppend`). */
    const val PARTIAL = "partial"

    private val config get() = StateJson.mapper.deserializationConfig()

    /** Each other name the object of [schema] reads a property from, and that property. */
    fun aliases(schema: Map<String, Any?>, defs: Map<String, Any?>): List<Pair<String, String>> {
        if (wraps(schema, defs)) return emptyList()
        return SchemaShapes.parts(schema, defs).flatMap { (it[ALIAS] as? Map<*, *>).orEmpty().entries }
            .flatMap { (property, listed) -> namesOf(listed).map { it to "$property" } }
    }

    /**
     * Whether [schema] is what a `WRAPPER_OBJECT` type id puts around a class's object, its one property. The generator
     * describes it as that class too, which it cannot be, as no object requires one of its own class.
     */
    fun wraps(schema: Map<String, Any?>, defs: Map<String, Any?>): Boolean {
        val held = SchemaShapes.properties(schema).entries.singleOrNull()
            ?.takeIf { it.key in SchemaShapes.required(schema) }?.value as? Map<*, *> ?: return false
        val type = schema[WireTypes.CLASS_KEYWORD]
        return type != null && SchemaShapes.parts(held, defs).any { it[WireTypes.CLASS_KEYWORD] == type }
    }

    /** Whether the object of [schema] reads each name, one it has no property of too, as by an any-setter. */
    fun readsAnyName(schema: Map<String, Any?>, defs: Map<String, Any?>): Boolean =
        SchemaShapes.additionalPropertiesOf(schema, defs) != false &&
            SchemaShapes.parts(schema, defs).none { it[READER] == PARTIAL }

    /** The names a keyword lists. */
    fun namesOf(listed: Any?): Set<String> = (listed as? List<*>).orEmpty().mapTo(LinkedHashSet()) { "$it" }

    /** Writes what [type] says into [attributes], its object schema. */
    fun describe(attributes: ObjectNode, type: Class<*>) {
        if (WireTypes.isPlatform(type)) return
        val description = JacksonReads.reading(type, StateJson.mapper)
        val classInfo = description.classInfo
        val givenUp = config.getDefaultPropertyIgnorals(type, classInfo)?.findIgnoredForDeserialization().orEmpty()
        if (givenUp.isNotEmpty()) attributes.putArray(GIVEN_UP).let { givenUp.sorted().forEach(it::add) }
        val properties = description.findProperties()
        // Of a record Jackson keeps a property it ignores on an accessor, and reads its name into no other.
        val unread = properties.filter { type.isRecord }.map { it.name }.toSet()
        properties.filter(JacksonReads::reads).sortedBy { it.name }.forEach { property ->
            val aliases = property.findAliases().map { it.simpleName }.toSet() - property.name - unread
            if (aliases.isNotEmpty()) {
                attributes.withObjectProperty(ALIAS).putArray(property.name).let { aliases.sorted().forEach(it::add) }
            }
        }
        val introspector = config.annotationIntrospector
        val own = introspector.findDeserializer(config, classInfo)
            ?: introspector.findDeserializationConverter(config, classInfo)
            ?: introspector.findPOJOBuilder(config, classInfo)
        val listed = config.getDefaultPropertyInclusions(type, classInfo)?.included
        when {
            own != null -> attributes.put(READER, OWN)
            listed != null || writesMore(attributes, type) -> attributes.put(READER, PARTIAL)
        }
    }

    /** Whether [OpenClasses] opened [attributes], the schema of [type], for what it writes, and no any-setter reads it. */
    private fun writesMore(attributes: ObjectNode, type: Class<*>): Boolean {
        if (!attributes.path(SchemaShapes.ADDITIONAL_PROPERTIES).booleanValue(false)) return false
        val reading = StateJson.mapper._deserializationContext()
        val reader = attempt { reading.findContextualValueDeserializer(reading.constructType(type), null) }
        return (reader as? BeanDeserializerBase)?.hasAnySetter() != true
    }

    /** Says in [attributes], the schema of [field]'s property, that the property's own annotations change how it is read. */
    fun describe(attributes: ObjectNode, field: FieldScope) {
        val described = field.declaringTypeMembers.allTypesAndOverrides().first().type.erasedType
        val property = JacksonReads.reading(described, StateJson.mapper).findProperties()
            .firstOrNull { it.internalName == field.declaredName || it.field?.name == field.declaredName } ?: return
        val member = property.mutator ?: property.getter ?: return
        val introspector = config.annotationIntrospector
        val own = isReadWhole(StateJson.mapper._deserializationContext(), member, property.primaryType) ||
            introspector.findPropertyInclusionByName(config, member).included != null ||
            introspector.findPropertyIgnoralByName(config, member).findIgnoredForDeserialization().isNotEmpty()
        if (own) attributes.put(READER, OWN)
    }
}
