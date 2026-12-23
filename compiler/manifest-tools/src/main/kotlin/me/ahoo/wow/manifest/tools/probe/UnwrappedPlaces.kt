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
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.JavaType
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer
import tools.jackson.databind.deser.impl.UnwrappedPropertyHandler
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.util.NameTransformer

/**
 * Where Wow's JSON writes a member marked `@JsonUnwrapped` and where [reader] reads it (#10530): under the member's
 * name, or in its owner's place, by the names of its own properties. A mark does not say it. Jackson takes a
 * constructor parameter's for the reader alone, unwraps only what is written and read as an object of its properties
 * (not text, a list or a map, nor what a serializer or a deserializer without an unwrapping form handles), and gives a
 * marked constructor parameter of any other kind nothing at all. So both sides are asked as Jackson built them.
 *
 * A value written in one place and read in another is lost ([apart]), whatever schema is declared: it fails to read, or
 * is not there. One member may be read twice, by the constructor and by its field or setter after it. Where one of the
 * two reads what is written, the build makes an instance, and the member is let through only when its value is seen to
 * come back.
 */
internal class UnwrappedPlaces(reader: JsonMapper) {
    private val writing = StateJson.mapper._serializationContext()
    private val reading = reader._deserializationContext()

    /** The marked members of [type] that do not read back, by name, each with where it is written and read. */
    fun apart(type: JavaType): Map<String, String> {
        val own = propertiesOf { reading.introspectBeanDescription(type) }
        val writes = propertiesOf { writing.introspectBeanDescription(type) }
        val deserializer = attempt { reading.findRootValueDeserializer(type) } as? BeanDeserializerBase
        // A builder's marks are those of its own methods, whatever the class it builds is marked with.
        val reads = if (deserializer !is BuilderBasedDeserializer) own else propertiesOf {
            reading.introspectBeanDescriptionForBuilder(deserializer.valueType, reading.introspectBeanDescription(type))
        }
        val marked = (writes + reads).filter { membersOf(it).any { member -> transformerOf(member) != null } }
            .mapTo(LinkedHashSet()) { it.internalName }
        if (marked.isEmpty()) return emptyMap()
        val serializer = attempt { writing.findValueSerializer(type) } as? BeanSerializerBase
        if (deserializer == null || serializer == null) return emptyMap()
        val writers = serializer.properties().asSequence().filterIsInstance<BeanPropertyWriter>()
            .associateBy { WrittenModelWalkHelpers.definitionOf(it, writes)?.internalName }
        val places = Reads(deserializer)
        return marked.map { name ->
            val writer = writers[name]
            Member(
                name,
                writer,
                written = if (writer == null) NOWHERE else writtenOf(writer),
                // Jackson makes a property of its own of a parameter that carries the mark itself, beside the member's.
                read = places.placesOf(reads.filter { it.internalName == name }),
                held = own.any { it.internalName == name && (it.hasField() || it.hasGetter()) },
            )
        }.filter { isLost(type, it) }.associate { it.name to it.where }
    }

    private fun propertiesOf(description: () -> BeanDescription): List<BeanPropertyDefinition> =
        attempt { description().findProperties() }.orEmpty()

    /** A marked member: its [writer], where its value is [written] and [read], and whether its class [held] it. */
    private class Member(
        val name: String,
        val writer: BeanPropertyWriter?,
        val written: String,
        val read: List<String>,
        val held: Boolean,
    ) {
        val where: String get() = "written $written, read " + when {
            read.first() != read.last() -> "${read.first()} by the constructor and ${read.last()} after it"
            // Only a reference is told of then: an empty one is written as nothing.
            read.first() == written && written != NOWHERE -> "there as a value where it is empty"
            else -> read.first()
        }
    }

    private fun isLost(type: JavaType, member: Member): Boolean = when {
        // Nothing reads it back.
        member.read.isEmpty() -> false
        // A parameter that is no property: another may write what it reads. A write-only one is another rule's.
        member.writer == null -> !member.held && !readsBack(type)
        // Jackson writes no value in its owner's place beside a type id, and says so.
        member.writer.typeSerializer != null && member.written != UNDER_ITS_NAME -> false
        member.written !in member.read -> true
        member.writer.type.isReferenceType && member.written != UNDER_ITS_NAME -> true
        else -> member.read.any { it != member.written } && !readsBack(type, member.name, member.writer)
    }

