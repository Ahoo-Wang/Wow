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

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.wow.manifest.ContractShapes.Shape
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.deser.SettableBeanProperty
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.util.NameTransformer
import kotlin.reflect.KType
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/** The part of a [walk] that is at a property of an object: one the writer writes, or one the reader alone sets. */
internal class WrittenPropertyWalk(private val scope: WalkScope, private val walk: WrittenModelWalk) {
    private val reading = scope.reading
    private val config = scope.config
    private val introspector = scope.introspector
    private val lookups = scope.lookups

    /** The property of [owner] that [written] writes, which the reader sets by [settable], null for one it does not. */
    fun writtenOf(written: BeanPropertyWriter, settable: SettableBeanProperty?, owner: WalkedOwner): Node.Property {
        val member = written.member
        val reads = owner.reads
        val definition = WrittenModelWalkHelpers.definitionOf(written, owner.writes)
        val internalName = definition?.internalName ?: written.name
        val members = membersNamed(internalName, owner)
        val kotlin = owner.kotlin.typeOf(listOfNotNull(member) + members)
        val unwrapping = written.takeIf { it.isUnwrapping }?.getAnnotation(JsonUnwrapped::class.java)
            ?.let { unwrappingOf(it, mayBeNull(member, internalName, reads), kotlin) }
        val names = unwrapping?.let(::namesIn)
        val own = serializerOf(written, names)
        val plain = lookups.plainOf(written.type)
        // The property's own `@JsonInclude` over its class's, which Jackson merged as it built the writer.
        val inclusion = attempt { written.findPropertyInclusion(config, written.type.rawClass) }
        val suppressed = WrittenModelWalkHelpers.suppressedFrom(inclusion?.valueInclusion)
        val contentSuppressed = WrittenModelWalkHelpers.suppressedFrom(inclusion?.contentInclusion)
        // An unwrapped value's reader is no settable property: the owner's description says how it is read.
        val read = settable?.let { readKindOf(it, owner.builder) }
            ?: if (unwrapping != null) reads.firstOrNull { it.internalName == internalName }?.let(::readKindOf) else null
        val mutator = settable?.member ?: mutatorOf(internalName, reads)
        val node = writtenPropertyNode(written, settable, owner, names, own, kotlin)
        return Node.Property(
            name = written.name,
            internalName = internalName,
            declaring = member?.declaringClass,
            reading = settable?.member?.declaringClass,
            node = node,
            readByTypeId = isReadByTypeId(reading, mutator, node),
            written = true,
            read = read,
            required = settable?.isRequired == true,
            suppressed = suppressed,
            unwrapped = unwrapping,
            // Its own where the value's type has none Jackson can build.
            ownSerializer = own?.takeIf { unwrapping == null && it.javaClass != plain?.javaClass }
                ?.javaClass?.name,
            sensitive = isSensitive(member, written.type),
            writeOnlyMark = writeOnlyMarked(internalName, owner),
            shapes = shapesOf(written, definition, internalName, inclusion, read),
            unreadableValue = hasAbstractDeserializer(settable),
            nullHandling = nullHandlingOf(settable),
            contentSuppressed = contentSuppressed,
            contentNullHandling = contentNullHandlingOf(settable),
            readWhole = isReadWhole(reading, mutator, written.type),
            convertedFrom = convertedFrom(reading, mutator),
            owner = owner.type.rawClass,
            accessor = member,
            members = members,
            aliases = aliasesOf(settable, owner),
            format = formatOf(written, config),
            parameter = parameterOf(settable),
            refusesNullContent = refusesNullContent(settable),
            customFilters = customFiltersOf(inclusion),
        )
    }

    /** The shapes the state of [written] shows, the writer of [definition], with the property's merged [inclusion]. */
    private fun shapesOf(
        written: BeanPropertyWriter,
        definition: BeanPropertyDefinition?,
        internalName: String,
        inclusion: JsonInclude.Value?,
        read: Node.Read?,
    ): Set<Shape> = WrittenModelWalkHelpers.writtenShapesOf(
        config,
        introspector,
        written,
        definition,
        internalName,
        WrittenModelWalkHelpers.suppressedFrom(inclusion?.valueInclusion),
        WrittenModelWalkHelpers.suppressedFrom(inclusion?.contentInclusion),
        read,
    )

