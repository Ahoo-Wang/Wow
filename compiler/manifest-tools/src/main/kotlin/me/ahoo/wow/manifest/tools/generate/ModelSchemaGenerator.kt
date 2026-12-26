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

import com.fasterxml.jackson.annotation.JsonClassDescription
import me.ahoo.wow.manifest.tools.model.DeclaredProperties
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.JsonReading
import me.ahoo.wow.manifest.tools.schema.OpenClasses
import me.ahoo.wow.manifest.tools.schema.PropertyIndex
import me.ahoo.wow.manifest.tools.schema.SchemaWords
import me.ahoo.wow.manifest.tools.schema.WireTypes
import tools.jackson.databind.node.ObjectNode

/**
 * What a run writes schemas from, beside the classes: the walked [models] of what Wow's JSON writes and reads, the
 * schemas the module [declared], by class or property, the [states] whose properties may lead a query index, and the
 * unwrapped properties a reader may find [leftOut] (`<class>#<property>`), of which a schema requires none.
 */
internal class GenerationInputs(
    val models: WrittenModels,
    val declared: Map<String, ObjectNode>,
    val states: Set<Class<*>>,
    val leftOut: Set<String>,
)

/**
 * Writes the JSON Schemas (2020-12) of a Manifest's `$defs` from the walked model of what Wow's JSON writes and reads
 * (`WrittenModel`), in one pass over the classes a fragment names:
 *
 * - each class asked for is a definition, and so is each type referred to more than once, itself included; a type
 *   referred to once is written in its place, as every list, set, array and Jackson tree is ([Definitions]);
 * - an object's properties are the ones the model holds ([ObjectWriter]), a value is written by its scalar, its
 *   enumeration's constants or its containers ([ValueWriter], [ContainerWriter]), and one of a type id as the classes
 *   it may be of ([UnionWriter]);
 * - a property's own words, bounds and query keywords stand beside its type's ([MemberMetadata]).
 *
 * It refuses nothing: what no schema can describe the introspection refuses before, naming each.
 */
internal class ModelSchemaGenerator(private val inputs: GenerationInputs, private val load: (String) -> Class<*>?) {
    /** The [schemas] generated for a run, together with the per-state `@QueryIndex` declarations collected on properties. */
    class Generated(
        val schemas: Map<String, Map<String, Any?>>,
        val propertyIndexes: (Class<*>) -> List<PropertyIndex> = { emptyList() },
    )

    /**
     * The schemas of [types], each under its key, of the classes the declared schemas used refer to, and of each type
     * they refer to more than once, but those of the [existing] definitions, together with collected property indexes.
     */
    fun generate(types: Map<String, Class<*>>, existing: Set<String> = emptySet()): Generated {
        val writer = SchemaWriter(inputs)
        val roots = LinkedHashMap<String, ObjectNode>()
        types.forEach { (key, type) -> roots[key] = writer.reference(SchemaTypes.of(type)) }
        val seen = HashSet(roots.keys + existing)
        while (true) {
            val pending = writer.declared.takeReferences().filter(seen::add)
            if (pending.isEmpty()) break
            pending.forEach { key -> load(key)?.let { roots[key] = writer.reference(SchemaTypes.of(it)) } }
        }
        val definitions = writer.definitions.resolve()
        SchemaMerging.fold(roots.values, definitions)
        val schemas = (roots + definitions.schemas).mapValues { (_, schema) -> SchemaWords.inPlace(Json.mapOf(schema)) }
        return Generated(schemas, writer::propertyIndexes)
    }
}

/**
 * The ways a type is written otherwise than as an object of its properties, in the order they are asked. A type is
 * asked anew after a stage by what that stage writes around it: the object a type id wraps, the properties beside an
 * unwrapped one.
 */
internal enum class Stage {
    /** A type of a type id, as the classes a value of it may be of. */
    ALTERNATIVES,

    /** An enumeration written by a `@JsonValue` that is no text, or as the module declares. */
    ENUM_VALUES,

    /** A class of unwrapped members, as all of them must hold beside its own properties. */
    UNWRAPPED,

    /** An enumeration written by the text `@EnumNaming`, a `@JsonValue` or a `@JsonProperty` gives its constants. */
    ENUM_NAMES,

    /** A class of a type id, as its object with the id around it. */
    TYPE_ID,

    /** A class of unwrapped members whose type id is written by the property that holds it. */
    HELD_UNWRAPPED,

    /** A class whose schema the module, a mix-in of Wow's or its `@JsonValue` gives. */
    DECLARED,

    /** A scalar, any value at all, or an enumeration written by its constants' names. */
    SCALAR,
}

/**
 * A type or a property as a stage writes it, its [schema]: in each place it is used when [inline], else as a definition
 * of its own; with the words of its class, and of its property, beside it when [described].
 */
internal class Written(val schema: ObjectNode, val inline: Boolean = false, val described: Boolean = true)

/** Writes types, one run's, into the places that hold them and the [definitions] these refer to. */
internal class SchemaWriter(val inputs: GenerationInputs) {
    val definitions = Definitions()
    val declared = DeclaredSchemas(inputs.declared)
    val containers = ContainerWriter(this)
    val unions = UnionWriter(this)
    private val members = MemberWriter(this)
    private val objects = ObjectWriter(this, members)
    private val values = ValueWriter(this)
    private val properties = DeclaredProperties(inputs.models)

