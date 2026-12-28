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

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.api.query.annotation.Sensitive
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.CreatorProperty
import tools.jackson.databind.deser.SettableBeanProperty
import tools.jackson.databind.deser.impl.MethodProperty
import tools.jackson.databind.deser.impl.SetterlessProperty
import tools.jackson.databind.introspect.AnnotatedField
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeDeserializer
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.std.StdConvertingSerializer
import java.lang.reflect.InaccessibleObjectException
import java.lang.reflect.Member
import java.lang.reflect.Method
import kotlin.reflect.KMutableProperty
import kotlin.reflect.full.IllegalCallableAccessException
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaSetter
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/*
 * How a property's own annotations and the mapper's configuration make Jackson write or read the property's value at
 * its position: whole, by a serializer or deserializer of the property's own, or as its declared type. The walk
 * ([WrittenModelWalk]) and [GrowingTypes] ask the same, so that the walk goes on to no type [GrowingTypes] leaves out.
 */

/**
 * Whether [writing]'s writer writes the value of the property [accessor] reads by a serializer or converter of the
 * property's own, or a container's element or a reference's content by the property's `contentUsing` or content
 * converter, building none of it (#8096 item 6).
 */
internal fun isWrittenWhole(writing: SerializationContext, accessor: AnnotatedMember?): Boolean = accessor != null &&
    attempt {
        val introspector = writing.annotationIntrospector
        val config = writing.config
        introspector.findSerializer(config, accessor)
            ?: introspector.findSerializationConverter(config, accessor)
            ?: (
                introspector.findContentSerializer(config, accessor)
                    ?: introspector.findSerializationContentConverter(config, accessor)
                )?.takeIf { accessor.type.isContainerType || accessor.type.isReferenceType }
    } != null

/**
 * Whether [reading]'s reader reads a value of [type] that the property [member] sets by a deserializer or converter of
 * the property's own, or a container's element or a reference's content by the property's `contentUsing` or content
 * converter.
 */
internal fun isReadWhole(reading: DeserializationContext, member: AnnotatedMember?, type: JavaType): Boolean =
    member != null && attempt {
        val introspector = reading.annotationIntrospector
        val config = reading.config
        introspector.findDeserializer(config, member)
            ?: introspector.findDeserializationConverter(config, member)
            ?: (
                introspector.findContentDeserializer(config, member)
                    ?: introspector.findDeserializationContentConverter(config, member)
                )?.takeIf { type.isContainerType || type.isReferenceType }
    } != null

/**
 * The type the converter that the property [member] names, for its value or its elements, reads before it converts;
 * null where a deserializer of the property's own reads it, or nothing of its own does.
 */
internal fun convertedFrom(reading: DeserializationContext, member: AnnotatedMember?): JavaType? = member?.let {
    attempt {
        val introspector = reading.annotationIntrospector
        val config = reading.config
        val own = introspector.findDeserializer(config, member)
            ?: introspector.findContentDeserializer(config, member)
        val converter = introspector.findDeserializationConverter(config, member)
            ?: introspector.findDeserializationContentConverter(config, member)
        converter?.takeIf { own == null }
            ?.let { reading.converterInstance(member, it).getInputType(reading.typeFactory) }
    }
}

/**
 * Whether [writing]'s writer writes the content of a container [property] writes as its declared type, as Jackson
 * decides there: where the property's writer has a serialization type (`PropertyBuilder`: the property's or its class's
 * `typing`, an `as`), each container in it with it; and under `USE_STATIC_TYPING`, which builds every container's
 * serializer static, unless the Jackson at hand lets the property's `typing = DYNAMIC` lift it
 * ([dynamicTypingLiftsStaticContent]). Not from the container's serializer: Jackson keeps one serializer of a container
 * type, static or not, built for the position it resolves first, and the walk's own lookups build one for a position
 * Jackson resolves only as it writes a value.
 */
