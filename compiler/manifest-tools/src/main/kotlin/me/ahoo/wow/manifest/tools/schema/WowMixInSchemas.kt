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

import com.fasterxml.classmate.ResolvedType
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Schemas for polymorphic framework types whose `@JsonTypeInfo` and `@JsonSubTypes` live on a `WowJson` mix-in rather
 * than on the class itself (`ScheduleRule` via `WowJson.ScheduleRuleJson`, #8065).
 *
 * The generator's Jackson module inspects annotations directly on each class and does not read mix-ins registered on
 * `WowJson.mapper`. For a type whose mix-in on [mapper] declares `@JsonTypeInfo(use = NAME, include = PROPERTY)` and
 * `@JsonSubTypes`, this provider emits the same `anyOf` (or single-subtype `allOf`) base definition as
 * `SchemaIntrospector.Polymorphic`, and for each listed subtype adds its required `const` discriminator property onto
 * its standard introspected object definition.
 */
internal class WowMixInSchemas(private val mapper: JsonMapper) {
    /** The type id a mix-in declares, a property named [property], and the [subtypes] it lists. */
    class MixInSpec(
        val property: String,
        val subtypes: List<JsonSubTypes.Type>,
    )

    /**
     * The polymorphic base or discriminated subtype definition for [type] when a mix-in on [mapper] declares its type
     * id and subtypes; null for any other type.
     */
    fun definitionOf(
        type: ResolvedType,
        context: SchemaGenerationContext,
        provider: CustomDefinitionProviderV2,
    ): CustomDefinition? {
        val rawClass = type.erasedType
        mixInSpecOf(rawClass)?.let { spec ->
            return baseDefinition(type, spec, context)
        }
        return subtypeOf(rawClass)?.let { (property, value) ->
            subtypeDefinition(type, property, value, context, provider)
        }
    }

    private fun baseDefinition(
        type: ResolvedType,
        spec: MixInSpec,
        context: SchemaGenerationContext,
    ): CustomDefinition {
        val definition = context.generatorConfig.createObjectNode().apply {
            putArray(if (spec.subtypes.size == 1) ALL_OF else ANY_OF).apply {
                spec.subtypes.forEach { subtype ->
                    add(context.createDefinitionReference(context.typeContext.resolve(subtype.value.java)))
                }
            }
            put(WireTypes.CLASS_KEYWORD, type.erasedType.name)
        }
        return CustomDefinition(
            definition,
            CustomDefinition.DefinitionType.STANDARD,
            CustomDefinition.AttributeInclusion.NO,
        )
    }

    private fun subtypeDefinition(
        type: ResolvedType,
        discriminatorProperty: String,
        discriminatorValue: String,
        context: SchemaGenerationContext,
        provider: CustomDefinitionProviderV2,
    ): CustomDefinition {
        val standard = context.createStandardDefinition(type, provider)
        val properties = (standard.get(PROPERTIES) as? ObjectNode) ?: standard.putObject(PROPERTIES)
        properties.putObject(discriminatorProperty).put(CONST, discriminatorValue)
        val required = (standard.get(REQUIRED) as? ArrayNode) ?: standard.putArray(REQUIRED)
        if (required.none { it.asString() == discriminatorProperty }) {
            required.add(discriminatorProperty)
        }
        return CustomDefinition(
            standard,
            CustomDefinition.DefinitionType.STANDARD,
            CustomDefinition.AttributeInclusion.NO,
        )
    }

    /** The mix-in's `@JsonTypeInfo(NAME, PROPERTY)` + `@JsonSubTypes` for [rawClass], or null. */
    fun mixInSpecOf(rawClass: Class<*>): MixInSpec? {
        val mixIn = mapper.serializationConfig().findMixInClassFor(rawClass) ?: return null
        val typeId = mixIn.getAnnotation(JsonTypeInfo::class.java) ?: return null
        if (typeId.use != JsonTypeInfo.Id.NAME || typeId.include != JsonTypeInfo.As.PROPERTY) return null
        val subtypes = mixIn.getAnnotation(JsonSubTypes::class.java)?.value?.toList()?.takeIf { it.isNotEmpty() }
            ?: return null
        val property = typeId.property.ifEmpty { typeId.use.defaultPropertyName }
        return MixInSpec(property, subtypes)
    }

    /** The `(discriminatorProperty, discriminatorValue)` for [rawClass] from a supertype's mix-in, or null. */
    fun subtypeOf(rawClass: Class<*>): Pair<String, String>? =
        supertypesOf(rawClass).firstNotNullOfOrNull { supertype ->
            val spec = mixInSpecOf(supertype) ?: return@firstNotNullOfOrNull null
            val listed = spec.subtypes.firstOrNull { it.value.java == rawClass } ?: return@firstNotNullOfOrNull null
            spec.property to listed.name.ifEmpty { rawClass.simpleName }
        }

    private fun supertypesOf(type: Class<*>): Sequence<Class<*>> = sequence {
        type.interfaces.forEach {
            yield(it)
            yieldAll(supertypesOf(it))
        }
        type.superclass?.let {
            yield(it)
            yieldAll(supertypesOf(it))
        }
    }

    companion object {
        private const val ALL_OF = "allOf"
        private const val ANY_OF = "anyOf"
        private const val PROPERTIES = "properties"
        private const val REQUIRED = "required"
        private const val CONST = "const"

        /** Polymorphic mix-in definitions read from [WowJson.mapper]. */
        val WOW_JSON: WowMixInSchemas = WowMixInSchemas(WowJson.mapper)
    }
}
