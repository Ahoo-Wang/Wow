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

package me.ahoo.wow.manifest.tools.model

import tools.jackson.databind.BeanDescription
import tools.jackson.databind.JavaType
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.AnnotatedClass
import tools.jackson.databind.json.JsonMapper

/**
 * What Jackson's introspection says of a type. The caller always names the mapper it asks, and there is no default:
 * Wow's JSON and the state's JSON describe some classes differently.
 */
internal object JacksonReads {
    /** [mapper]'s description of [type] as it is read. */
    fun reading(mapper: JsonMapper, type: JavaType): BeanDescription {
        val introspector = mapper.deserializationConfig().classIntrospectorInstance()
        return introspector.introspectForDeserialization(type, introspector.introspectClassAnnotations(type))
    }

    /** [mapper]'s description of [type] as it is written. */
    fun writing(mapper: JsonMapper, type: JavaType): BeanDescription {
        val introspector = mapper.serializationConfig().classIntrospectorInstance()
        return introspector.introspectForSerialization(type, introspector.introspectClassAnnotations(type))
    }

    /** The annotations [config] finds on the class [type], those of its supertypes and mix-ins among them. */
    fun annotationsOf(config: MapperConfig<*>, type: Class<*>): AnnotatedClass =
        config.classIntrospectorInstance().introspectClassAnnotations(config.constructType(type))

    /** Whether [mapper] writes [type] with a serializer or a converter the class names itself. */
    fun hasOwnSerializer(mapper: JsonMapper, type: Class<*>): Boolean {
        val config = mapper.serializationConfig()
        val annotations = annotationsOf(config, type)
        val introspector = config.annotationIntrospector
        return introspector.findSerializer(config, annotations) != null ||
            introspector.findSerializationConverter(config, annotations) != null
    }
}