    /** The `@QueryIndex` declarations collected on [state]'s properties during this run. */
    fun propertyIndexes(state: Class<*>): List<PropertyIndex> = members.propertyIndexes(state)

    /** A place that holds a value of [type], as the stages after [after] write it: a reference, or what is inline. */
    fun reference(type: SchemaType, after: Stage? = null): ObjectNode =
        Json.node().also { write(it, type, after = after) }

    /** The schema of [type] itself, as the stages after [after] write it, no definition of it made. */
    fun inlined(type: SchemaType, after: Stage? = null): ObjectNode =
        Json.node().also { write(it, type, inline = true, after = after) }

    /**
     * Writes into [place] a value of [type], or null when [nullable], as the stages after [after] write it; each item
     * of an array by [item].
     */
    fun write(
        place: ObjectNode,
        type: SchemaType,
        nullable: Boolean = false,
        inline: Boolean = false,
        after: Stage? = null,
        item: (SchemaType) -> ObjectNode = { reference(it) },
    ) {
        val key = DefinitionKey(type, after)
        if (!inline && key in definitions) return definitions.refer(key, place, nullable)
        val written = writtenOf(type, after)
        val inPlace = inline || (written?.inline ?: type.isCollection)
        val schema = if (inPlace) place else definitions.define(key).also { definitions.refer(key, place, nullable) }
        val described = fill(schema, type, written, item)
        if (nullable && inPlace) SchemaMerging.nullable(schema)
        if (described) SchemaMerging.mergeMissing(schema, wordsOf(type, schema))
        describe(schema, type)
    }

    /**
     * Writes into [schema] what a value of [type] is, as a stage has [written] it or by its shape, and answers whether
     * the words of its class stand beside it.
     */
    private fun fill(
        schema: ObjectNode,
        type: SchemaType,
        written: Written?,
        item: (SchemaType) -> ObjectNode,
    ): Boolean {
        when {
            written != null -> schema.setAll(written.schema)
            type.isCollection -> containers.writeItems(schema, type, item)
            unions.writeSubtypes(schema, type) -> return false
            else -> objects.write(schema, type)
        }
        return written?.described != false
    }

    /**
     * What the class of [type] says of itself beside [schema]: its words, and the values of a map, which a map met as
     * a type of its own is described by.
     */
    fun wordsOf(type: SchemaType, schema: ObjectNode): ObjectNode {
        val words = Json.node()
        SchemaWords.titleOf(type.raw)?.let { words.put(SchemaWords.TITLE, it) }
        val description = SchemaWords.descriptionOf(type.raw)
            ?: Annotations.of(type.raw, JsonClassDescription::class.java, Annotations.JACKSON)?.value
        description?.let { words.put(SchemaWords.DESCRIPTION, it) }
        val types = schema.path(SchemaMerging.TYPE)
        val named = types.stringValue(null) == OBJECT || types.any { it.asString() == OBJECT }
        if (type.isMap && (named || types.isMissingNode)) {
            val value = SchemaTypes.argumentFor(type, Map::class.java, 1)
            if (!References.isAmongValues(value) && !value.isAny) {
                words.set(SchemaMerging.ADDITIONAL_PROPERTIES, reference(value))
            }
        }
        return words
    }

    private fun writtenOf(type: SchemaType, after: Stage?): Written? {
        type.nullableValue?.let { value ->
            return Written(containers.nullable(value, null), inline = true, described = false)
        }
        val stages = Stage.entries.asSequence().filter { after == null || it > after }
        return stages.firstNotNullOfOrNull { writtenAt(it, type) }
    }

    private fun writtenAt(stage: Stage, type: SchemaType): Written? = when (stage) {
        Stage.ALTERNATIVES -> unions.alternativesOf(type)
        Stage.ENUM_VALUES -> values.enumValuesOf(type.raw)
        Stage.UNWRAPPED -> objects.unwrappedOf(type, idHeld = false)
        Stage.ENUM_NAMES -> values.enumNamesOf(type.raw)
        Stage.TYPE_ID -> unions.identifiedOf(type)
        Stage.HELD_UNWRAPPED -> objects.unwrappedOf(type, idHeld = true)
        Stage.DECLARED -> values.declaredOf(type.raw) ?: unions.mixedInOf(type) ?: values.givenOf(type.raw)
        Stage.SCALAR -> values.scalarOf(type)
    }

    /** What [schema], of [type], says by the type's class whoever wrote it: its format, its bounds and its class. */
    private fun describe(schema: ObjectNode, type: SchemaType) {
        if (type.nullableValue != null) return
        val raw = type.raw
        SchemaWords.writeEnumDescriptions(schema, raw)
        if (OpenClasses.isObject(schema)) {
            OpenClasses.describe(schema, raw, DescribedClass(raw, Json.mapper).writing) {
                properties.anyGetterPlace(raw)
            }
            JsonReading.describe(schema, raw)
        }
        WireTypes.FORMATS[raw]?.let { if (!schema.has(WireTypes.FORMAT)) schema.put(WireTypes.FORMAT, it) }
        WireTypes.BOUNDS[raw]?.let { WireTypes.putBounds(schema, it) }
        if (Set::class.java.isAssignableFrom(raw)) schema.put(WireTypes.UNIQUE_ITEMS, true)
        if (WireTypes.isNamed(raw)) schema.put(WireTypes.CLASS_KEYWORD, type.className)
    }

    companion object {
        const val OBJECT = "object"
        const val ARRAY = "array"
        const val STRING = "string"
    }
}