internal fun isStaticContent(writing: SerializationContext, property: BeanProperty?): Boolean {
    if (property !is BeanPropertyWriter) return false
    val serialized = property.serializationType
    if (serialized != null && (serialized.useStaticType() || serialized.contentType?.useStaticType() == true)) {
        return true
    }
    if (!writing.isEnabled(MapperFeature.USE_STATIC_TYPING)) return false
    if (!dynamicTypingLiftsStaticContent) return true
    val introspector = writing.annotationIntrospector
    return attempt { introspector.findSerializationTyping(writing.config, property.member) } !=
        JsonSerialize.Typing.DYNAMIC
}

/**
 * Whether the Jackson at hand writes the content of a container whose property's `typing` is `DYNAMIC` as each value's
 * class under `USE_STATIC_TYPING`, which builds the container's serializer static: Jackson 3.2 does (each container's
 * `createContextual` asks `_hasDynamicTypingOverride`), 3.1 writes it as its declared type, and Wow's JSON runs on
 * both (Boot's Jackson, and the later one springdoc lifts an application to). Asked of Jackson once, by
 * [liftsStaticContent], not read from its version. It is the Jackson the walk's classes link against, which is the
 * given mappers' (a mapper of another Jackson's classes cannot be passed in), and the Manifest tools run on the
 * module's class path first: the Jackson the application writes with.
 */
private val dynamicTypingLiftsStaticContent: Boolean by lazy {
    liftsStaticContent(JsonMapper.builder().enable(MapperFeature.USE_STATIC_TYPING).build())
}

/**
 * Whether [mapper] writes [DynamicTypingProbe]'s card as its class, `number` and all. Where it writes anything else or
 * nothing, the content is taken as its declared type's, which claims less of what is written: the walk then finds the
 * class's own properties written nowhere, and the check refuses more, never less.
 */
internal fun liftsStaticContent(mapper: ObjectMapper): Boolean {
    val written = attempt { mapper.writeValueAsString(DynamicTypingProbe(listOf(DynamicTypingProbe.Card("h", "n")))) }
    return written == """{"held":[{"holder":"h","number":"n"}]}"""
}

/** [liftsStaticContent]'s value: a list of an interface its property types `DYNAMIC`, holding a class with more. */
internal class DynamicTypingProbe(@get:JsonSerialize(typing = JsonSerialize.Typing.DYNAMIC) val held: List<Held>) {
    interface Held {
        val holder: String
    }

    class Card(override val holder: String, val number: String) : Held
}

/**
 * The serializer [writing] uses for a reference's content when [property] declares `contentUsing` or
 * `contentConverter`, as `ReferenceTypeSerializer.createContextual` resolves it (#8096 item 6); null otherwise.
 */
internal fun referenceContentSerializer(writing: SerializationContext, property: BeanProperty?): ValueSerializer<*>? {
    val member = property?.member ?: return null
    val introspector = writing.annotationIntrospector
    val config = writing.config
    attempt { introspector.findContentSerializer(config, member) }?.let { serDef ->
        return attempt {
            writing.handleSecondaryContextualization(writing.serializerInstance(member, serDef), property)
        }
    }
    val convDef = attempt { introspector.findSerializationContentConverter(config, member) } ?: return null
    return attempt {
        val converter = writing.converterInstance(member, convDef)
        val outputType = converter.getOutputType(writing.typeFactory)
        val delegate = if (outputType.isJavaLangObject) null else writing.findValueSerializer(outputType)
        StdConvertingSerializer(converter, outputType, delegate, property)
    }
}

/**
 * Whether [writing]'s static typing for a reference holding non-final [content] at [property] depends on which holder
 * Jackson serialized first (#8096 item 7): Jackson caches one `ReferenceTypeSerializer` per reference type, and
 * `ReferenceTypeSerializer._useStatic` reads `referred.useStaticType()` before the property's own `typing`, ignoring
 * class-level `@JsonSerialize(typing = STATIC)` once a plain holder cached the serializer first.
 */
