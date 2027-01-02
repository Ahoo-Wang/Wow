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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.ObjectIdGenerator
import com.fasterxml.jackson.annotation.ObjectIdResolver
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Misuse
import tools.jackson.core.JsonGenerator
import tools.jackson.core.io.SerializedString
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.JavaType
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.PropertyName
import tools.jackson.databind.PropertyNamingStrategy
import tools.jackson.databind.SerializationConfig
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.cfg.HandlerInstantiator
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.deser.ValueInstantiator
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsontype.TypeIdResolver
import tools.jackson.databind.jsontype.TypeResolverBuilder
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.AnyGetterWriter
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.BeanSerializerBuilder
import tools.jackson.databind.ser.ValueSerializerModifier
import tools.jackson.databind.ser.VirtualBeanPropertyWriter
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.ser.bean.UnwrappingBeanPropertyWriter
import tools.jackson.databind.ser.jdk.IterableSerializer
import tools.jackson.databind.ser.jdk.IteratorSerializer
import tools.jackson.databind.type.ArrayType
import tools.jackson.databind.type.CollectionLikeType
import tools.jackson.databind.type.CollectionType
import tools.jackson.databind.type.MapLikeType
import tools.jackson.databind.type.MapType
import tools.jackson.databind.util.Converter
import tools.jackson.databind.util.NameTransformer
import java.security.MessageDigest
import java.util.stream.BaseStream

/**
 * An aggregate's state as JSON, as Wow writes and reads it ([mapper], from [WowJson]'s configuration), and the
 * fingerprint of that JSON's shape ([fingerprint]): what a snapshot carries ([me.ahoo.wow.spi.snapshot.SnapshotRecord],
 * [me.ahoo.wow.spi.state.PublishedState]) and the Manifest records for a state, so a snapshot written under another shape
 * is replayed from the log instead of read back. The kernel's event codec and the Manifest's generator
 * both take them from here, so the two always agree.
 */
@InternalWowApi
object StateJson {
    private val PLATFORM_PACKAGES = listOf("java.", "javax.", "kotlin.")

    /**
     * The mapper of a state's JSON: [WowJson]'s, which reads a `val` with no setter into its field as 9.x's JSON did,
     * with the settings a state's round trip needs besides. A getter of its own (`val items: List<Item> get() =
     * lines`) is not read: a getter that computes an immutable collection of an event or a state reads back, and a
     * state that keeps a collection behind such a getter does not, so its snapshot is refused and its log replayed.
     *
     * It passes over a field a class does not know whatever the class says, so `@JsonIgnoreProperties(ignoreUnknown =
     * true)` changes nothing of what it reads. The mark is not taken, since Jackson would then tell no one of the field,
     * and the kernel has to know that an event held one. The fields an annotation names stay ignored.
     */
    val mapper: JsonMapper = WowJson.builder()
        .annotationIntrospector(
            object : JacksonAnnotationIntrospector() {
                override fun findPropertyIgnoralByName(
                    config: MapperConfig<*>,
                    annotated: Annotated,
                ): JsonIgnoreProperties.Value =
                    super.findPropertyIgnoralByName(config, annotated).withoutIgnoreUnknown()
            },
        )
        // Sets and maps read back in the order of the text, as Kotlin's keep theirs. Jackson would read a `Set` as a
        // HashSet (of enums, an EnumSet) and a `Map` keyed by an enum as an EnumMap, which write back in hash or
        // ordinal order: a state with such a set would not hold its own text, and a state read from a snapshot would
        // not write back as the snapshot holds it. A set's order is so kept; a map's is that of the store's text,
        // whose keys PostgreSQL's `jsonb` puts in an order of its own (#10418), so nothing may go by it.
        .addModule(
            SimpleModule("wow-ordered-collections")
                .addAbstractTypeMapping(Set::class.java, LinkedHashSet::class.java)
                .addAbstractTypeMapping(Map::class.java, LinkedHashMap::class.java),
        )
        .addModule(RejectCustomInclusion)
        .handlerInstantiator(RejectCustomInclusionInstantiator(null))
        .build()

