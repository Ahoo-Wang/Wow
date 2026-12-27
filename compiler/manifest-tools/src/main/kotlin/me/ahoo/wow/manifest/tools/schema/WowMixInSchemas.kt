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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.json.JsonMapper

/**
 * Polymorphic mix-in metadata for framework types whose `@JsonTypeInfo` and `@JsonSubTypes` live on a `WowJson`
 * mix-in rather than on the class itself (`ScheduleRule` via `WowJson.ScheduleRuleJson`, #8065).
 */
internal class WowMixInSchemas(private val mapper: JsonMapper) {
    /** The type id a mix-in declares, a property named [property], the [subtypes] it lists, and optional [defaultId]. */
    class MixInSpec(
        val property: String,
        val subtypes: List<JsonSubTypes.Type>,
        val defaultId: String?,
    )

    /** The discriminator [property], [name], and [isDefault] flag for a subtype listed on a mix-in. */
    class MixInSubtype(
        val property: String,
        val name: String,
        val isDefault: Boolean,
    )

    /** The mix-in's `@JsonTypeInfo(NAME, PROPERTY)` + `@JsonSubTypes` for [rawClass], or null. */
    fun mixInSpecOf(rawClass: Class<*>): MixInSpec? {
        val mixIn = mapper.serializationConfig().findMixInClassFor(rawClass) ?: return null
        val typeId = mixIn.getAnnotation(JsonTypeInfo::class.java) ?: return null
        if (typeId.use != JsonTypeInfo.Id.NAME || typeId.include != JsonTypeInfo.As.PROPERTY) return null
        val subtypes = mixIn.getAnnotation(JsonSubTypes::class.java)?.value?.toList()?.takeIf { it.isNotEmpty() }
            ?: return null
        val property = typeId.property.ifEmpty { typeId.use.defaultPropertyName }
        val defaultClass = typeId.defaultImpl.java
        val defaultId = subtypes.firstOrNull { it.value.java == defaultClass }
            ?.let { it.name.ifEmpty { defaultClass.simpleName } }
        return MixInSpec(property, subtypes, defaultId)
    }

    /** The discriminator metadata for [rawClass] from a supertype's mix-in, or null. */
    fun subtypeOf(rawClass: Class<*>): MixInSubtype? =
        supertypesOf(rawClass).firstNotNullOfOrNull { supertype ->
            val spec = mixInSpecOf(supertype) ?: return@firstNotNullOfOrNull null
            val listed = spec.subtypes.firstOrNull { it.value.java == rawClass } ?: return@firstNotNullOfOrNull null
            val name = listed.name.ifEmpty { rawClass.simpleName }
            MixInSubtype(spec.property, name, isDefault = spec.defaultId == name)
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
        /** Polymorphic mix-in definitions read from [WowJson.mapper]. */
        val WOW_JSON: WowMixInSchemas = WowMixInSchemas(WowJson.mapper)
    }
}