internal fun isOrderDependentReferenceTyping(
    writing: SerializationContext,
    content: JavaType,
    referred: JavaType,
    property: BeanProperty?,
): Boolean {
    if (content.isFinal || content.isJavaLangObject) return false
    val introspector = writing.annotationIntrospector
    val propertyTyping = property?.member?.let { attempt { introspector.findSerializationTyping(writing.config, it) } }
    val guaranteedStatic = propertyTyping == JsonSerialize.Typing.STATIC ||
        propertyTyping != JsonSerialize.Typing.DYNAMIC && writing.isEnabled(MapperFeature.USE_STATIC_TYPING)
    if (guaranteedStatic) return false
    val classStatic = (property as? BeanPropertyWriter)?.serializationType?.let {
        it.useStaticType() || it.referencedType?.useStaticType() == true
    } == true
    return classStatic || referred.useStaticType()
}

/**
 * Whether [writing]'s writer writes the content of a reference [property] writes as its declared type, as
 * `ReferenceTypeSerializer._useStatic` decides: where the type its serializer was built for, [referred], is static (an
 * `as`, a `typing`, as the writer resolved the reference's type first), where the property's own `typing` says so, else
 * under the mapper's `USE_STATIC_TYPING`.
 */
internal fun isStaticReference(writing: SerializationContext, referred: JavaType, property: BeanProperty?): Boolean {
    val introspector = writing.annotationIntrospector
    val typing = property?.member?.let { attempt { introspector.findSerializationTyping(writing.config, it) } }
    return referred.useStaticType() || typing == JsonSerialize.Typing.STATIC ||
        typing != JsonSerialize.Typing.DYNAMIC && writing.isEnabled(MapperFeature.USE_STATIC_TYPING)
}

internal fun readKindOf(settable: SettableBeanProperty, builder: Boolean): Node.Read = when (settable) {
    is CreatorProperty -> Node.Read.CREATOR
    else -> if (builder) {
        Node.Read.BUILDER
    } else {
        when (settable) {
            // Jackson 3 sets a field and a setter by one class of property: the member tells them apart.
            is MethodProperty -> if (settable.member is AnnotatedField) Node.Read.FIELD else Node.Read.SETTER
            is SetterlessProperty -> Node.Read.SETTERLESS
            else -> Node.Read.OTHER
        }
    }
}

/**
 * Whether [settable] is the setter Kotlin compiles for a property that Jackson also reads, and Wow's JSON writes, under
 * the property's own name, one of [paired] (#9175): a value class's, whose setter's name is mangled (`setDept-VgHz1P4`),
 * and a Boolean `isOpen`, whose setter is `setOpen`. Jackson holds such a setter as a property of its own, under the
 * name it takes from the setter (`dept-VgHz1P4`, `open`), which no JSON holds: the value is read through the property's
 * name, so the setter reads nothing the writer leaves out.
 */
internal fun isKotlinSetterOf(settable: SettableBeanProperty, paired: Set<String>): Boolean {
    val setter = (settable.member as? AnnotatedMethod)?.annotated ?: return false
    if (!setter.declaringClass.isAnnotationPresent(Metadata::class.java)) return false
    val property = attempt {
        setter.declaringClass.kotlin.memberProperties.firstOrNull { (it as? KMutableProperty<*>)?.javaSetter == setter }
    } ?: return false
    return property.name in paired
}

/**
 * Whether [settable] is a creator's parameter of a Kotlin `var` whose setter is one of [pairedSetters]: Jackson reads
 * and writes the property again under its setter's name (`region$module` for an `internal var`, a `@JvmName` one), and
 * sets the value through it once the constructor has run, so the parameter reads nothing the writer leaves out.
 */