    /**
     * Ensures [mapper] rejects `@JsonInclude(JsonInclude.Include.CUSTOM)` when serializing, failing fast without
     * constructing or invoking custom inclusion filters. Idempotent: returns [mapper] unchanged when already guarded.
     */
    fun guardCustomInclusion(mapper: JsonMapper): JsonMapper =
        if (mapper === this.mapper ||
            mapper.registeredModules().any { it.moduleName == RejectCustomInclusion.moduleName }
        ) {
            mapper
        } else {
            val existing = mapper.serializationConfig().handlerInstantiator
            val instantiator = if (existing is RejectCustomInclusionInstantiator) {
                existing
            } else {
                RejectCustomInclusionInstantiator(existing)
            }
            mapper.rebuild()
                .addModule(RejectCustomInclusion)
                .handlerInstantiator(instantiator)
                .build()
        }

    /**
     * Ensures [mapper] rejects both `@JsonInclude(JsonInclude.Include.CUSTOM)` and single-pass iterables/streams
     * (`Iterable`, `Sequence`, `Iterator`, `BaseStream`) when serializing domain values, failing fast before
     * constructing filters or draining iterators. Idempotent.
     */
    fun guardDomainWriting(mapper: JsonMapper): JsonMapper {
        val customGuarded = guardCustomInclusion(mapper)
        return if (customGuarded.registeredModules().any { it.moduleName == RejectSinglePass.moduleName }) {
            customGuarded
        } else {
            customGuarded.rebuild().addModule(RejectSinglePass).build()
        }
    }

    /** The [Misuse.State] thrown by [RejectCustomInclusion] inside [failure]'s cause chain, or null if none. */
    fun customInclusionFailure(failure: Throwable): Misuse.State? =
        guardFailure(failure)

    /** The [Misuse.State] thrown by [RejectCustomInclusion] (custom inclusion or single-pass) in [failure]'s chain. */
    fun guardFailure(failure: Throwable): Misuse.State? =
        generateSequence(failure) { it.cause }
            .take(MAX_CAUSE_DEPTH)
            .filterIsInstance<Misuse.State>()
            .firstOrNull {
                val message = it.message
                message != null && (CUSTOM_INCLUSION_MARKER in message || SINGLE_PASS_MARKER in message)
            }

    /** Unwraps a fail-fast container/single-pass serializer back to Jackson's original serializer for introspection. */
    fun unwrapGuardSerializer(serializer: ValueSerializer<*>): ValueSerializer<*> =
        if (serializer is GuardSerializer) serializer.delegate else serializer

