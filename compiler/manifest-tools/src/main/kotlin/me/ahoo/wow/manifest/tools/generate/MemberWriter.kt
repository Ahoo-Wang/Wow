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
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.schema.MapKeys
import me.ahoo.wow.manifest.tools.schema.PropertyIndex
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.AnnotatedElement
import java.util.Optional
import kotlin.reflect.KType

/**
 * What a schema is written of when it is a property's: the [member], the [type] of its value, its declared one or one
 * of those it may be, and its [annotations]. [argument] is the index of the type argument whose annotations bound the
 * value, an `Optional`'s or an item's; an [isItem] is an element or a value of the property's container.
 */
internal class MemberValue(
    val member: DescribedMember,
    val type: SchemaType,
    val annotations: MemberAnnotations,
    val argument: Int? = null,
    val isItem: Boolean = false,
    val internalName: String = member.name,
) {
    /** An item of this container, of the type [item], the argument [index] of the container's. */
    fun itemOf(item: SchemaType, index: Int): MemberValue =
        MemberValue(member, item, annotations, index, isItem = true, internalName = internalName)
}

/** Writes the properties of an object: what each holds, or null, and the words, bounds and keywords of its own. */
internal class MemberWriter(private val writer: SchemaWriter) {
    val presence = Presence(writer.inputs.models, writer.inputs.marks)
    private val metadata = MemberMetadata(writer.inputs.states, presence, ::referencesOf)
    private val values = ValueWriter(writer)

    /** The `@QueryIndex` declarations collected on [state]'s properties during this run. */
    fun propertyIndexes(state: Class<*>): List<PropertyIndex> = metadata.propertyIndexes(state)

    /** The schema of the property [held] is. */
    fun write(held: ObjectMember): ObjectNode {
        val member = held.member
        val bare = held.type.value
        SchemaGuards.checkMember(member, bare, writer.declared)
        val annotations = MemberAnnotations(member)
        val declared = writer.declared.declares(member)
        val kotlinType = KotlinMembers.boundTypeOf(member.described, member.member) ?: member.kotlinType
        val options = optionsOf(held, bare, kotlinType, annotations, declared)
        val nullable = !declared &&
            (References.isReference(bare) || SchemaTypes.keepsArgumentNull(held.type, kotlinType)) ||
            presence.takesNull(member, bare.raw) ||
            ValidationBounds.isAlwaysNull(annotations)
        val values = options.map { option ->
            val target = option.value
            MemberValue(member, target, annotations, argumentOf(bare, target), internalName = held.internalName)
        }
        val listed = annotations.jackson(JsonSubTypes::class.java)
        val isPropertyUnion = !declared && !writer.unions.isUnion(bare.raw) &&
            !listed?.value.isNullOrEmpty()
        if (!isPropertyUnion) {
            values.singleOrNull()?.let { return write(it, nullable) }
        }
        val schema = Json.node()
        val alternatives = schema.putArray(SchemaMerging.ANY_OF)
        values.forEach { alternatives.add(write(it, nullable = false, includeWords = false)) }
        writer.unions.propertyTypeIdOf(annotations, options)?.let { schema.set(SchemaDialect.TYPE_ID, it) }
        val result = if (nullable) SchemaMerging.nullable(schema) else schema
        SchemaMerging.mergeMissing(
            result,
            metadata.of(MemberValue(member, bare, annotations, internalName = held.internalName)),
        )
        return result
    }

    /** The types a value of the property is described as: a reference's referent, else its own, else its subtypes. */
    private fun optionsOf(
        held: ObjectMember,
        type: SchemaType,
        kotlinType: KType?,
        annotations: MemberAnnotations,
        declared: Boolean,
    ): List<SchemaType> {
        if (declared) return listOf(type)
        val marked = SchemaTypes.marked(type, kotlinType)
        val resolved = marked ?: type
        writer.containers.referentOf(resolved, whereOf(held))?.let { return listOf(it) }
        if (writer.unions.isUnion(type.raw)) return listOf(resolved)
        val listed = annotations.jackson(JsonSubTypes::class.java)
        val subtypes = if (listed == null) {
            writer.unions.subtypesOf(resolved)
        } else {
            writer.unions.subtypesOf(resolved, listed)
        }
        return subtypes.ifEmpty { listOf(resolved) }
    }

