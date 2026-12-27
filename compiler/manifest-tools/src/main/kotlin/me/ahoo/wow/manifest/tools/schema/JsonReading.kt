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

import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.tools.compat.EventRead
import me.ahoo.wow.manifest.tools.compat.SubtypeIds
import me.ahoo.wow.manifest.tools.compat.unwrappedNameIn
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.isReadWhole
import me.ahoo.wow.manifest.tools.probe.PassedOverNames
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
    const val GIVEN_UP = SchemaDialect.GIVEN_UP

    /** The other names each property is read from (`@JsonAlias`), by the property's name. */
    const val ALIAS = SchemaDialect.JSON_ALIAS

    /** That Jackson does not tell of each name the class lacks, or not plainly: [OWN], [PARTIAL] or [UNWRAPPED]. */
    const val READER = SchemaDialect.JSON_READER

    /**
     * A reader, a converter or a builder of the class's own or of the property's reads the value, and all it holds; or the
     * property that holds it names fields (`@JsonIgnoreProperties`, `@JsonIncludeProperties`).
     */
    const val OWN = "own"

    /** The class passes names over: it lists those it reads (`@JsonIncludeProperties`) or writes more (`@JsonAppend`). */
    const val PARTIAL = "partial"

    /** The class unwraps one or more members (`@JsonUnwrapped`), so Jackson reads it through an unwrapped handler. */
    const val UNWRAPPED = "unwrapped"

    private val config get() = StateJson.mapper.deserializationConfig()

    /**
     * Each name the object of [schema] reads, and the property it is read into: that of the name, then those that have it
     * as another name, which a computed property has none of. A type id is read whoever computes it: an earlier
     * baseline keeps its class's `readOnly` beside its `const` ([SubtypeIds.isTypeId]). That Jackson passes over none
     * of an event's or a command's is checked first ([PassedOverNames]).
     */
    fun reads(schema: Map<String, Any?>, defs: Map<String, Any?>): List<Pair<String, String>> {
        val properties = SchemaShapes.objectProperties(schema, defs)
        // Read past a malformed one, which the comparison reports with its source.
        val computed = properties.filterValues { property ->
            property is Map<*, *> && !SubtypeIds.isTypeId(property) &&
                SchemaShapes.parts(property, defs).any { it[SchemaShapes.READ_ONLY] == true }
        }.keys
        val parts = if (wraps(schema, defs)) emptyList() else SchemaShapes.parts(schema, defs)
        val aliases = parts.flatMap { part ->
            (part[ALIAS] as? Map<*, *>).orEmpty().entries.flatMap { (property, listed) ->
                val read = unwrappedNameIn(part, "$property", properties.keys)
                namesOf(listed).map { it to read }
            }
        }
        return (properties.keys - computed).map { it to it } + aliases
    }

    /**
     * Whether [schema] is what a `WRAPPER_OBJECT` type id puts around a class's object, its one property, or the `allOf` of
     * it that a type of one subtype is. The generator describes it as that class too, which it cannot be, as no object
     * requires one of its own class.
     */
    fun wraps(schema: Map<String, Any?>, defs: Map<String, Any?>): Boolean =
        SchemaShapes.parts(schema, defs).any { part ->
            val held = (part[SchemaShapes.PROPERTIES] as? Map<*, *>)?.entries?.singleOrNull()
                ?.takeIf { "${it.key}" in namesOf(part[SchemaShapes.REQUIRED]) }?.value as? Map<*, *>
            val type = part[WireTypes.CLASS_KEYWORD]
            held != null && type != null && SchemaShapes.parts(held, defs).any { it[WireTypes.CLASS_KEYWORD] == type }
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
        val described = DescribedClass(type, StateJson.mapper)
        val classInfo = described.reading.classInfo
        val givenUp = config.getDefaultPropertyIgnorals(type, classInfo)?.findIgnoredForDeserialization().orEmpty()
        if (givenUp.isNotEmpty()) attributes.putArray(GIVEN_UP).let { givenUp.sorted().forEach(it::add) }
        described.formerNames().toSortedMap().forEach { (property, names) ->
            attributes.withObjectProperty(ALIAS).putArray(property).let { names.sorted().forEach(it::add) }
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

    /** Says in [attributes], the schema of the property the [field] of [type] holds, what its own annotations say. */
    fun describe(attributes: ObjectNode, type: Class<*>, field: String) {
        val described = DescribedClass(type, StateJson.mapper)
        val property = described.readProperties
            .firstOrNull { it.internalName == field || it.field?.name == field } ?: return
        val member = property.mutator ?: property.getter ?: return
        val introspector = config.annotationIntrospector
        val listed = described.listed(property)
        val givenUp = introspector.findPropertyIgnoralByName(config, member).findIgnoredForDeserialization()
        val whole = isReadWhole(StateJson.mapper._deserializationContext(), member, property.primaryType)
        if (whole || listed != null || givenUp.isNotEmpty()) attributes.put(READER, OWN)
    }
}