    /**
     * Identifies the shape of [stateType]'s JSON as [mapper] serializes it: the first 64 bits of the SHA-256 hash, as
     * 16 hex characters, of a structural description ([shape]) built from what Jackson itself reports: its format
     * visitor, that is the serializers the mapper would use, after naming strategies, ignored properties and the Kotlin
     * module apply, and its subtypes and type ids:
     * - a bean is `{name:shape,...}` over its serialized properties, sorted by name, each property's declared type
     *   described in turn (type arguments resolved);
     * - an enum is `enum(A,B,...)` over its serialized constants, sorted;
     * - a primitive or a `java.*`, `javax.*` or `kotlin.*` type is its class name with its type arguments described,
     *   `java.util.List<{...}>`, a map's key as its declared type; a domain container written as a container is its
     *   class name with its key and element types described whatever its type arguments (one written otherwise by a
     *   serializer, converter, `@JsonValue` or POJO format is described like any other class); a domain reference
     *   class is what it refers to, and no level of its own; an array is its element's shape followed by `[]`;
     * - a type Jackson writes as a scalar (a custom serializer, `@JsonValue`) is its class name, as is a value class
     *   over a non-enum scalar where the JVM boxes it (`List<Code>`); a boxed value class over an enum is `enum(...)`;
     * - any other value class written as the value it holds ([ValueClasses]) is that value, wherever the JVM keeps its
     *   type (including when boxed in a container), and no level of its own: `List<Tender>` of
     *   `value class Tender(val payment: Payment)` is a list of payments; a value class that is itself a subtype of a
     *   type with a type id stands under its own type id where it is boxed;
     * - a type met again inside itself is a back-reference `^n`, `n` levels up, so recursive states terminate. An
     *   object, a container, an array and a polymorphic value are one level each;
     * - a value written with a type id, or that may be written as another class than its declared one, is
     *   `oneOf(<where>;<id>:shape,...)` over the concrete classes it may be written as, sorted by type id. `<where>` is
     *   how the type id is written: `PROPERTY <name>`, `EXTERNAL_PROPERTY <name>`, `EXISTING_PROPERTY <name>`,
     *   `WRAPPER_OBJECT` or `WRAPPER_ARRAY`; it is absent, as each `<id>:` is, where none is written. A `*` marks the
     *   `defaultImpl`. Without ids that tell them apart (none, or a resolver of the domain's own), the shapes
     *   themselves are sorted, equal ones kept. A `\` stands before a `\`, `,`, `:` or `;` in an id or a `<name>`, and
     *   before a `*` that begins one;
     * - a polymorphic value met again is `#n`, the `n`-th the description began, within itself or beside. Where no ids
     *   tell a value's classes apart, those begun within one class count neither in the next nor after the value.
     *
     * An object, an enum, a subtype or a value class that is what it holds is not named by its class, except where that
     * name is the type id in the JSON, and every list is sorted. So the description does not depend on the JVM run, the
     * order of declarations or of listed subtypes, or map ordering, and moving or renaming such a class keeps it, since
     * the state's JSON does not carry its name; a type written as a scalar or a domain container class is named by its
     * class, so renaming it changes the fingerprint. Adding, removing, renaming or retyping a serialized property, of
     * the state or of any type or subtype it holds, changes it, as does adding or removing an enum constant or a
     * subtype. `Int` and `Int?` differ, as the JVM's `int` and `java.lang.Integer` do; no other nullability, nor
     * required-ness, is part of it.
     *
     * Some of what a state holds is told only in part:
     * - a type whose subtypes nothing lists is its base type;
     * - a container type with subtypes of its own but no type id, a reference type with subtypes or a type id of its
     *   own, a property's type id on a platform type, and a property's type id on a container inside a container are
     *   described by their declared type, not as a union;
     * - a value its property writes by a serializer or converter of its own is its declared type, and so is a
     *   polymorphic value that a class writes for itself by a `@JsonValue` or a converter;
     * - the type ids of a resolver of the domain's own are left out, so one that changes is not seen.
     *
     * A state whose JSON changes there raises its `stateRevision`, as one whose evolution changes does: the fingerprint
     * is a safety net beside the revision, and starts no rebuild.
     *
     * It is computed from the classes, not from the Manifest's schemas, whose corrections would discard every snapshot,
     * and its algorithm is fixed for 10.x: another text for the same classes discards every snapshot of such a state.
     *
     * It is stored with every snapshot and published with every state, so it is short: that two shapes of one type
     * share their 64 bits by accident has a chance of 2⁻⁶⁴. A snapshot of an equal fingerprint whose state does not
     * write back as the same JSON is replayed from the log all the same.
     */
    fun fingerprint(stateType: Class<*>, mapper: JsonMapper = this.mapper): String =
        fingerprintOf(shape(stateType, mapper))

    /**
     * Identifies what a read masks of [stateType]'s JSON as [mapper] serializes it, how, and what it leaves out: a hash,
     * as [fingerprint]'s, of the paths to its `@Sensitive` and write-only values, each with its level and mask
     * ([StateSensitivity.textOf]). Beside [fingerprint], never part of it: one changes with the JSON, the other with
     * what is declared of its values, so a snapshot stays good when a value becomes sensitive, and a masked copy does
     * not.
     *
     * The Manifest's schema of the state gives the same one ([StateSensitivity.fingerprintOf]), since its build writes
     * there what the class declares; a schema that corrects what its class declares does not.
     */
    fun sensitivityFingerprint(stateType: Class<*>, mapper: JsonMapper = this.mapper): String =
        StateSensitivity.fingerprintOf(StatePlaces(mapper).of(stateType))

