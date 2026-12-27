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
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.tools.model.TypeIds
import me.ahoo.wow.manifest.tools.schema.PolymorphicTypes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.WireTypes
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Writes the types of a type id: a base type as `anyOf` of `$ref`s (even with one subtype) carrying `x-wow-type-id`,
 * each subtype's `$defs` definition holding its own type id directly (no `allOf` wrapper or duplicate `-2` definition),
 * and any position whose own `@JsonTypeInfo` writes another type id than its class does (or none, `Id.NONE`, where the
 * class has one) written in place (#10484).
 *
 * One alternative is no `$ref`: an open class that lists itself among its subtypes is the union by its name, so its own
 * object, one of the alternatives, has no name left in `$defs` and is written in the union ([listedAs]).
 */
internal class UnionWriter(private val writer: SchemaWriter) {
    /** The open classes that list themselves among their subtypes, while their own object is written. */
    private val ownObjects = HashSet<Class<*>>()

    /** Types currently being written in place for a position-level `@JsonTypeInfo` without passing through a `$ref`. */
    private var inlining = LinkedHashSet<SchemaType>()

    /** Enters a `$defs` definition boundary, resetting the active inline-position chain so `$ref` breaks cycles. */
    fun enterDefinition(): LinkedHashSet<SchemaType> {
        val saved = inlining
        inlining = LinkedHashSet()
        return saved
    }

    /** Restores the active inline-position chain saved by [enterDefinition]. */
    fun exitDefinition(saved: LinkedHashSet<SchemaType>) {
        inlining = saved
    }

    /** Whether a value of [type] is one of the classes it lists, or of a sealed type's subclasses. */
    fun isUnion(type: Class<*>): Boolean {
        if (PolymorphicTypes.sealedAlternatives(type) != null) return true
        if (!TypeIds.listsSubtypes(type)) return false
        val typeId = Annotations.of(type, JsonTypeInfo::class.java, Annotations.JACKSON)
        return typeId?.use != JsonTypeInfo.Id.NONE || subtypesOn(type)?.value.orEmpty().size > 1
    }

    /** The alternatives of [type], with its class and `x-wow-type-id`; null for a non-union or declared schema. */
    fun alternativesOf(type: SchemaType): Written? {
        if (writer.declared.declares(type.raw) || !isUnion(type.raw)) return null
        val leaves = PolymorphicTypes.sealedAlternatives(type.raw)
        val listedAnnotation = subtypesOn(type.raw)
        val listed = listedAnnotation?.value.orEmpty()
        val subtypeClasses = leaves ?: listed.map { it.value.java }
        val schema = when {
            leaves != null -> alternatives(leaves.map { writer.reference(SchemaTypes.subtypeOf(type, it)) })
            listed.any { it.value.java == type.raw } -> alternatives(listed.map { listedAs(type, it) })
            else -> writer.inlined(type, after = Stage.ALTERNATIVES)
        }
        typeIdMetadataOf(type.raw, listedAnnotation, subtypeClasses)?.let {
            schema.set(SchemaDialect.TYPE_ID, it)
        }
        schema.put(WireTypes.CLASS_KEYWORD, type.className)
        return Written(schema, described = false)
    }

    /** Writes the subtypes [type] lists into [schema] as `anyOf` with `x-wow-type-id`, and answers whether it lists any. */
    fun writeSubtypes(schema: ObjectNode, type: SchemaType): Boolean {
        if (!isUnion(type.raw)) return false
        val listedAnnotation = subtypesOn(type.raw)
        val subtypes = subtypesOf(type)
        if (subtypes.isEmpty()) return false
        val alternatives = schema.putArray(SchemaMerging.ANY_OF)
        subtypes.forEach { alternatives.add(writer.reference(it)) }
        typeIdMetadataOf(type.raw, listedAnnotation, subtypes.map { it.raw })?.let {
            schema.set(SchemaDialect.TYPE_ID, it)
        }
        return true
    }

    /** The subtypes [type] lists, by itself or in a bundle; none for one whose own object is written. */
    fun subtypesOf(type: SchemaType): List<SchemaType> =
        if (type.raw in ownObjects) emptyList() else subtypesOf(type, subtypesOn(type.raw))

    /** The subtypes [listed] for a value declared as [type]. */
    fun subtypesOf(type: SchemaType, listed: JsonSubTypes?): List<SchemaType> =
        listed?.value.orEmpty().map { SchemaTypes.subtypeOf(type, it.value.java) }

    /** Builds `x-wow-type-id` for a property-level union with [annotations] and [subtypes]; null when no type id applies. */
    fun propertyTypeIdOf(annotations: MemberAnnotations, subtypes: List<SchemaType>): ObjectNode? {
        val typeId = annotations.jackson(JsonTypeInfo::class.java) ?: return null
        val listed = annotations.jackson(JsonSubTypes::class.java)
        return typeIdMetadata(typeId, listed, subtypes.map { it.raw })
    }

    /**
     * The object of [type] with the type id it declares or inherits, merged directly into its `$defs` schema; null for
     * a type of none, or one that lists subtypes itself.
     */
    fun identifiedOf(type: SchemaType): Written? {
        if (subtypesOn(type.raw) != null) return null
        val owner = idOwnerOf(type.raw) ?: return null
        val typeId = Annotations.of(owner, JsonTypeInfo::class.java, Annotations.JACKSON) ?: return null
        return identified(type, typeId, subtypesOn(owner), Json.node(), inPlace = false)
    }

    /**
     * The value of a property of [type] whose own [annotations] give it another type id than its class has, or none
     * where it has one (`Id.NONE`), written in place with [described] words merged. Null for any other property, which
     * refers to its class's definition, one that says the type id its class says among them. Refuses a type that
     * reaches itself only through such inlined positions (#10484).
     */
    fun identifiedOf(type: SchemaType, annotations: MemberAnnotations, described: () -> ObjectNode): Written? {
        if (subtypesOn(type.raw) != null) return null
        val typeId = annotations.jackson(JsonTypeInfo::class.java) ?: return null
        val listed = annotations.jackson(JsonSubTypes::class.java)
        if (writtenIdOf(type.raw, typeId, listed) == ownIdOf(type.raw)) return null
        if (typeId.use == JsonTypeInfo.Id.NONE) {
            References.requireNotStandalone(type, writer.declared::declares)
            SchemaGuards.checkType(type.raw, writer.declared, writer.inputs.mixIns)
            val own = inlinedPosition(type)
            SchemaMerging.mergeMissing(own, described())
            return Written(own, inline = true, described = false)
        }
        if (nameOf(type.raw, typeId, null) == null) return null
        References.requireNotStandalone(type, writer.declared::declares)
        SchemaGuards.checkType(type.raw, writer.declared, writer.inputs.mixIns)
        return identified(type, typeId, listed, described(), inPlace = true)
    }

    /** A type whose type id and subtypes a mix-in of Wow's declares, or a subtype one lists; null for any other. */
    fun mixedInOf(type: SchemaType): Written? {
        val mixIns = writer.inputs.mixIns
        mixIns.mixInSpecOf(type.raw)?.let { mixedIn ->
            val schema = alternatives(mixedIn.subtypes.map { writer.reference(SchemaTypes.of(it.value.java)) })
            val typeIdNode = Json.node().put("property", mixedIn.property)
            mixedIn.defaultId?.let { typeIdNode.put("default", it) }
            schema.set(SchemaDialect.TYPE_ID, typeIdNode)
            schema.put(WireTypes.CLASS_KEYWORD, type.raw.name)
            return Written(schema, described = false)
        }
        val subtype = mixIns.subtypeOf(type.raw) ?: return null
        val schema = writer.inlined(type, after = Stage.DECLARED)
        mergePropertyTypeId(schema, subtype.property, subtype.name, required = !subtype.isDefault)
        return Written(schema, described = false)
    }

    private fun alternatives(schemas: List<ObjectNode>): ObjectNode {
        val schema = Json.node()
        val alternatives = schema.putArray(SchemaMerging.ANY_OF)
        schemas.forEach(alternatives::add)
        return schema
    }

    /** The alternative [entry] is of the open class [type], itself among the ones it lists. */
    private fun listedAs(type: SchemaType, entry: JsonSubTypes.Type): ObjectNode {
        val raw = type.raw
        if (entry.value.java != raw) return writer.reference(SchemaTypes.subtypeOf(type, entry.value.java))
        val added = ownObjects.add(raw)
        val own = try {
            writer.inlined(type, after = Stage.ALTERNATIVES)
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
        inPlace: Boolean,
    ): Written? {
        val name = nameOf(type.raw, typeId, listed) ?: return null
        if (typeId.include == JsonTypeInfo.As.EXTERNAL_PROPERTY) return null
        val own = if (inPlace) inlinedPosition(type) else writer.inlined(type, after = Stage.TYPE_ID)
        return identified(type.raw, typeId, name, own, words)?.let { Written(it, inline = inPlace, described = false) }
    }

    /** Writes [type]'s bare object in place for a position-level `@JsonTypeInfo`, refusing inline self-recursion. */
    private fun inlinedPosition(type: SchemaType): ObjectNode {
        check(inlining.add(type)) {
            val cycle = (inlining.toList() + type).joinToString(" -> ") { it.name }
            "Cyclic inline @JsonTypeInfo position ($cycle): a class that reaches itself only through positions " +
                "writing another type id or Id.NONE cannot be factored into \$defs; move @JsonTypeInfo onto the class " +
                "or break the cycle with a plain typed property."
        }
        return try {
            writer.inlined(type, after = Stage.TYPE_ID)
        } finally {
            inlining.remove(type)
        }
    }

    /** The object [own] of [type] with its type id, its [name], where [typeId] has it, and [words] merged. */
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
            items.add(own)
            SchemaMerging.mergeMissing(schema, words)
            schema
        }
        JsonTypeInfo.As.WRAPPER_OBJECT -> {
            val schema = Json.node().put(SchemaMerging.TYPE, SchemaWriter.OBJECT)
            schema.putObject(SchemaMerging.PROPERTIES).set(name, own)
            schema.putArray(SchemaMerging.REQUIRED).add(name)
            SchemaMerging.mergeMissing(schema, words)
            schema
        }
        JsonTypeInfo.As.PROPERTY, JsonTypeInfo.As.EXISTING_PROPERTY -> {
            // A value of the default class is read without its id too.
            mergePropertyTypeId(own, propertyOf(typeId), name, required = type != typeId.defaultImpl.java)
            SchemaMerging.mergeMissing(own, words)
            own
        }
        else -> null
    }

    /** Merges the `PROPERTY`/`EXISTING_PROPERTY` type id [name] for [property] directly into [own] (sorted, no `allOf`). */
    private fun mergePropertyTypeId(own: ObjectNode, property: String, name: String, required: Boolean) {
        val properties = LinkedHashMap<String, JsonNode>()
        (own.get(SchemaMerging.PROPERTIES) as? ObjectNode)?.properties()?.forEach { (k, v) -> properties[k] = v }
        val existing = properties[property] as? ObjectNode
        val propSchema = if (existing != null) {
            existing.deepCopy().apply {
                stripReadOnly(this)
                put(SchemaMerging.CONST, name)
            }
        } else {
            Json.node().put(SchemaMerging.CONST, name)
        }
        properties[property] = propSchema
        val propsNode = own.putObject(SchemaMerging.PROPERTIES)
        properties.keys.sorted().forEach { k -> propsNode.set(k, properties.getValue(k)) }
        val req = linkedSetOf<String>()
        (own.get(SchemaMerging.REQUIRED) as? ArrayNode)?.values()?.forEach { req += it.asString() }
        if (required) req += property else req -= property
        if (req.isEmpty()) {
            own.remove(SchemaMerging.REQUIRED)
        } else {
            val reqNode = own.putArray(SchemaMerging.REQUIRED)
            req.sorted().forEach(reqNode::add)
        }
    }

    private fun stripReadOnly(node: ObjectNode) {
        node.remove(SchemaShapes.READ_ONLY)
        val parts = node.get(SchemaMerging.ALL_OF) as? ArrayNode ?: return
        for (index in parts.size() - 1 downTo 0) {
            val part = parts.get(index) as ObjectNode
            stripReadOnly(part)
            if (part.isEmpty) parts.remove(index)
        }
    }

    private fun typeIdMetadataOf(
        type: Class<*>,
        listed: JsonSubTypes?,
        subtypes: List<Class<*>>,
    ): ObjectNode? {
        val owner = idOwnerOf(type) ?: return null
        val typeId = Annotations.of(owner, JsonTypeInfo::class.java, Annotations.JACKSON) ?: return null
        return typeIdMetadata(typeId, listed ?: subtypesOn(owner), subtypes)
    }

    private fun typeIdMetadata(
        typeId: JsonTypeInfo,
        listed: JsonSubTypes?,
        subtypes: List<Class<*>>,
    ): ObjectNode? {
        if (typeId.use == JsonTypeInfo.Id.NONE) return null
        val node = when (typeId.include) {
            JsonTypeInfo.As.PROPERTY, JsonTypeInfo.As.EXISTING_PROPERTY ->
                Json.node().put("property", propertyOf(typeId))
            JsonTypeInfo.As.WRAPPER_OBJECT -> Json.node().put("wrapper", "object")
            JsonTypeInfo.As.WRAPPER_ARRAY -> Json.node().put("wrapper", "array")
            else -> return null
        }
        val defaultClass = typeId.defaultImpl.java
        if (defaultClass in subtypes) {
            nameOf(defaultClass, typeId, listed)?.let { node.put("default", it) }
        }
        return node
    }

    /**
     * The type id a value of a class is written with, as a schema tells it: where it stands ([include]), the [property]
     * that holds it if one does, its [name], and whether a value of the class is read without it ([isDefault]).
     */
    private data class WrittenId(
        val include: JsonTypeInfo.As,
        val property: String?,
        val name: String,
        val isDefault: Boolean,
    )

    /** What [typeId] writes with a value of the class [type], one of those [listed]; null where no schema tells it. */
    private fun writtenIdOf(type: Class<*>, typeId: JsonTypeInfo, listed: JsonSubTypes?): WrittenId? {
        val name = nameOf(type, typeId, listed) ?: return null
        return when (val include = typeId.include) {
            JsonTypeInfo.As.PROPERTY, JsonTypeInfo.As.EXISTING_PROPERTY ->
                WrittenId(include, propertyOf(typeId), name, isDefault = type == typeId.defaultImpl.java)
            JsonTypeInfo.As.WRAPPER_OBJECT, JsonTypeInfo.As.WRAPPER_ARRAY ->
                WrittenId(include, property = null, name, isDefault = false)
            else -> null
        }
    }

    /** The type id the class [type] declares or inherits, as its definition holds it; null for a class of none. */
    private fun ownIdOf(type: Class<*>): WrittenId? {
        val owner = idOwnerOf(type) ?: return null
        val typeId = Annotations.of(owner, JsonTypeInfo::class.java, Annotations.JACKSON) ?: return null
        return writtenIdOf(type, typeId, subtypesOn(owner))
    }

    /** The property [typeId] is held in, where a property holds it. */
    private fun propertyOf(typeId: JsonTypeInfo): String = typeId.property.ifEmpty { typeId.use.defaultPropertyName }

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
