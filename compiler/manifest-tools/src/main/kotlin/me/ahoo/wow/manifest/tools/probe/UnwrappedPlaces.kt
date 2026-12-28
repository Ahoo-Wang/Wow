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

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.manifest.tools.model.WrittenLookups
import me.ahoo.wow.manifest.tools.model.WrittenModelWalkHelpers
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.isReadWhole
import me.ahoo.wow.manifest.tools.model.membersOf
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.JavaType
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer
import tools.jackson.databind.deser.impl.UnwrappedPropertyHandler
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.util.NameTransformer
import java.lang.reflect.Modifier
import kotlin.reflect.full.primaryConstructor

/**
 * Where Wow's JSON writes a member marked `@JsonUnwrapped` and where [reader] reads it (#10530): under the member's
 * name, or in its owner's place, by the names of its own properties. A mark does not say it. Jackson takes a
 * constructor parameter's for the reader alone, unwraps only what is written and read as an object of its properties
 * (not text, a list or a map, nor what a serializer or a deserializer without an unwrapping form handles), and gives a
 * marked constructor parameter of any other kind nothing at all. So both sides are asked as Jackson built them.
 *
 * A [command] has two writers. Its schema describes it as Wow's JSON writes it, and so does a client that goes by the
 * schema. Wow's own Kotlin client and a node that sends it on write it from its object ([CommandBodyJson]), with its
 * write-only values, and under its name what a deserializer or a converter named on the property reads. Both have to
 * be read.
 *
 * A value written in one place and read in another is lost ([apart]), whatever schema is declared: it fails to read, or
 * is not there. One member may be read twice, by the constructor and by its field or setter after it. Where one of the
 * two reads what is written, the build makes an instance, and the member is let through only when its value is seen to
 * come back and its class keeps nothing its constructor made of it.
 *
 * One is made for a run of the Manifest tools and dropped at its end: its mapper holds the classes it is asked of.
 */
internal class UnwrappedPlaces(val reader: JsonMapper, private val command: Boolean) {
    private val writer = if (command) commandWriter() else StateJson.mapper
    private val writing = writer._serializationContext()
    private val reading = reader._deserializationContext()
    private val lookups = WrittenLookups(writer, reader, writing, reading)

    /**
     * The marked members of [type] that do not read back, by name, each with where it is written and read. [placed]
     * are the names its other unwrapped members write in its place.
     */
    fun apart(type: JavaType, placed: () -> Set<String>): Map<String, String> {
        // With no type id's wrapper, which a root's deserializer has.
        val deserializer = lookups.readerOf(type, null) as? BeanDeserializerBase ?: return emptyMap()
        val serializer = lookups.plainOf(type) as? BeanSerializerBase ?: return emptyMap()
        val writes = propertiesOf { writing.introspectBeanDescription(type) }
        val reads = propertiesOf { descriptionOf(type, deserializer) }
        val marked = (writes + reads).filter { definition -> membersOf(definition).any { transformerOf(it) != null } }
            .mapTo(LinkedHashSet()) { it.internalName }
        if (marked.isEmpty()) return emptyMap()
        val writers = serializer.properties().asSequence().filterIsInstance<BeanPropertyWriter>()
            .associateBy { WrittenModelWalkHelpers.definitionOf(it, writes)?.internalName }
        val places = Reads(deserializer, reads)
        return marked.map { name ->
            // Jackson makes a property of its own of a parameter that carries the mark itself, beside the member's.
            val read = reads.filter { it.internalName == name }
            Member(name, writers[name], writtenOf(writers[name]), places.placesOf(read), read)
        }.filter { isLost(type, it, places) { placed() - places.own } }.associate { it.name to it.where }
    }

    /** What [deserializer] reads a value of [type] by: a builder's marks are those of its own methods. */
    private fun descriptionOf(type: JavaType, deserializer: BeanDeserializerBase): BeanDescription =
        if (deserializer is BuilderBasedDeserializer) {
            val built = reading.introspectBeanDescription(type)
            reading.introspectBeanDescriptionForBuilder(deserializer.valueType, built)
        } else {
            reading.introspectBeanDescription(deserializer.valueType)
        }

