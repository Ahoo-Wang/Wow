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

import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor

/**
 * A walk through everything Wow's state mapper writes of a class ([StateJson.mapper]): its properties, the elements,
 * keys and values of its containers, the type arguments of a platform type, and the classes a value of a polymorphic
 * type is written as ([PolymorphicTypes.subtypesOf]). [visit] is told each class met, with the path to it from the
 * root (`a.Order.lines[].sku`, `a.Order{}`, `a.Order.shape<Circle>`), and answers whether to go no deeper.
 */
internal class WrittenTypes(private val visit: (step: Step) -> Boolean) {
    /**
     * A class the walk meets: its [type], the [path] to it, and the [property] whose value, or whose container's
     * element, key or value, it is, as `<declaring class>#<name>` (`wow { schemaOverrides }`'s key of a property); null
     * for the root and a polymorphic type's subtype.
     */
    data class Step(val type: Class<*>, val path: String, val property: String?)

    private val seen = HashSet<JavaType>()

    /** Walks what is written of [root], its paths starting at [path]. */
    fun walk(root: Class<*>, path: String = root.name) = walk(StateJson.mapper.constructType(root), path, null)

    private fun walk(type: JavaType, path: String, property: String?) {
        val rawClass = type.rawClass
        when {
            visit(Step(rawClass, path, property)) -> Unit
            type.isArrayType || type.isCollectionLikeType -> walk(type.contentType, "$path[]", property)
            type.isMapLikeType -> {
                walk(type.keyType, "$path{key}", property)
                walk(type.contentType, "$path{}", property)
            }

            type.isPrimitive || rawClass.isEnum || !seen.add(type) -> Unit
            UNWALKED_PACKAGES.any { rawClass.name.startsWith(it) } ->
                type.bindings.typeParameters.forEach { walk(it, path, property) }

            else -> {
                for (subtype in PolymorphicTypes.subtypesOf(rawClass)) {
                    walk(StateJson.mapper.constructType(subtype), "$path<${subtype.simpleName}>", null)
                }
                propertiesOf(type).forEach { (name, written) ->
                    walk(written.type, "$path.$name", "${written.declaring.name}#$name")
                }
            }
        }
    }

    /** A property's [type], and the class that declares it. */
    private data class Written(val type: JavaType, val declaring: Class<*>)

    /** The properties Wow's state mapper writes of [type], with their types; none when it is no object. */
    private fun propertiesOf(type: JavaType): Map<String, Written> {
        val properties = LinkedHashMap<String, Written>()
        StateJson.mapper.acceptJsonFormatVisitor(
            type,
            object : JsonFormatVisitorWrapper.Base() {
                override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor =
                    object : JsonObjectFormatVisitor.Base(context) {
                        override fun property(prop: BeanProperty) {
                            properties[prop.name] = Written(prop.type, prop.member.declaringClass)
                        }

                        override fun optionalProperty(prop: BeanProperty) {
                            properties[prop.name] = Written(prop.type, prop.member.declaringClass)
                        }
                    }
            },
        )
        return properties
    }

    private companion object {
        val UNWALKED_PACKAGES = listOf("java.", "javax.", "kotlin.", "tools.jackson.")
    }
}