    /** The argument of the `Optional` [declared] is whose annotations bound [value], its referent; null for none. */
    private fun argumentOf(declared: SchemaType, value: SchemaType): Int? =
        0.takeIf { declared.raw == Optional::class.java && declared.arguments.firstOrNull()?.value?.raw == value.raw }

    private fun write(value: MemberValue, nullable: Boolean, includeWords: Boolean = true): ObjectNode {
        val words = if (includeWords) metadata.of(value) else Json.node()
        val written = writtenOf(value, includeWords)
        val schema = Json.node()
        if (written != null) {
            // A schema that says nothing is one part of the property's, which its words stand beside.
            if (written.schema.isEmpty) {
                schema.putArray(SchemaMerging.ALL_OF).add(written.schema)
            } else {
                schema.setAll(written.schema)
            }
            if (written.described) {
                SchemaMerging.mergeMissing(schema, words)
                SchemaMerging.mergeMissing(schema, writer.wordsOf(value.type, schema, written.isDeclared))
            }
            return if (nullable) SchemaMerging.nullable(schema) else schema
        }
        val place = when {
            words.isEmpty -> schema
            value.type.isCollection -> schema.also { SchemaMerging.mergeMissing(it, words) }
            else -> Json.node().also { schema.putArray(SchemaMerging.ALL_OF).add(it).add(words) }
        }
        writer.write(place, value.type, nullable) { item ->
            if (value.isItem) writer.reference(item) else write(value.itemOf(item.value, 0), item.nullableValue != null)
        }
        return schema
    }

    /** The property's value where not its type alone tells what is written; null where it does. */
    private fun writtenOf(value: MemberValue, includeWords: Boolean): Written? {
        val type = value.type
        val member = value.member
        writer.declared.of(member, type.raw)?.let { return Written(it, isDeclared = true) }
        writer.unions.identifiedOf(type, value.annotations) {
            if (includeWords) metadata.of(value) else Json.node()
        }?.let { return it }
        if (!value.isItem) {
            val authored = MapKeys.hasKeySerializer(annotationsOf(member))
            writer.containers.containerOf(type, valueTypeOf(member), authored, whereOf(value))
                ?.let { return Written(it) }
        }
        return values.unboxedOf(member, type.raw)
    }

    /** The Kotlin type of the property's value: of what it refers to when it is a reference. */
    private fun valueTypeOf(member: DescribedMember): KType? {
        val held = SchemaTypes.memberType(SchemaTypes.of(member.described), member.member)
        val declared = member.kotlinType
        return if (References.isReference(held)) declared?.arguments?.singleOrNull()?.type else declared
    }

    private fun annotationsOf(member: DescribedMember): List<Annotation> =
        (listOf(member.member) + member.getters).distinct()
            .flatMap { (it as AnnotatedElement).annotations.asList() } + MapKeys.parameterAnnotationsOf(member)

    /** The values of the map a property holds, which its schema refers to beside the map's own; null for none. */
    private fun referencesOf(value: MemberValue): ObjectNode? {
        if (!value.type.isMap || writer.declared.declares(value.member)) return null
        writer.containers.referencesOf(value.type, whereOf(value))?.let { return it }
        val item = SchemaTypes.argumentFor(value.type, Map::class.java, 1)
        return if (item.isAny) null else write(value.itemOf(item.value, 1), item.nullableValue != null)
    }

    private fun whereOf(held: ObjectMember): String = "${held.member.declaring.name}#${held.internalName}"

    private fun whereOf(value: MemberValue): String = "${value.member.declaring.name}#${value.internalName}"
}
