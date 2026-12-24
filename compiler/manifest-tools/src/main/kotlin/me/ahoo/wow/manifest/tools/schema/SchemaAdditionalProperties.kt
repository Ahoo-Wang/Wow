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

import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ADDITIONAL_PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ALL_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ANY_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.OBJECT
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ONE_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.TYPE
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.admitsObject
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ownParts
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.types

/**
 * Effective `additionalProperties` resolution and comparison for [SchemaShapes]: closes objects declaring
 * `properties` or `x-wow-class` per [SensitiveSchemas.closes], inherits a single unwrapped `allOf` object part's
 * setting, and leaves pure unions (`anyOf`/`oneOf` without object keywords) to compare per alternative (#10799).
 */
internal object SchemaAdditionalProperties {
    fun of(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String,
        path: String,
    ): Any = schema[ADDITIONAL_PROPERTIES]
        ?: unwrappedOf(schema, defs, source, path)
        ?: !(
            admitsObject(schema, defs, source, path) &&
                ownParts(schema, defs, source, path).any(SensitiveSchemas::closes)
            )

    fun unwrapped(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String,
        path: String,
    ): List<Any> = ownParts(schema, defs, source, path).drop(1).mapNotNull { part ->
        if (isObjectPart(part)) part[ADDITIONAL_PROPERTIES] else null
    }

    fun isObjectPart(part: Map<String, Any?>): Boolean =
        PROPERTIES in part || part[WireTypes.CLASS_KEYWORD] is String || types(part) == setOf(OBJECT)

    fun pairOf(
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        oldSource: String,
        newSource: String,
        path: String,
    ): Pair<Any, Any>? {
        val explicit = ADDITIONAL_PROPERTIES in old || ADDITIONAL_PROPERTIES in new ||
            unwrappedOf(old, oldDefs, oldSource, path) != null ||
            unwrappedOf(new, newDefs, newSource, path) != null
        if (!explicit && (
                !comparesAdditional(old, oldDefs, oldSource, path) ||
                    !comparesAdditional(new, newDefs, newSource, path)
                )
        ) {
            return null
        }
        val oldAdditional = of(old, oldDefs, oldSource, path)
        val newAdditional = of(new, newDefs, newSource, path)
        return if (oldAdditional is Boolean && oldAdditional == newAdditional) null else oldAdditional to newAdditional
    }

    private fun unwrappedOf(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String,
        path: String,
    ): Any? = unwrapped(schema, defs, source, path).singleOrNull()

    private fun comparesAdditional(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String,
        path: String,
    ): Boolean = !isPureUnion(schema) && admitsObject(schema, defs, source, path)

    private fun isPureUnion(schema: Map<String, Any?>): Boolean =
        (ANY_OF in schema || ONE_OF in schema) && TYPE !in schema && PROPERTIES !in schema && ALL_OF !in schema
}