    /**
     * An unwrapping by [mark] of a value whose class says that it [takesNull] and that its object holds as [kotlin]: a
     * type parameter as the argument given to it (#10549).
     */
    private fun unwrappingOf(mark: JsonUnwrapped, takesNull: Boolean, kotlin: KType?): Node.Unwrapping =
        Node.Unwrapping(
            mark.prefix,
            mark.suffix,
            takesNull,
            mayHoldNull = takesNull || kotlin != null && KotlinMembers.takesNull(kotlin),
        )

    /** The names the properties of a value unwrapped so take, in the place of the object the walk is in. */
    private fun namesIn(unwrapping: Node.Unwrapping): NameTransformer = NameTransformer.chainedTransformer(
        scope.unwrapping,
        NameTransformer.simpleTransformer(unwrapping.prefix, unwrapping.suffix),
    )

    /**
     * The serializer [written] writes its value by, one with [names] where it unwraps it. An unwrapped value's is the one
     * written in the owner's place, as the writer unwraps it at runtime where it has none yet; a final type's keeps only
     * its own prefix and suffix, which Jackson gave it first.
     */
    private fun serializerOf(written: BeanPropertyWriter, names: NameTransformer?): ValueSerializer<*>? =
        written.serializer ?: lookups.found(written.type, written)?.let { found ->
            if (names == null) found else attempt { found.unwrappingSerializer(names) }
        }

    private fun writtenPropertyNode(
        written: BeanPropertyWriter,
        settable: SettableBeanProperty?,
        owner: WalkedOwner,
        names: NameTransformer?,
        own: ValueSerializer<*>?,
        kotlin: KType?,
    ): Node {
        if (names != null && written.type.rawClass in scope.unwrappedClasses) {
            // Jackson builds another unwrapping serializer at each level: a walk of it would never end.
            return Node.Unknown(written.type, "", "a value that unwraps a value of its own class")
        }
        // A serializer the writer resolved for a type not final is the declared type's (static typing).
        val readDef = owner.reads.firstOrNull { it.name == (settable?.name ?: written.name) }
        val readMembers = readDef?.let(::membersOf).orEmpty()
        val checkMapKey = settable != null || (owner.unreadable && readDef?.let(::readKindOf) != null)
        return scope.unwrappedIn(names, written.type.rawClass) {
            walk.nodeOf(
                written.type,
                written.typeSerializer,
                written,
                own,
                static = written.serializer != null,
                readProperty = settable,
                readMembers = readMembers,
                checkMapKey = checkMapKey,
                kotlin = kotlin,
            )
        }
    }

    /**
     * A property of [owner] only read, by [settable]: its reader's name, member and type. What it is not written for is
     * what the mapper that sends a command has it, the only one that writes a write-only property (#8862); never, where
     * that one does not write it either. [setAgain] is the property's own.
     */
    fun readOf(settable: SettableBeanProperty, owner: WalkedOwner, setAgain: Boolean): Node.Property {
        val member = settable.member
        val definition = owner.reads.firstOrNull { it.name == settable.name }
        val internalName = definition?.internalName ?: settable.name
        // As DeclaredSchemas.keyOf keys it: by what holds it, not by the parameter a subclass's creator passes on.
        val holding = definition?.let { it.field ?: it.setter } ?: member
        val shapes = buildSet {
            add(Shape.ACCESS)
            if (internalName != settable.name) add(Shape.RENAME)
            // By the member's mark, as for a written property: a back reference has no managed reference's name.
            if (member != null && WrittenModelWalkHelpers.isManagedReference(config, introspector, member)) {
                add(Shape.MANAGED_REFERENCE)
            }
        }
        val inclusion = owner.sent[settable.name]
        val members = membersNamed(internalName, owner)
        val kotlin = owner.kotlin.typeOf(listOfNotNull(member) + members)
        return Node.Property(
            name = settable.name,
            internalName = internalName,
            declaring = holding?.declaringClass,
            reading = member?.declaringClass,
            node = readNodeOf(settable, owner, kotlin),
            written = false,
            read = readKindOf(settable, owner.builder),
            required = settable.isRequired,
            suppressed = WrittenModelWalkHelpers.suppressedFrom(inclusion?.valueInclusion),
            // Read in its owner's place where its reader unwraps it, though no writer writes it there.
            unwrapped = member?.getAnnotation(JsonUnwrapped::class.java)?.takeIf { it.enabled }
                ?.let { unwrappingOf(it, mayBeNull(member, internalName, owner.reads), kotlin) },
            ownSerializer = null,
            sensitive = isSensitive(member, settable.type),
            writeOnlyMark = writeOnlyMarked(internalName, owner),
            shapes = shapes,
            setAgain = setAgain,
            unreadableValue = hasAbstractDeserializer(settable),
            nullHandling = nullHandlingOf(settable),
            contentSuppressed = WrittenModelWalkHelpers.suppressedFrom(inclusion?.contentInclusion),
            contentNullHandling = contentNullHandlingOf(settable),
            backReference = member != null && WrittenModelWalkHelpers.isBackReference(config, introspector, member),
            owner = owner.type.rawClass,
            members = members,
            aliases = aliasesOf(settable, owner),
            format = formatOf(settable, reading.config),
            parameter = parameterOf(settable),
            refusesNullContent = refusesNullContent(settable),
            customFilters = customFiltersOf(inclusion),
        )
    }

