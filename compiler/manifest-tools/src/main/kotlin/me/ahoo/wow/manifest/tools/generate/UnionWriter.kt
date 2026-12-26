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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.wow.manifest.tools.model.TypeIds
import me.ahoo.wow.manifest.tools.schema.PolymorphicTypes
import me.ahoo.wow.manifest.tools.schema.WireTypes
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Writes the types of a type id: a base type as the alternatives a value of it is (`anyOf`, or `allOf` for one), and
 * each class of them as its object with the id Wow's JSON writes with it, beside its properties or around it.
 */
internal class UnionWriter(private val writer: SchemaWriter) {
    /** The open classes that list themselves among their subtypes, while their own object is written. */
    private val ownObjects = HashSet<Class<*>>()

    /** Whether a value of [type] is one of the classes it lists, or of a sealed type's subclasses. */
    fun isUnion(type: Class<*>): Boolean =
        TypeIds.listsSubtypes(type) || PolymorphicTypes.sealedAlternatives(type) != null

    /** The alternatives of [type], with its class; null for a type that is no union, or whose schema is declared. */
    fun alternativesOf(type: SchemaType): Written? {
        if (writer.declared.declares(type.raw) || !isUnion(type.raw)) return null
        val leaves = PolymorphicTypes.sealedAlternatives(type.raw)
        val listed = type.raw.getAnnotation(JsonSubTypes::class.java)?.value.orEmpty()
        val schema = when {
            leaves != null -> alternatives(leaves.map { writer.reference(SchemaTypes.subtypeOf(type, it)) })
            listed.any { it.value.java == type.raw } -> alternatives(listed.map { listedAs(type, it) })
            else -> writer.inlined(type, after = Stage.ALTERNATIVES)
        }
        schema.put(WireTypes.CLASS_KEYWORD, type.className)
        return Written(schema, described = false)
    }

    /** Writes the subtypes [type] lists into [schema], and answers whether it lists any. */
    fun writeSubtypes(schema: ObjectNode, type: SchemaType): Boolean {
        val subtypes = subtypesOf(type)
        if (subtypes.isEmpty()) return false
        val alternatives = schema.putArray(if (subtypes.size == 1) SchemaMerging.ALL_OF else SchemaMerging.ANY_OF)
        subtypes.forEach { alternatives.add(writer.reference(it)) }
        return true
    }

    /** The subtypes [type] lists, by itself or in a bundle; none for one whose own object is written. */
    fun subtypesOf(type: SchemaType): List<SchemaType> =
        if (type.raw in ownObjects) emptyList() else subtypesOf(type, subtypesOn(type.raw))

    /** The subtypes [listed] for a value declared as [type]. */
    fun subtypesOf(type: SchemaType, listed: JsonSubTypes?): List<SchemaType> =
        listed?.value.orEmpty().map { SchemaTypes.subtypeOf(type, it.value.java) }

    /**
     * The object of [type] with the type id it declares or inherits; null for a type of none, or one that lists
     * subtypes itself.
     */
    fun identifiedOf(type: SchemaType): Written? {
        if (subtypesOn(type.raw) != null) return null
        val owner = idOwnerOf(type.raw) ?: return null
        val typeId = Annotations.of(owner, JsonTypeInfo::class.java, Annotations.JACKSON) ?: return null
        return identified(type, typeId, subtypesOn(owner), Json.node())
    }

    /**
     * The value of a property of [type] whose own [annotations] give it a type id, its [described] words inside; null
     * for any other property. One that turns the type's id off holds the type's object. Unless [memberDeclared] stands
     * for the whole property, type-level guards still run on [type] before skipping earlier stages.
     */
    fun identifiedOf(
        type: SchemaType,
        annotations: MemberAnnotations,
        memberDeclared: Boolean = false,
        described: () -> ObjectNode,
    ): Written? {
        if (subtypesOn(type.raw) != null) return null
        val typeId = annotations.jackson(JsonTypeInfo::class.java) ?: return null
        if (typeId.use == JsonTypeInfo.Id.NONE) {
            if (!memberDeclared) {
                References.requireNotStandalone(type, writer.declared::declares)
                SchemaGuards.checkType(type.raw, writer.declared, writer.inputs.mixIns)
            }
            return Written(alternatives(listOf(writer.reference(type, after = Stage.TYPE_ID))))
        }
        if (nameOf(type.raw, typeId, null) == null) return null
        if (!memberDeclared) {
            References.requireNotStandalone(type, writer.declared::declares)
            SchemaGuards.checkType(type.raw, writer.declared, writer.inputs.mixIns)
        }
        return identified(type, typeId, annotations.jackson(JsonSubTypes::class.java), described())
    }

    /** A type whose type id and subtypes a mix-in of Wow's declares, or a subtype one lists; null for any other. */
    fun mixedInOf(type: SchemaType): Written? {
        val mixIns = writer.inputs.mixIns
        mixIns.mixInSpecOf(type.raw)?.let { mixedIn ->
            val schema = alternatives(mixedIn.subtypes.map { writer.reference(SchemaTypes.of(it.value.java)) })
            schema.put(WireTypes.CLASS_KEYWORD, type.raw.name)
            return Written(schema, described = false)
        }
        val (property, name) = mixIns.subtypeOf(type.raw) ?: return null
        val schema = writer.inlined(type, after = Stage.DECLARED)
        val properties = schema.get(SchemaMerging.PROPERTIES) as? ObjectNode
            ?: schema.putObject(SchemaMerging.PROPERTIES)
        properties.putObject(property).put(SchemaMerging.CONST, name)
        val required = schema.get(SchemaMerging.REQUIRED) as? ArrayNode ?: schema.putArray(SchemaMerging.REQUIRED)
        if (required.none { it.asString() == property }) required.add(property)
        return Written(schema, described = false)
    }