internal fun isCreatorOfPairedSetter(settable: SettableBeanProperty, pairedSetters: Set<Method>): Boolean {
    if (settable !is CreatorProperty || pairedSetters.isEmpty()) return false
    val parameter = settable.member as? AnnotatedParameter ?: return false
    val name = KotlinCreators.parameterOf(parameter)?.name ?: return false
    val property = attempt {
        parameter.owner.declaringClass.kotlin.memberProperties.firstOrNull { it.name == name }
    } as? KMutableProperty<*> ?: return false
    return property.javaSetter in pairedSetters
}

internal fun readKindOf(definition: BeanPropertyDefinition): Node.Read? = when {
    definition.hasConstructorParameter() -> Node.Read.CREATOR
    definition.hasSetter() -> Node.Read.SETTER
    definition.hasField() -> Node.Read.FIELD
    else -> null
}

// Each accessor asked alone: Jackson refuses to choose among conflicting setters it never needs to write.
internal fun membersOf(definition: BeanPropertyDefinition): List<AnnotatedMember> =
    listOfNotNull(attempt { definition.field }, attempt { definition.getter }, attempt { definition.setter }) +
        definition.constructorParameters.asSequence().toList()

/** The member the reader sets the property [internalName] of those Jackson [reads] by; null where it reads none. */
internal fun mutatorOf(internalName: String, reads: List<BeanPropertyDefinition>): AnnotatedMember? =
    attempt { reads.firstOrNull { it.internalName == internalName }?.mutator }

/**
 * Whether the value [member] holds, the property [internalName] of those Jackson [reads], unwrapped, may be null, by
 * the rule of any other property (`Requiredness.takesNull`): a Kotlin property's by its type; a Java member's by the
 * parameter of the Kotlin creator that takes it, else always: a primitive, which never is, Jackson does not unwrap. As
 * the class that declares the member says it, whose type parameter is taken as never null: what is given to that one,
 * [Node.Unwrapping.mayHoldNull] says.
 */
internal fun mayBeNull(
    member: AnnotatedMember?,
    internalName: String,
    reads: List<BeanPropertyDefinition>,
): Boolean {
    val members = listOfNotNull(member) + reads.filter { it.internalName == internalName }.flatMap(::membersOf)
    val declared = members.firstNotNullOfOrNull { KotlinMembers.propertyOf(it.member)?.returnType }
        ?: members.filterIsInstance<AnnotatedParameter>()
            .filter { it.declaringClass.isAnnotationPresent(Metadata::class.java) }
            .firstNotNullOfOrNull(KotlinCreators::parameterOf)?.type
    return declared == null || KotlinMembers.takesNull(declared)
}

/**
 * Whether a property Jackson makes of a member, known by its internal [names] or owning one of its [accessors], is
 * marked `@JsonProperty(access = READ_ONLY)` on any of its field, getter, setter or creator's parameter: written and
 * never read back, as the reader of [writes] and [reads] takes the mark.
 */
internal fun isReadOnlyMarked(
    reading: DeserializationContext,
    writes: BeanDescription,
    reads: BeanDescription,
    names: Set<String>,
    accessors: List<Member>,
): Boolean {
    val introspector = reading.annotationIntrospector
    val definitions = (writes.findProperties() + reads.findProperties())
        .filter { it.internalName in names || membersOf(it).any { m -> m.member in accessors } }
    return (definitions.flatMap(::membersOf) + creatorParametersOf(reads, names)).any { annotated ->
        attempt { introspector.findPropertyAccess(reading.config, annotated) } == JsonProperty.Access.READ_ONLY
    }
}

/**
 * The parameters of the creator Jackson reads the class of [reads] by that go by one of [names]. One marked read-only is
 * in none of the class's property definitions: Jackson drops it from its property, the mark with it, and gives the
 * creator the parameter's default, or nothing, in place of what the JSON holds (#10026).
 */