    /** The first 64 bits of the SHA-256 hash of [text], as 16 hex characters. */
    internal fun fingerprintOf(text: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))).take(FINGERPRINT_CHARS)

    /** The hex characters of a fingerprint: the hash's first 8 bytes. */
    private const val FINGERPRINT_CHARS = 16
    private const val MAX_CAUSE_DEPTH = 16
    private const val CUSTOM_INCLUSION_MARKER = "@JsonInclude(CUSTOM)"
    private const val SINGLE_PASS_MARKER = "Single-pass iterable/stream"

    /** The description [fingerprint] hashes. */
    fun shape(stateType: Class<*>, mapper: JsonMapper = this.mapper): String = StateShape(mapper).of(stateType)

    /** Whether [rawClass] is one of the JDK's or Kotlin's own, not the domain's. */
    fun isPlatform(rawClass: Class<*>): Boolean = PLATFORM_PACKAGES.any { rawClass.name.startsWith(it) }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun JsonInclude.Value?.isCustom(): Boolean = this != null &&
        (valueInclusion == JsonInclude.Include.CUSTOM || contentInclusion == JsonInclude.Include.CUSTOM)

    private fun customInclusionMessage(owner: String, property: String?): String {
        val where = if (property != null) "$owner#$property" else owner
        return "$CUSTOM_INCLUSION_MARKER is not supported on domain models ($where). " +
            "Remove @JsonInclude(CUSTOM) and write the property always or use a standard @JsonInclude mode."
    }

    private fun singlePassMessage(owner: String): String =
        "$SINGLE_PASS_MARKER is not supported on domain models ($owner). " +
            "Hold elements in a standard Collection, List, or Set instead of raw Iterable, Sequence, Iterator, or Stream."

    /** Sentinel filter whose `equals(null)` is false and never matches any domain value. */
    private val NO_OP_FILTER: Any = Any()

    /**
     * Prevents Jackson from constructing domain `@JsonInclude(CUSTOM)` filter classes during serializer resolution,
     * keeping introspection side-effect-free and delegating every other handler instantiation to [delegate].
     */
    private class RejectCustomInclusionInstantiator(
        private val delegate: HandlerInstantiator?,
    ) : HandlerInstantiator() {
        override fun includeFilterInstance(
            config: SerializationConfig,
            forProperty: BeanPropertyDefinition?,
            filterClass: Class<*>,
        ): Any = NO_OP_FILTER

        override fun deserializerInstance(
            config: DeserializationConfig,
            annotated: Annotated,
            deserClass: Class<*>,
        ): ValueDeserializer<*>? = delegate?.deserializerInstance(config, annotated, deserClass)

        override fun keyDeserializerInstance(
            config: DeserializationConfig,
            annotated: Annotated,
            keyDeserClass: Class<*>,
        ): KeyDeserializer? = delegate?.keyDeserializerInstance(config, annotated, keyDeserClass)

        override fun serializerInstance(
            config: SerializationConfig,
            annotated: Annotated,
            serClass: Class<*>,
        ): ValueSerializer<*>? = delegate?.serializerInstance(config, annotated, serClass)

        override fun typeResolverBuilderInstance(
            config: MapperConfig<*>,
            annotated: Annotated,
            builderClass: Class<*>,
        ): TypeResolverBuilder<*>? = delegate?.typeResolverBuilderInstance(config, annotated, builderClass)

        override fun typeIdResolverInstance(
            config: MapperConfig<*>,
            annotated: Annotated,
            resolverClass: Class<*>,
        ): TypeIdResolver? = delegate?.typeIdResolverInstance(config, annotated, resolverClass)

        override fun valueInstantiatorInstance(
            config: MapperConfig<*>,
            annotated: Annotated,
            resolverClass: Class<*>,
        ): ValueInstantiator? = delegate?.valueInstantiatorInstance(config, annotated, resolverClass)

        override fun objectIdGeneratorInstance(
            config: MapperConfig<*>,
            annotated: Annotated,
            implClass: Class<*>,
        ): ObjectIdGenerator<*>? = delegate?.objectIdGeneratorInstance(config, annotated, implClass)

        override fun resolverIdGeneratorInstance(
            config: MapperConfig<*>,
            annotated: Annotated,
            implClass: Class<*>,
        ): ObjectIdResolver? = delegate?.resolverIdGeneratorInstance(config, annotated, implClass)

        override fun namingStrategyInstance(
            config: MapperConfig<*>,
            annotated: Annotated,
            implClass: Class<*>,
        ): PropertyNamingStrategy? = delegate?.namingStrategyInstance(config, annotated, implClass)

        override fun converterInstance(
            config: MapperConfig<*>,
            annotated: Annotated,
            implClass: Class<*>,
        ): Converter<*, *>? = delegate?.converterInstance(config, annotated, implClass)

        override fun virtualPropertyWriterInstance(
            config: MapperConfig<*>,
            implClass: Class<*>,
        ): VirtualBeanPropertyWriter? = delegate?.virtualPropertyWriterInstance(config, implClass)
    }

    /**
     * Fail-fast Jackson module rejecting [JsonInclude.Include.CUSTOM] (value or content inclusion) and single-pass
     * iterables when serialized.
     *
     * Wraps [BeanPropertyWriter] / [AnyGetterWriter] / [UnwrappingBeanPropertyWriter] rather than replacing
     * [BeanSerializerBase], and wraps container/single-pass serializers via [GuardSerializer], so build-time
     * introspection (`WrittenModel`, [fingerprint]) still reads bean, unwrapping, container, and property metadata.
     */
    private object RejectCustomInclusion : SimpleModule("wow-reject-custom-inclusion") {
        override fun setupModule(context: SetupContext) {
            super.setupModule(context)
            context.addSerializerModifier(RejectCustomInclusionModifier)
        }
    }

    /**
     * Fail-fast Jackson module rejecting single-pass iterables/streams (`Iterable`, `Sequence`, `Iterator`,
     * `BaseStream`) before iteration when serializing domain values through `EventCodec` or `SettledCommands`.
     */
    private object RejectSinglePass : SimpleModule("wow-reject-single-pass") {
        override fun setupModule(context: SetupContext) {
            super.setupModule(context)
            context.addSerializerModifier(RejectSinglePassModifier)
        }
    }

    private object RejectSinglePassModifier : ValueSerializerModifier() {
        override fun modifySerializer(
            config: SerializationConfig,
            beanDesc: BeanDescription.Supplier,
            serializer: ValueSerializer<*>,
        ): ValueSerializer<*> {
            val raw = beanDesc.get().beanClass
            return if (isSinglePass(raw, serializer)) {
                GuardSerializer(serializer, singlePassMessage(raw.name))
            } else {
                serializer
            }
        }

        private fun isSinglePass(raw: Class<*>, serializer: ValueSerializer<*>): Boolean =
            serializer is IterableSerializer ||
                serializer is IteratorSerializer ||
                Sequence::class.java.isAssignableFrom(raw) ||
                Iterator::class.java.isAssignableFrom(raw) ||
                BaseStream::class.java.isAssignableFrom(raw)
    }

    private object RejectCustomInclusionModifier : ValueSerializerModifier() {
        override fun updateBuilder(
            config: SerializationConfig,
            beanDesc: BeanDescription.Supplier,
            builder: BeanSerializerBuilder,
        ): BeanSerializerBuilder {
            val description = beanDesc.get()
            val owner = description.beanClass.name
            val classCustom = config.annotationIntrospector
                .findPropertyInclusion(config, description.classInfo)
                .isCustom()
            val anyAccessor = description.findAnyGetter()
            val anyCustom = anyAccessor != null &&
                config.annotationIntrospector.findPropertyInclusion(config, anyAccessor).isCustom()
            var changed = false
            val updated = builder.properties.map { writer ->
                wrapWriter(config, writer, owner, classCustom, anyCustom, anyAccessor)?.also { changed = true }
                    ?: writer
            }
            if (changed) {
                builder.setProperties(updated)
            }
            return builder
        }

        override fun modifyMapSerializer(
            config: SerializationConfig,
            valueType: MapType,
            beanDesc: BeanDescription.Supplier,
            serializer: ValueSerializer<*>,
        ): ValueSerializer<*> = rejectIfClassCustom(config, beanDesc, serializer)

        override fun modifyMapLikeSerializer(
            config: SerializationConfig,
            valueType: MapLikeType,
            beanDesc: BeanDescription.Supplier,
            serializer: ValueSerializer<*>,
        ): ValueSerializer<*> = rejectIfClassCustom(config, beanDesc, serializer)

        override fun modifyCollectionSerializer(
            config: SerializationConfig,
            valueType: CollectionType,
            beanDesc: BeanDescription.Supplier,
            serializer: ValueSerializer<*>,
        ): ValueSerializer<*> = rejectIfClassCustom(config, beanDesc, serializer)

        override fun modifyCollectionLikeSerializer(
            config: SerializationConfig,
            valueType: CollectionLikeType,
            beanDesc: BeanDescription.Supplier,
            serializer: ValueSerializer<*>,
        ): ValueSerializer<*> = rejectIfClassCustom(config, beanDesc, serializer)

        override fun modifyArraySerializer(
            config: SerializationConfig,
            valueType: ArrayType,
            beanDesc: BeanDescription.Supplier,
            serializer: ValueSerializer<*>,
        ): ValueSerializer<*> = rejectIfClassCustom(config, beanDesc, serializer)

        override fun modifySerializer(
            config: SerializationConfig,
            beanDesc: BeanDescription.Supplier,
            serializer: ValueSerializer<*>,
        ): ValueSerializer<*> {
            if (serializer is BeanSerializerBase) return serializer
            return rejectIfClassCustom(config, beanDesc, serializer)
        }

        private fun rejectIfClassCustom(
            config: SerializationConfig,
            beanDesc: BeanDescription.Supplier,
            serializer: ValueSerializer<*>,
        ): ValueSerializer<*> {
            val description = beanDesc.get()
            return if (config.annotationIntrospector.findPropertyInclusion(config, description.classInfo).isCustom()) {
                GuardSerializer(serializer, customInclusionMessage(description.beanClass.name, null))
            } else {
                serializer
            }
        }

        private fun wrapWriter(
            config: SerializationConfig,
            writer: BeanPropertyWriter,
            owner: String,
            classCustom: Boolean,
            anyCustom: Boolean,
            anyAccessor: AnnotatedMember?,
        ): BeanPropertyWriter? = when {
            writer is AnyGetterWriter && (classCustom || anyCustom) ->
                RejectingAnyGetterWriter(writer, anyAccessor ?: writer.member, owner, writer.name)
            else -> {
                val propCustom = writer.findPropertyInclusion(config, writer.type.rawClass).isCustom()
                if (classCustom || propCustom) {
                    val propName = if (propCustom) writer.name else null
                    if (writer is UnwrappingBeanPropertyWriter) {
                        val transformer =
                            config.annotationIntrospector.findUnwrappingNameTransformer(config, writer.member)
                                ?: NameTransformer.NOP
                        RejectingUnwrappingPropertyWriter(writer, transformer, owner, propName)
                    } else {
                        RejectingPropertyWriter(writer, owner, propName)
                    }
                } else {
                    null
                }
            }
        }
    }

    private class GuardSerializer(
        val delegate: ValueSerializer<*>,
        private val message: String,
    ) : ValueSerializer<Any>() {
        override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            throw Misuse.State(message)
        }

        override fun serializeWithType(
            value: Any,
            gen: JsonGenerator,
            ctxt: SerializationContext,
            typeSer: TypeSerializer,
        ) {
            throw Misuse.State(message)
        }

        override fun acceptJsonFormatVisitor(visitor: JsonFormatVisitorWrapper, typeHint: JavaType) {
            delegate.acceptJsonFormatVisitor(visitor, typeHint)
        }
    }

    private class RejectingPropertyWriter private constructor(
        base: BeanPropertyWriter,
        newName: PropertyName?,
        private val owner: String,
        private val property: String?,
    ) : BeanPropertyWriter(base, newName ?: base.fullName) {
        constructor(base: BeanPropertyWriter, owner: String, property: String?) : this(base, null, owner, property)

        override fun serializeAsProperty(bean: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            throw Misuse.State(customInclusionMessage(owner, property))
        }

        override fun serializeAsElement(bean: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            throw Misuse.State(customInclusionMessage(owner, property))
        }

        override fun _new(newName: PropertyName): BeanPropertyWriter =
            RejectingPropertyWriter(this, newName, owner, property)

        override fun unwrappingWriter(transformer: NameTransformer): BeanPropertyWriter =
            RejectingUnwrappingPropertyWriter(
                UnwrappingBeanPropertyWriter(this, transformer),
                transformer,
                owner,
                property,
            )
    }

    private class RejectingUnwrappingPropertyWriter : UnwrappingBeanPropertyWriter {
        private val owner: String
        private val property: String?

        constructor(
            base: UnwrappingBeanPropertyWriter,
            transformer: NameTransformer,
            owner: String,
            property: String?,
        ) : super(base, transformer, SerializedString(base.name)) {
            this.owner = owner
            this.property = property
        }

        private constructor(
            base: RejectingUnwrappingPropertyWriter,
            transformer: NameTransformer,
            newName: SerializedString,
        ) : super(base, transformer, newName) {
            this.owner = base.owner
            this.property = base.property
        }

        override fun serializeAsProperty(bean: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            throw Misuse.State(customInclusionMessage(owner, property))
        }

        override fun _new(transformer: NameTransformer, newName: SerializedString): UnwrappingBeanPropertyWriter =
            RejectingUnwrappingPropertyWriter(this, transformer, newName)
    }

    private class RejectingAnyGetterWriter(
        base: AnyGetterWriter,
        accessor: AnnotatedMember,
        private val owner: String,
        private val property: String?,
    ) : AnyGetterWriter(base, base, accessor, base.serializer) {
        override fun serializeAsProperty(bean: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            throw Misuse.State(customInclusionMessage(owner, property))
        }
    }
}
