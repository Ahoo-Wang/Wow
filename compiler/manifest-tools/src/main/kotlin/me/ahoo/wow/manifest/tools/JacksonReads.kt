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

import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper

/**
 * What Wow's JSON reads and writes of a class, as Jackson's own descriptions of it say (#7835): the one answer the
 * build's checks ask, the write-only marks ([WriteOnlyMarks]) and the payloads that read what their writer leaves out
 * ([UnwrittenReads]).
 */
internal object JacksonReads {
    /** Jackson's description of [type] as [mapper] reads it, its creator and the properties it sets. */
    fun reading(type: Class<*>, mapper: JsonMapper = WowJson.mapper): BeanDescription {
        val config = mapper.deserializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        return introspector.introspectForDeserialization(javaType, introspector.introspectClassAnnotations(javaType))
    }

    /** Jackson's description of [type] as [mapper] writes it, the properties it gets. */
    fun writing(type: Class<*>, mapper: JsonMapper = WowJson.mapper): BeanDescription {
        val config = mapper.serializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        return introspector.introspectForSerialization(javaType, introspector.introspectClassAnnotations(javaType))
    }

    /**
     * Whether Wow's JSON reads [property], of a description for reading, from a body: Jackson leaves it a constructor
     * parameter, a setter or a field to set it by. A field Jackson keeps is one it reads into, whether or not it deems
     * the field visible: a `val`'s private field beside a getter, which Wow's JSON reads into
     * (`ALLOW_FINAL_FIELDS_AS_MUTATORS`), a write-only getter's among them. Not `couldDeserialize()`, which counts such
     * a field only when it is visible.
     */
    fun reads(property: BeanPropertyDefinition): Boolean =
        property.hasConstructorParameter() || property.hasSetter() || property.hasField()

    /** Whether Wow's JSON writes [property], of a description for writing: Jackson leaves it a getter or a field. */
    fun writes(property: BeanPropertyDefinition): Boolean = property.couldSerialize()
}