    /** Where [writer] writes its value. */
    private fun writtenOf(writer: BeanPropertyWriter): String {
        val transformer = transformerOf(writer.member)?.takeIf { writer.isUnwrapping } ?: return UNDER_ITS_NAME
        val serializer = writer.serializer ?: attempt { writing.findPrimaryPropertySerializer(writer.type, writer) }
        val unwraps = serializer?.unwrappingSerializer(transformer)?.isUnwrappingSerializer == true
        return if (unwraps) inPlace(transformer) else UNDER_ITS_NAME
    }

    /** Where a deserializer reads its marked members: what it unwraps is none of its own properties any more. */
    private inner class Reads(deserializer: BeanDeserializerBase) {
        private val own = deserializer.properties().asSequence().mapTo(HashSet()) { it.name }
        private val creators = deserializer.creatorProperties().asSequence()
            .filter { it.member is AnnotatedParameter }.associateBy { (it.member as AnnotatedParameter).index }

        /** Where [member] is read: by the constructor, and by the field or the setter after it. */
        fun placesOf(member: List<BeanPropertyDefinition>): List<String> {
            val parameter = member.firstNotNullOfOrNull { it.constructorParameters.asSequence().firstOrNull() }
            val creator = parameter?.let { creators[it.index] }
            val unnamed = creator?.name?.startsWith(UnwrappedPropertyHandler.JSON_UNWRAPPED_NAME_PREFIX) == true
            val byCreator = creator?.let {
                if (it.name !in own) inPlace(transformerOf(it.member)) else if (unnamed) NOWHERE else UNDER_ITS_NAME
            }
            // A parameter of the member's name is what sets it: nothing does after it.
            if (creator != null && !unnamed) return listOfNotNull(byCreator)
            val byMutator = member.firstNotNullOfOrNull { definition ->
                attempt { definition.nonConstructorMutator }?.let {
                    if (definition.name in own) UNDER_ITS_NAME else transformerOf(it)?.let(::inPlace)
                }
            }
            return listOfNotNull(byCreator, byMutator)
        }
    }

    private fun transformerOf(member: AnnotatedMember?): NameTransformer? =
        member?.let { writing.annotationIntrospector.findUnwrappingNameTransformer(writing.config, it) }

    /** The owner's place, by the names [transformer] gives the value's own properties. */
    private fun inPlace(transformer: NameTransformer?): String {
        val name = transformer?.transform("*") ?: "*"
        return if (name == "*") "in its owner's place" else "in its owner's place, each name as $name"
    }

    /** Whether the value given as the parameter [name] comes back in an instance of [type] the build makes. */
    private fun readsBack(type: JavaType, name: String, writer: BeanPropertyWriter): Boolean =
        StateSnapshotProbe.roundTripsGiven(type, name, writer::get) == true

    /** Whether an instance of [type] the build makes is read back at all. */
    private fun readsBack(type: JavaType): Boolean =
        StateSnapshotProbe.instantiate(type)?.let { StateSnapshotProbe.snapshotOf(type, it) } != null

    companion object {
        private const val UNDER_ITS_NAME = "under its name"
        private const val NOWHERE = "nowhere"

        /** The failure of the members [apart]: each place, why, and the ways out. */
        fun problem(apart: List<String>): String =
            "Members marked @JsonUnwrapped that Wow's JSON writes in one place and reads in another: " +
                "${apart.joinToString("; ")}. Such a value fails to read, or is not there, whatever schema is " +
                "declared. Have both sides agree, by where it is written, since that is where stored ones are. Under " +
                "its name: leave the mark off, or, with nothing stored yet, mark the field or the getter as well as " +
                "the constructor's parameter (@JsonUnwrapped with no use-site target, or @field:) and give a " +
                "serializer of its own its unwrapping form (unwrappingSerializer); text, a number, a list or a map " +
                "is never unwrapped. In its owner's place: mark what reads it the same way, prefix and suffix too, " +
                "and give a deserializer of its own its unwrapping form (unwrappingDeserializer), or give the class " +
                "that holds it a reader of its own; instead of an Optional, hold what it refers to. Nowhere: take " +
                "the names it reads as parameters of their own."
    }
}