    private fun propertiesOf(description: () -> BeanDescription): List<BeanPropertyDefinition> =
        attempt { description().findProperties() }.orEmpty()

    /** A marked member: its [writer], the places its value is [written] and [read] in, and what it is read by. */
    private class Member(
        val name: String,
        val writer: BeanPropertyWriter?,
        val written: List<String>,
        val read: List<String>,
        val definitions: List<BeanPropertyDefinition>,
    ) {
        val where: String
            get() = "written ${written.joinToString(" and, by a node that sends it on, ")}, read $whereRead"

        private val whereRead: String get() = when {
            read.first() != read.last() -> "${read.first()} by the constructor and ${read.last()} after it"
            // Only a reference is told of then: an empty one is written as nothing.
            read == written -> "there as a value where it is empty"
            else -> read.first()
        }
    }

    private fun isLost(type: JavaType, member: Member, places: Reads, placed: () -> Set<String>): Boolean = when {
        // Nothing reads it back.
        member.read.isEmpty() -> false
        BY_NO_MEMBER in member.written -> !isGivenBy(placed, member)
        // Jackson writes no value in its owner's place beside a type id, and says so.
        member.writer?.typeSerializer != null && UNDER_ITS_NAME !in member.written -> false
        member.written.any { it !in member.read } -> true
        member.writer?.type?.isReferenceType == true && UNDER_ITS_NAME !in member.written -> true
        else -> member.read.any { it !in member.written } && !comesBack(type, member, places)
    }

    /** Whether other members write every name [member], which nothing writes itself, reads in its owner's place. */
    private fun isGivenBy(placed: () -> Set<String>, member: Member): Boolean {
        if (member.read.any { it == NOWHERE || it == UNDER_ITS_NAME }) return false
        val definition = member.definitions.first()
        val transformer = membersOf(definition).firstNotNullOfOrNull(::transformerOf) ?: return false
        val value = lookups.readerOf(definition.primaryType, null) as? BeanDeserializerBase ?: return false
        val names = (value.properties().asSequence() + value.creatorProperties().asSequence())
            .map { transformer.transform(it.name) }.toList()
        return placed().containsAll(names)
    }

