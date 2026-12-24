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

import me.ahoo.wow.manifest.tools.probe.JacksonReads
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.node.ObjectNode

/**
 * A class whose `@JsonIncludeProperties` lists the properties Wow's JSON writes and reads, which [KEYWORD] says of its
 * object schema. Jackson passes over any other name in its JSON and tells no one, so a node of the release before
 * leaves out a field the list gained without knowing that it did (#10399). The check of an event's schema asks it of
 * the baseline's, which describes that node's class. A list on a property that holds the class is not said.
 */
internal object ListedProperties {
    const val KEYWORD = "x-wow-json-include-properties"

    /** Writes [KEYWORD] into the object schema [attributes] of the class [description] describes, when it has a list. */
    fun describe(attributes: ObjectNode, description: BeanDescription) {
        if (JacksonReads.listed(description) != null) attributes.put(KEYWORD, true)
    }

    /** Whether the class an object of [schema] is read as has a list. */
    fun isIn(schema: Map<*, *>, defs: Map<String, Any?>): Boolean =
        SchemaShapes.parts(schema, defs).any { it[KEYWORD] == true }
}
