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
import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import com.github.victools.jsonschema.generator.SchemaGeneratorGeneralConfigPart
import com.github.victools.jsonschema.generator.SchemaKeyword
import com.github.victools.jsonschema.generator.impl.AttributeCollector
import com.github.victools.jsonschema.module.jackson.JsonUnwrappedDefinitionProvider
import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JsonNode

/**
 * An enumeration whose wire names come from Jackson's `@EnumNaming` strategy (#7938): victools' Jackson module reads
 * only `@JsonValue` and `@JsonProperty`, leaving an `@EnumNaming` enum with its Java constant names, which Wow's JSON
 * refuses on read. Registered in [JacksonNames] ahead of [CustomEnumDefinitionProvider] so a `@JsonProperty` on one
 * constant does not drop the `@EnumNaming` strategy on the rest, while still deferring to any provider registered
 * after the Jackson module (such as an explicit `schemaOverrides` entry in [SchemaOverrides.types]), to `@JsonValue`
 * enums ([ValueMember]), and to non-string encodings (`@JsonFormat(shape = NUMBER)`).
 */
internal class EnumNamingSchemas(
    private val general: SchemaGeneratorGeneralConfigPart,
) : CustomDefinitionProviderV2 {
    /** Providers registered after the Jackson module (including [SchemaOverrides.types]), excluding victools' own. */
    private val afterJackson: List<CustomDefinitionProviderV2> by lazy {
        val all = general.customDefinitionProviders
        val lastJackson = all.indexOfLast { it is JsonUnwrappedDefinitionProvider }
        all.drop(lastJackson + 1).filterNot { it.javaClass.name.startsWith(VICTOOLS_PREFIX) }
    }

    override fun provideCustomSchemaDefinition(type: ResolvedType?, context: SchemaGenerationContext): CustomDefinition? {
        val raw = type?.erasedType ?: return null
        if (!raw.isEnum || ValueMember.of(raw) != null || !hasEnumNaming(raw)) {
            return null
        }
        val constants = raw.enumConstants
        if (constants.isEmpty()) {
            return null
        }
        afterJackson.firstNotNullOfOrNull { it.provideCustomSchemaDefinition(type, context) }?.let { return it }
        val names = constants.map { constant ->
            val written: JsonNode = StateJson.mapper.valueToTree(constant)
            if (!written.isString) return null
            written.asString()
        }
        val definition = context.generatorConfig.createObjectNode()
            .put(context.getKeyword(SchemaKeyword.TAG_TYPE), context.getKeyword(SchemaKeyword.TAG_TYPE_STRING))
        AttributeCollector(context.generatorConfig.objectMapper).setEnum(definition, names, context)
        return CustomDefinition(definition)
    }

    private fun hasEnumNaming(type: Class<*>): Boolean {
        val config = StateJson.mapper.serializationConfig()
        val annotated = config.classIntrospectorInstance().introspectClassAnnotations(config.constructType(type))
        return config.annotationIntrospector.findEnumNamingStrategy(config, annotated) != null
    }

    private companion object {
        const val VICTOOLS_PREFIX = "com.github.victools."
    }
}