    /**
     * Whether the value [member]'s constructor is not given, and its field or setter is after it, comes back in an
     * instance of [type] the build makes, and the class holds nothing beside what the reader sets: a field the
     * constructor computes would be computed of the value it was given.
     */
    private fun comesBack(type: JavaType, member: Member, places: Reads): Boolean {
        val held = member.writer ?: return false
        val holdsMore = generateSequence<Class<*>>(type.rawClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .any { !Modifier.isStatic(it.modifiers) && it.name !in places.set }
        if (holdsMore) return false
        return attempt {
            val instance = giving(type, member.name, held) ?: return@attempt false
            val text = if (command) {
                CommandBodyJson.text(instance)
            } else {
                writer.writerFor(type).writeValueAsString(instance)
            }
            StateSnapshotProbe.valuesEqual(held.get(reader.readerFor(type).readValue<Any>(text)), held.get(instance))
        } == true
    }

    /** An instance of [type] whose constructor is given another value of [name] than the build's own instance holds. */
    private fun giving(type: JavaType, name: String, held: BeanPropertyWriter): Any? {
        val parameter = type.rawClass.kotlin.primaryConstructor?.parameters?.firstOrNull { it.name == name }
            ?: return null
        val baseline = StateSnapshotProbe.instantiateKotlin(type, 0) ?: return null
        val current = held.get(baseline)
        val given = StateSnapshotProbe.distinctForKType(parameter.type, current, 0, type.bindings) ?: return null
        return StateSnapshotProbe.instantiateKotlin(type, 0, mapOf(name to given))
            ?.also { StateSnapshotProbe.initializeLateinitVars(it, type, 0) }
    }

    /** Where a member's value is written: as Jackson writes [property], and in a command as a node writes it on. */
    private fun writtenOf(property: BeanPropertyWriter?): List<String> {
        if (property == null) return listOf(BY_NO_MEMBER)
        val transformer = transformerOf(property.member)?.takeIf { property.isUnwrapping }
        // One the property names is used as it is, never asked for its unwrapping form.
        val serializer = property.serializer ?: transformer?.let { names ->
            attempt { writing.findPrimaryPropertySerializer(property.type, property).unwrappingSerializer(names) }
        }
        val unwraps = transformer != null && serializer?.isUnwrappingSerializer == true
        val place = if (unwraps) inPlace(transformer) else UNDER_ITS_NAME
        // A node writes whole, under its name, what the property's own deserializer or converter reads, unless the
        // property names a serializer too.
        val whole = command && isReadWhole(reading, property.member, property.type) &&
            writing.annotationIntrospector.findSerializer(writing.config, property.member) == null
        return if (whole) listOf(place, UNDER_ITS_NAME).distinct() else listOf(place)
    }

    /** Where a deserializer reads its marked members: what it unwraps is none of its [own] properties any more. */
    private inner class Reads(deserializer: BeanDeserializerBase, definitions: List<BeanPropertyDefinition>) {
        val own = deserializer.properties().asSequence().mapTo(HashSet()) { it.name }
        private val creators = deserializer.creatorProperties().asSequence()
            .filter { it.member is AnnotatedParameter }.associateBy { (it.member as AnnotatedParameter).index }

        /** The members it sets, unlike one that [definitions] holds since the class writes it and does not read it. */
        val set by lazy {
            definitions.filter { it.name in own || placesOf(listOf(it)).isNotEmpty() }
                .mapTo(HashSet()) { it.internalName }
        }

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

    companion object {
        /** Writes a command's write-only values too, as the node that sends it on does. */
        private fun commandWriter(): JsonMapper = WowJson.builder().addModule(
            object : SimpleModule("wow-unwrapped-places") {
                override fun setupModule(context: SetupContext) {
                    super.setupModule(context)
                    context.insertAnnotationIntrospector(WriteOnlyWritten)
                }
            },
        ).build()

        private object WriteOnlyWritten : NopAnnotationIntrospector() {
            override fun findPropertyAccess(config: MapperConfig<*>, ann: Annotated): JsonProperty.Access? =
                JsonProperty.Access.READ_WRITE
                    .takeIf { ann.getAnnotation(JsonProperty::class.java)?.access == JsonProperty.Access.WRITE_ONLY }
        }

        private const val UNDER_ITS_NAME = "under its name"
        private const val NOWHERE = "nowhere"
        private const val BY_NO_MEMBER = "by no member of its name"

        /** The failure of the members [apart]: each place, why, and the ways out. */
        fun problem(apart: List<String>): String =
            "Members marked @JsonUnwrapped that Wow's JSON writes in one place and reads in another: " +
                "${apart.joinToString("; ")}. Such a value fails to read, or is not there, whatever schema is " +
                "declared. Have both sides agree, by where it is written, since that is where stored ones are. Under " +
                "its name: leave the mark off; text, a number, a list or a map is never unwrapped. In its owner's " +
                "place: mark what reads it the same way, prefix and suffix too, and give a deserializer of its own " +
                "its unwrapping form (unwrappingDeserializer), or give the class that holds it a reader of its own; " +
                "instead of an Optional, hold what it refers to. In both, as a command's is whose property names a " +
                "deserializer or a converter: name that on the value's class. By no member of its name: have a " +
                "constructor take what the class writes, by the names it writes, or make a parameter that is no " +
                "property, or a private one, a property that is written (@JsonUnwrapped val); take WRITE_ONLY off a " +
                "state's or an event's; leave the mark off one that is ignored. To unwrap one that was written under " +
                "its name (the mark with no use-site target, or @field:, and no serializer on the property), or the " +
                "other way round, moves it in the JSON: an event already stored then needs a new @Revision with an " +
                "@Upgrade, a state a rebuild of its snapshots."
    }
}