    /** The filters [inclusion], a property's merged one, leaves values out by; none where it names no such one. */
    private fun customFiltersOf(inclusion: JsonInclude.Value?): Node.CustomFilters {
        if (inclusion == null) return Node.CustomFilters.NONE
        fun filter(include: JsonInclude.Include?, type: Class<*>?): Node.CustomFilter? =
            if (include == JsonInclude.Include.CUSTOM) Node.CustomFilter(type) else null
        return Node.CustomFilters(
            filter(inclusion.valueInclusion, inclusion.valueFilter),
            filter(inclusion.contentInclusion, inclusion.contentFilter),
        )
    }

    private fun readNodeOf(settable: SettableBeanProperty, owner: WalkedOwner, kotlin: KType?): Node {
        if (isReadWhole(reading, settable.member, settable.type)) {
            return Node.Declared(settable.type, "a deserializer of its property's own")
        }
        val readMembers = owner.reads.firstOrNull { it.name == settable.name }?.let(::membersOf)
            ?: listOfNotNull(settable.member)
        fun nodeOf(type: JavaType, typed: TypeSerializer?): Node = scope.unwrappedIn(null, type.rawClass) {
            walk.nodeOf(
                type,
                typed,
                settable,
                null,
                readProperty = settable,
                readMembers = readMembers,
                kotlin = kotlin,
            )
        }
        fun typedFor(type: JavaType): TypeSerializer? =
            if (type.isContainerType || type.isReferenceType) null else scope.typeSerializerOf(type, settable)
        val heldValues = scope.heldValues
        val unboxed = heldValues.unboxedType(settable) ?: return nodeOf(settable.type, typedFor(settable.type))
        val typed = typedFor(unboxed)
        val nullable = KotlinArguments.nullableIn(KotlinArguments.seenAs(unboxed, kotlin))
        val place = HeldValues.Place(
            unboxed,
            settable.member,
            settable.member,
            typed != null,
            checkMapKey = true,
            nullable,
        )
        val ref = heldValues.refAt(place) { nodeOf(unboxed, typed) }
        return Node.Declared(settable.type, "an unboxed value class parameter", held = unboxed, ref = ref)
    }

    private fun writeOnlyMarked(internalName: String, owner: WalkedOwner): Boolean =
        WrittenModelWalkHelpers.writeOnlyMarked(config, introspector, internalName, owner.writes, owner.reads)

    /** Every member Jackson holds for the property [internalName] of [owner], to write it or to read it, each once. */
    private fun membersNamed(internalName: String, owner: WalkedOwner): List<AnnotatedMember> =
        (owner.writes + owner.reads).filter { it.internalName == internalName }.flatMap(::membersOf).distinct()

    /** The other names (`@JsonAlias`) of the property of [owner] that [settable] sets; none for one not read. */
    private fun aliasesOf(settable: SettableBeanProperty?, owner: WalkedOwner): Set<String> {
        val definition = settable?.let { read -> owner.reads.firstOrNull { it.name == read.name } } ?: return emptySet()
        return definition.findAliases().mapTo(LinkedHashSet()) { it.simpleName } - definition.name
    }

    /** The format [property]'s mark gives its value, over the one its mapper has for the value's class; null for neither. */
    private fun formatOf(property: BeanProperty, config: MapperConfig<*>): JsonFormat.Value? =
        attempt { property.findPropertyFormat(config, property.type.rawClass) }
            ?.takeIf { it.shape != JsonFormat.Shape.ANY || it.hasPattern() }

    /** The creator's parameter [settable] is; null for a property set after the value is created, or not read. */
    private fun parameterOf(settable: SettableBeanProperty?): Node.CreatorParameter? = settable?.let { read ->
        (read.member as? AnnotatedParameter)?.let { Node.CreatorParameter(it, read.isRequired) }
    }
}
