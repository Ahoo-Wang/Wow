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

package me.ahoo.wow.manifest.tools.generate

import me.ahoo.wow.manifest.tools.model.isValueClass
import me.ahoo.wow.manifest.tools.schema.MapKeys
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.WireTypes
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Modifier
import kotlin.reflect.KType
import kotlin.reflect.full.primaryConstructor

/**
 * Writes the lists, sets, arrays and maps a property holds, where they are used: each element or value takes null when
 * its Kotlin type argument does, at any depth, and a reference among them is what it refers to, or null.
 */
internal class ContainerWriter(private val writer: SchemaWriter) {
    /**
     * The containers being expanded in place since the last definition was entered, so one that holds itself with no
     * definition in between (`class Chain : ArrayList<Chain>()`) stops.
     */
    private var expanding = HashSet<SchemaType>()

    /**
     * Enters a `$defs` definition, which ends what is expanded in place, and answers the containers expanded around it:
     * a class is written alike whether it is first met alone or in a container that it holds too (#10484).
     */
    fun enterDefinition(): HashSet<SchemaType> {
        val saved = expanding
        expanding = HashSet()
        return saved
    }

    /** Restores the containers [saved] by [enterDefinition]. */
    fun exitDefinition(saved: HashSet<SchemaType>) {
        expanding = saved
    }

    /**
     * The schema of a value of [type] when it is a container, its elements typed by the arguments of [kotlinType] where
     * the JVM's do not tell; null for any other type. A map says what its key is, which its author writes when
     * [authored]. A value class that is a collection or a map is the one it holds, which Wow's JSON writes. A class
     * whose schema the module declares, such a value class too, is none: it is a definition of its own.
     */
    fun containerOf(
        type: SchemaType,
        kotlinType: KType?,
        authored: Boolean = false,
        where: String? = null,
    ): ObjectNode? {
        val raw = type.raw
        if (writer.declared.declares(raw)) return null
        heldBy(type)?.let { (held, heldKotlinType) -> return containerOf(held, heldKotlinType, authored, where) }
        if (!expanding.add(type)) return null
        return try {
            when {
                type.component != null ->
                    type.component.takeUnless { it.raw.isPrimitive }?.let { itemsOf(type, it, kotlinType, where) }
                Collection::class.java.isAssignableFrom(raw) ->
                    itemsOf(type, SchemaTypes.argumentFor(type, Iterable::class.java, 0), kotlinType, where)
                References.isIterated(
                    raw
                ) -> type.arguments.singleOrNull()?.let { itemsOf(type, it, kotlinType, where) }
                type.isMap -> entriesOf(type, kotlinType, authored, where)
                else -> null
            }
        } finally {
            expanding.remove(type)
        }
    }

    /** [type] or null, as a nullable property is written: a scalar or a container by its type, any other by `anyOf`. */
    fun nullable(type: SchemaType, kotlinType: KType?, where: String? = null): ObjectNode {
        referentOf(type, where)?.let { return nullable(it, kotlinType?.arguments?.singleOrNull()?.type, where) }
        containerOf(type, kotlinType, where = where)?.let { return SchemaMerging.nullable(it) }
        if (isScalar(type.raw)) return SchemaMerging.nullable(writer.inlined(type))
        val schema = Json.node()
        schema.putArray(SchemaMerging.ANY_OF).add(Json.node().put(SchemaMerging.TYPE, SchemaMerging.NULL))
            .add(writer.reference(type))
        return schema
    }

    /** The schema of the values of the map [type] when they hold a reference, through their containers; else null. */
    fun referencesOf(type: SchemaType, where: String? = null): ObjectNode? {
        if (!type.isMap) return null
        val values = SchemaTypes.argumentFor(type, Map::class.java, 1)
        return if (References.isAmongValues(values)) elementOf(values, null, where) else null
    }