private fun creatorParametersOf(reads: BeanDescription, names: Set<String>): List<AnnotatedParameter> {
    val creator = reads.potentialCreators.propertiesBased ?: return emptyList()
    return (0 until creator.paramCount()).map(creator::param).filterIndexed { index, _ ->
        creator.implicitNameSimple(index) in names || creator.explicitName(index)?.simpleName in names
    }
}

/** Whether the class of [reads] is read through a builder, which may set any member. */
internal fun isReadByBuilder(reading: DeserializationContext, reads: BeanDescription): Boolean =
    attempt { reading.annotationIntrospector.findPOJOBuilder(reading.config, reads.classInfo) } != null

/**
 * Whether [anyGetter], the name the writer gives a class's any-getter, is that of a member [named] with the internal
 * [names] of the properties Jackson makes of it: its own name, one of those, or its getter's.
 */
internal fun isAnyGetterOf(anyGetter: String, named: String, names: Set<String>): Boolean =
    anyGetter == named || anyGetter in names || anyGetter == "get${named.replaceFirstChar(Char::uppercase)}"

/** Whether `@Sensitive` stands on [member], on an annotation class it carries, or on its value's class [type]. */
internal fun isSensitive(member: AnnotatedMember?, type: JavaType): Boolean {
    val annotations = member?.annotations()?.toList().orEmpty()
    return annotations.any { it is Sensitive || it.annotationClass.java.isAnnotationPresent(Sensitive::class.java) } ||
        isSensitiveClass(type.rawClass)
}

/** Whether [rawClass] carries `@Sensitive`, directly or through a meta-annotation. */
internal fun isSensitiveClass(rawClass: Class<*>): Boolean =
    rawClass.isAnnotationPresent(Sensitive::class.java) ||
        rawClass.annotations.any { it.annotationClass.java.isAnnotationPresent(Sensitive::class.java) }

/**
 * [block]'s answer, or null where Jackson or reflection refuses what it asks. Unexpected failures propagate so the
 * build surfaces them rather than quietly treating them as a refusal.
 */
// Jackson's stack ending as it builds is caught where it builds (WrittenLookups.built), and nowhere else.
internal fun <T> attempt(block: () -> T): T? = try {
    block()
} catch (_: JacksonException) {
    null
} catch (_: ReflectiveOperationException) {
    null
} catch (_: InaccessibleObjectException) {
    null
} catch (_: IllegalCallableAccessException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: UnsupportedOperationException) {
    null
} catch (_: SecurityException) {
    null
} catch (_: UninitializedPropertyAccessException) {
    null
}

/** Whether the deserializer [named] by an annotation reads a value with a type id itself, not by its subtype's own. */
internal fun takesTypeId(named: Any?): Boolean {
    val reader = named as? Class<*> ?: named?.javaClass ?: return false
    val owner = attempt {
        reader.getMethod(
            "deserializeWithType",
            JsonParser::class.java,
            DeserializationContext::class.java,
            TypeDeserializer::class.java,
        ).declaringClass
    }
    return owner != null && !owner.name.startsWith("tools.jackson.")
}

/**
 * Whether [node], a value of the property [member], is read by its type id though the property names a deserializer:
 * Jackson asks that deserializer via `deserializeWithType`, which delegates back to the subtype's reader unless the
 * deserializer overrides `deserializeWithType`.
 */
internal fun isReadByTypeId(
    reading: DeserializationContext,
    member: AnnotatedMember?,
    node: Node,
): Boolean = member != null && attempt {
    val introspector = reading.annotationIntrospector
    val own = introspector.findDeserializer(reading.config, member)
    val content = introspector.findContentDeserializer(reading.config, member)
    val held = when (node) {
        is Node.Array -> node.element
        is Node.Map -> node.value
        is Node.Reference -> node.content
        else -> null
    }
    when {
        own != null -> (node as? Node.Union)?.typeId != null && !takesTypeId(own)
        content != null -> (held as? Node.Union)?.typeId != null && !takesTypeId(content)
        else -> false
    }
} == true