    private fun alternatives(schemas: List<ObjectNode>): ObjectNode {
        val schema = Json.node()
        val alternatives = schema.putArray(if (schemas.size == 1) SchemaMerging.ALL_OF else SchemaMerging.ANY_OF)
        schemas.forEach(alternatives::add)
        return schema
    }

    /** The alternative [entry] is of the open class [type], itself among the ones it lists. */
    private fun listedAs(type: SchemaType, entry: JsonSubTypes.Type): ObjectNode {
        val raw = type.raw
        if (entry.value.java != raw) return writer.reference(SchemaTypes.subtypeOf(type, entry.value.java))
        val added = ownObjects.add(raw)
        val own = try {
            writer.reference(type, after = Stage.ALTERNATIVES)
        } finally {
            if (added) ownObjects.remove(raw)
        }
        val typeId = TypeIds.typeIdOf(raw) ?: return own
        val name = if (typeId.use == JsonTypeInfo.Id.CLASS) raw.name else entry.name.ifEmpty { ownNameOf(raw) }
        return identified(raw, typeId, name, own, Json.node())?.put(WireTypes.CLASS_KEYWORD, type.className) ?: own
    }

    /** The name Jackson gives the class [type] by its annotations, else its simple name behind its outer class's. */
    private fun ownNameOf(type: Class<*>): String {
        val writing = StateJson.mapper._serializationContext()
        return writing.annotationIntrospector.findTypeName(writing.config, writing.introspectClassAnnotations(type))
            .orEmpty().ifEmpty { type.name.substringAfterLast('.') }
    }

    private fun identified(
        type: SchemaType,
        typeId: JsonTypeInfo,
        listed: JsonSubTypes?,
        words: ObjectNode,
    ): Written? {
        val name = nameOf(type.raw, typeId, listed) ?: return null
        if (typeId.include == JsonTypeInfo.As.EXTERNAL_PROPERTY) return null
        val own = writer.reference(type, after = Stage.TYPE_ID)
        return identified(type.raw, typeId, name, own, words)?.let { Written(it, described = false) }
    }

    /** The object [own] of [type] with its type id, its [name], where [typeId] has it, and [words] beside the two. */
    private fun identified(
        type: Class<*>,
        typeId: JsonTypeInfo,
        name: String,
        own: ObjectNode,
        words: ObjectNode,
    ): ObjectNode? = when (typeId.include) {
        JsonTypeInfo.As.WRAPPER_ARRAY -> {
            val schema = Json.node().put(SchemaMerging.TYPE, SchemaWriter.ARRAY)
            val items = schema.putArray(SchemaMerging.PREFIX_ITEMS)
            items.addObject().put(SchemaMerging.TYPE, SchemaWriter.STRING).put(SchemaMerging.CONST, name)
            items.add(beside(own, words))
            schema
        }
        JsonTypeInfo.As.WRAPPER_OBJECT -> {
            val schema = Json.node().put(SchemaMerging.TYPE, SchemaWriter.OBJECT)
            schema.putObject(SchemaMerging.PROPERTIES).set(name, beside(own, words))
            schema.putArray(SchemaMerging.REQUIRED).add(name)
            schema
        }
        JsonTypeInfo.As.PROPERTY, JsonTypeInfo.As.EXISTING_PROPERTY -> {
            val property = typeId.property.ifEmpty { typeId.use.defaultPropertyName }
            val identity = words.put(SchemaMerging.TYPE, SchemaWriter.OBJECT)
            identity.putObject(SchemaMerging.PROPERTIES).putObject(property).put(SchemaMerging.CONST, name)
            // A value of the default class is read without its id too.
            if (type != typeId.defaultImpl.java) identity.putArray(SchemaMerging.REQUIRED).add(property)
            allOf(own, identity)
        }
        else -> null
    }

    private fun beside(own: ObjectNode, words: ObjectNode): ObjectNode =
        if (words.isEmpty) own else allOf(own, words)

    private fun allOf(own: ObjectNode, words: ObjectNode): ObjectNode {
        val schema = Json.node()
        schema.putArray(SchemaMerging.ALL_OF).add(own).add(words)
        return schema
    }

    /** What [typeId] writes for the class [type], one of those [listed]; null for an id no schema names a class by. */
    private fun nameOf(type: Class<*>, typeId: JsonTypeInfo, listed: JsonSubTypes?): String? = when (typeId.use) {
        JsonTypeInfo.Id.CLASS -> type.name
        JsonTypeInfo.Id.NAME ->
            listed?.value.orEmpty().firstOrNull { it.value.java == type }?.name?.ifEmpty { null }
                ?: Annotations.of(type, JsonTypeName::class.java, Annotations.JACKSON)?.value?.ifEmpty { null }
                ?: nestedNameOf(type)
        else -> null
    }

    /** The simple name of [type] behind the ones of the classes that hold it (`Outer$Inner`). */
    private fun nestedNameOf(type: Class<*>): String =
        generateSequence(type) { it.declaringClass }.toList().asReversed().joinToString("$") { it.simpleName }

    private fun subtypesOn(type: Class<*>): JsonSubTypes? =
        Annotations.of(type, JsonSubTypes::class.java, Annotations.JACKSON)

    /** The class that declares the type id of [type]: itself or a supertype, by the annotation or a bundle with it. */
    private fun idOwnerOf(type: Class<*>): Class<*>? = TypeIds.idOwnerOf(type)
        ?: generateSequence(type) { it.superclass }.flatMap { sequenceOf(it) + it.interfaces }
            .firstOrNull { Annotations.of(it, JsonTypeInfo::class.java, Annotations.JACKSON) != null }
}
