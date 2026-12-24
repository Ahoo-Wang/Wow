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

import me.ahoo.wow.manifest.PASSES_OVER_KEYWORD
import me.ahoo.wow.manifest.tools.probe.JacksonReads
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.node.ObjectNode

/**
 * The names Jackson passes over in an object of a class and tells no one of, as [PASSES_OVER_KEYWORD] says in the
 * class's object schema: a node of the release before leaves out a field its class gained without knowing that it did
 * (#10399). The check of an event's and of a command's schema asks it of the baseline's, which describes that node's
 * class. A mark on the property that holds the class stops the build ([WrittenModelRefusals]).
 */
internal object PassedOver {
    /** Every name the class does not list, by its `@JsonIncludeProperties`. */
    const val UNLISTED = "unlisted"

    /**
     * Every name the class has no property of, by its `@JsonIgnoreProperties(ignoreUnknown = true)`, in a command: the
     * reader of an event or a state does not take the mark ([StateJson.mapper]).
     */
    const val UNKNOWN = "unknown"

    /** Says it in the object schema [attributes] of the class [description] describes, or of the builder that reads it. */
    fun describe(attributes: ObjectNode, description: BeanDescription) {
        val config = WowJson.mapper.deserializationConfig()
        val builder = config.annotationIntrospector.findPOJOBuilder(config, description.classInfo)
        val read = builder?.let { JacksonReads.reading(it) } ?: description
        if (JacksonReads.listed(read) != null) {
            attributes.put(PASSES_OVER_KEYWORD, UNLISTED)
        } else if (config.getDefaultPropertyIgnorals(read.beanClass, read.classInfo)?.ignoreUnknown == true) {
            attributes.put(PASSES_OVER_KEYWORD, UNKNOWN)
        }
    }

    /**
     * What the class of the object [schema] passes over, null for nothing. A subtype's schema that is only an `allOf`
     * says it in the part of its class; an object's own `allOf` parts are its unwrapped members, whose classes' marks
     * Jackson does not apply to the names around them.
     */
    fun of(schema: Map<*, *>, defs: Map<String, Any?>, seen: Set<String> = emptySet()): Any? {
        val key = SchemaShapes.refKey(schema)?.takeIf { it !in seen }
        val members = (schema[SchemaShapes.ALL_OF] as? List<*>).takeUnless { SchemaShapes.TYPE in schema }.orEmpty()
        return schema[PASSES_OVER_KEYWORD] ?: (listOf(key?.let(defs::get)) + members).filterIsInstance<Map<*, *>>()
            .firstNotNullOfOrNull { of(it, defs, seen + listOfNotNull(key)) }
    }
}
