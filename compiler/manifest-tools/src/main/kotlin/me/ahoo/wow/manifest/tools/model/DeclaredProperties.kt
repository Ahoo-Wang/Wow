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

import me.ahoo.wow.manifest.ContractShapes.Shape
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import java.util.concurrent.ConcurrentHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The properties Wow's state mapper writes of a type by the type alone, as the shared model has them
 * ([WrittenModels.asDeclared]): what a rule asks that goes from type to type ([WrittenPlaces]), and what the schema
 * generator, which describes each class once, asks of a class it describes. A type written as what its `@JsonValue`
 * member gives, a value class holds or a converter gives has the properties of that; one written by a serializer of its
 * own, or by the `@JsonValue` function of a value class, has none.
 */
internal class DeclaredProperties(private val models: WrittenModels) {
    /**
     * A property written under [name], of [type], whose member [declaring] declares; [property] is the model's own, null
     * for one that `@JsonAppend` adds, which no member holds.
     */
    data class Written(val name: String, val type: JavaType, val declaring: Class<*>, val property: Node.Property?)

    /** The object a type is written as, of [model]. */
    private class Found(val model: WrittenModel, val value: Node.Object)

    private val names = ConcurrentHashMap<Class<*>, Set<String>>()

    /**
     * The properties written of [type], those of an unwrapped value in its place; none where it is no object, or one
     * whose `@JsonFilter` alone tells, as it is written, which of them are.
     */
    fun of(type: JavaType): List<Written> = objectOf(type)?.takeUnless { Shape.FILTER in it.value.shapes }
        ?.let { writtenIn(it, setOf(type.rawClass)) }.orEmpty()
        .associateBy { it.name }.values.toList()

    /** The names of the properties written of [type]: none when it is not written as an object. */
    fun names(type: Class<*>): Set<String> = names.computeIfAbsent(type) {
        objectOf(StateJson.mapper.constructType(it))
            ?.let { found ->
                writtenIn(
                    found,
                    setOf(type)
                ).mapTo(LinkedHashSet()) { written -> written.name }
            }.orEmpty()
    }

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
    fun anyGetterPlace(type: Class<*>): String? =
        objectOf(StateJson.mapper.constructType(type))?.value?.open?.anyGetter

    /** The object a value of [type] is written as, itself or through what is written in its place; null for none. */
    private fun objectOf(type: JavaType, inside: Set<JavaType> = emptySet()): Found? {
        if (type in inside) return null
        val model = models.asDeclared(type)
        return objectAt(model, model.root, inside + type)
    }

    private fun objectAt(model: WrittenModel, node: Node, inside: Set<JavaType>): Found? = when (node) {
        is Node.Bean -> Found(model, model.objectOf(node))
        is Node.Declared -> when (node.by) {
            Node.DeclaredBy.JSON_VALUE, Node.DeclaredBy.VALUE_CLASS -> node.written?.let { objectOf(it.type, inside) }
            // By the converter's own serializer: a class converted to itself is written by its properties there.
            Node.DeclaredBy.CONVERTER -> node.written?.let { objectAt(model, model.laterAt(it), inside) }
            Node.DeclaredBy.VALUE_FUNCTION, Node.DeclaredBy.OWN -> null
        }
        is Node.Unknown -> {
            // Asked again where the writer refused, so that it says itself why it writes no value of the type.
            if (node.serializer.isEmpty() && !node.isGrowing) {
                StateJson.mapper._serializationContext().findRootValueSerializer(node.type)
            }
            null
        }
        else -> null
    }

    /** What [found] writes in its own place, [within] the classes whose properties are written there. */
    private fun writtenIn(found: Found, within: Set<Class<*>>): List<Written> =
        found.model.writtenOf(found.value).flatMap { placed ->
            when (placed.kind) {
                Node.Placed.Kind.PROPERTY -> propertyAt(placed, checkNotNull(placed.property), within)
                Node.Placed.Kind.APPENDED -> {
                    val type = placed.owner.appendedTypes.getValue(placed.name)
                    listOf(Written(placed.name, type, placed.owner.type.rawClass, null))
                }
                Node.Placed.Kind.TYPE_ID, Node.Placed.Kind.ANY_GETTER -> emptyList()
            }
        }

    /**
     * [property] at [placed]; or, unwrapped, where its values' classes and not its type say what is written there, the
     * properties of its type as declared, under the names it gives them.
     */
    private fun propertyAt(placed: Node.Placed, property: Node.Property, within: Set<Class<*>>): List<Written> {
        val type = property.node.type
        val unwrapped = property.unwrapped?.let { objectOf(type) }
            ?: return listOf(Written(placed.name, type, property.declaring ?: placed.owner.type.rawClass, property))
        if (type.rawClass in within) return emptyList()
        val unwrappings = (placed.through + property).mapNotNull { it.unwrapped }.asReversed()
        return writtenIn(unwrapped, within + type.rawClass).map { written ->
            written.copy(name = unwrappings.fold(written.name) { name, outer -> outer.prefix + name + outer.suffix })
        }
    }
}
