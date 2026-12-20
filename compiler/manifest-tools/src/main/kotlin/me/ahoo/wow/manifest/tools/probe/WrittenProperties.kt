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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor
import tools.jackson.databind.ser.AnyGetterWriter
import java.util.concurrent.ConcurrentHashMap

/**
 * What Wow's JSON writes of a class as an object ([StateJson.mapper]), as its writer itself says: the names of the
 * properties it writes ([names]), and the property whose place the entries of its any-getter take ([anyGetterPlace]).
 * One per generation, so the classes of the project's class loader it keeps go with that generation.
 */
internal class WrittenProperties {
    /** What the writer of a class writes: its properties' [names], and its [anyGetterPlace]. */
    private class Written(val names: Set<String>, val anyGetterPlace: String?)

    private val written = ConcurrentHashMap<Class<*>, Written>()

    /** The names of the properties Wow's JSON writes of [type]: none when it does not write it as an object. */
    fun names(type: Class<*>): Set<String> = of(type).names

    /**
     * The name of the property of [type] whose place the entries of its any-getter (`@JsonAnyGetter`) take in what
     * Wow's JSON writes, which writes no key of it (#7761); null when it writes no any-getter's entries. The writer
     * decides which property that is, whichever member carries the mark: the property the any-getter is an accessor
     * of (a field, or its getter), else the one of the any-getter's own name (a method `sku()` takes the place of the
     * property `sku`), a private any-getter among them when it is named as a written property. One that is no
     * property's accessor and named as none takes no property's place, though it has its own name all the same, which
     * no written property has: a private method of another name, and a field any-getter whose property is renamed
     * (`@JsonProperty`, `@JsonNaming`), which Wow's JSON writes under the new name, the entries beside it.
     */
    fun anyGetterPlace(type: Class<*>): String? = of(type).anyGetterPlace

    private fun of(type: Class<*>): Written = written.computeIfAbsent(type, ::visit)

    private fun visit(type: Class<*>): Written {
        val names = linkedSetOf<String>()
        var anyGetterPlace: String? = null
        StateJson.mapper.acceptJsonFormatVisitor(
            type,
            object : JsonFormatVisitorWrapper.Base() {
                override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor {
                    // The any-getter's writer reports nothing to a visitor: its place is its name among the writers.
                    anyGetterPlace = context.findValueSerializer(type).properties().asSequence()
                        .filterIsInstance<AnyGetterWriter>().firstOrNull()?.name
                    return object : JsonObjectFormatVisitor.Base(context) {
                        override fun property(prop: BeanProperty) {
                            names += prop.name
                        }

                        override fun optionalProperty(prop: BeanProperty) {
                            names += prop.name
                        }
                    }
                }
            },
        )
        return Written(names, anyGetterPlace)
    }
}