    /** What a value of [type] refers to, unless the module declares the schema of the reference's own class. */
    fun referentOf(type: SchemaType, where: String? = null): SchemaType? =
        References.referentOf(type, where ?: "a value", writer.declared::declares)

    /** Writes into [schema] the array a collection or an array of [type] met on its own is, each item by [item]. */
    fun writeItems(schema: ObjectNode, type: SchemaType, item: (SchemaType) -> ObjectNode) {
        schema.put(SchemaMerging.TYPE, SchemaWriter.ARRAY)
        schema.set(SchemaMerging.ITEMS, item(type.component ?: SchemaTypes.argumentFor(type, Iterable::class.java, 0)))
    }

    /** Writes into [schema] the object a map of [type] met on its own is, without `properties`. */
    fun writeEntries(schema: ObjectNode, type: SchemaType) {
        schema.setAll(entriesOf(type, null, authored = false, where = null))
    }

    private fun itemsOf(type: SchemaType, element: SchemaType, kotlinType: KType?, where: String?): ObjectNode {
        val schema = Json.node().put(SchemaMerging.TYPE, SchemaWriter.ARRAY)
        writeElement(schema, SchemaMerging.ITEMS, element, kotlinType?.arguments?.getOrNull(0)?.type, where)
        if (Set::class.java.isAssignableFrom(type.raw)) schema.put(WireTypes.UNIQUE_ITEMS, true)
        return schema
    }

    private fun entriesOf(type: SchemaType, kotlinType: KType?, authored: Boolean, where: String?): ObjectNode {
        val key = SchemaTypes.argumentFor(type, Map::class.java, 0)
        References.requireNoReferenceKey(key, where ?: "a value")
        val value = SchemaTypes.argumentFor(type, Map::class.java, 1)
        val schema = Json.node().put(SchemaMerging.TYPE, SchemaWriter.OBJECT)
        writeElement(
            schema,
            SchemaMerging.ADDITIONAL_PROPERTIES,
            value,
            kotlinType?.arguments?.getOrNull(1)?.type,
            where,
        )
        MapKeys.schemaOf(key.value.raw, authored)?.let { schema.set(SchemaShapes.PROPERTY_NAMES, it) }
        return schema
    }

    /** Writes what [element] is under [keyword]; nothing for one that may be any value, which is left unsaid. */
    private fun writeElement(
        schema: ObjectNode,
        keyword: String,
        element: SchemaType,
        kotlinType: KType?,
        where: String?,
    ) {
        if (!element.isAny) schema.set(keyword, elementOf(element, kotlinType, where))
    }

    private fun elementOf(type: SchemaType, kotlinType: KType?, where: String?): ObjectNode {
        type.nullableValue?.let { return nullable(it, kotlinType, where) }
        referentOf(type, where)?.let { return nullable(it, kotlinType?.arguments?.singleOrNull()?.type, where) }
        if (kotlinType?.isMarkedNullable == true) return nullable(type, kotlinType, where)
        return containerOf(type, kotlinType, where = where) ?: writer.reference(type)
    }

    /** What [type] holds, with its Kotlin type, when it is a value class that is itself a collection or a map. */
    private fun heldBy(type: SchemaType): Pair<SchemaType, KType>? {
        val raw = type.raw
        if (!Collection::class.java.isAssignableFrom(raw) && !type.isMap || !raw.isValueClass()) return null
        val field = raw.declaredFields.single { !Modifier.isStatic(it.modifiers) }
        val parameter = checkNotNull(raw.kotlin.primaryConstructor).parameters.single()
        return SchemaTypes.memberType(type, field) to parameter.type
    }

    /** Whether [type] is a platform scalar, `Any`, `CharSequence`, or Jackson tree (never an enum or overridden type). */
    private fun isScalar(type: Class<*>): Boolean {
        val isInline = type in WireTypes.SCALARS || type == Any::class.java || type == CharSequence::class.java ||
            JsonNode::class.java.isAssignableFrom(type)
        return isInline && !type.isEnum && !writer.declared.declares(type)
    }
}
