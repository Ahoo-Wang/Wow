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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.Version
import tools.jackson.core.type.WritableTypeId
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DatabindContext
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JacksonModule
import tools.jackson.databind.JavaType
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.SerializationConfig
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.deser.Deserializers
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsontype.TypeDeserializer
import tools.jackson.databind.jsontype.TypeIdResolver
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.ser.Serializers
import tools.jackson.databind.ser.impl.PropertySerializerMap
import tools.jackson.databind.ser.jackson.JsonValueSerializer
import tools.jackson.databind.ser.std.StdContainerSerializer
import tools.jackson.databind.ser.std.StdSerializer
import tools.jackson.databind.type.CollectionType
import tools.jackson.databind.type.MapType
import tools.jackson.databind.type.TypeFactory
import tools.jackson.module.kotlin.WrapsNullableValueClassDeserializer
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import kotlin.reflect.KClass
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.kotlinFunction

/**
 * A `@JvmInline value class` is written and read as the value it holds, by the type that value is declared as: with
 * the type id of a polymorphic one (`@JsonTypeInfo`), and with the type arguments of a container or a generic class,
 * wherever the value class is held.
 *
 * The Kotlin module, whose module stands before this one, writes the held value by its runtime class alone and reads
 * it by the JVM's raw class. So `value class Tender(val payment: Payment)` in a list lost the fields of its subtype,
 * and `value class Lines(val all: List<Line>)` read back as a list of maps (#11049).
 *
 * The Kotlin module keeps what it does right, and is asked by a `null` from here:
 * - a value class over a scalar the JVM holds as the class it is declared as: text, a number, an enumeration, a time;
 * - one that says what its JSON is by a `@JsonValue` function, and one made by a `@JsonCreator` that takes other than
 *   one value, which it refuses to read, saying why. A `@JsonCreator` is asked where it is the only one and takes no
 *   type parameter of its own, whose argument nothing here tells; any other is not, and the constructor makes the value;
 * - one of the `kotlin` package, an unsigned number or a `Duration`.
 *
 * One that is itself a collection or a map is written as the one it holds (`value class Lines(val all: List<Line>) :
 * List<Line> by all`), and refused where it contains anything else, since it would read back as another. One that holds
 * no collection, no map, or has a `@JsonValue` function is left to Jackson, which writes any collection as what it
 * contains and reads no such class: the Manifest's build refuses it.
 *
 * A `@JsonSerialize` or `@JsonDeserialize` of the value class or of its property comes before both modules, as Jackson
 * has it. A value class that is itself a subtype of a polymorphic type is written under its own type id, which a `null`
 * has no place for: one that holds a `null` is refused there.
 *
 * The JVM keeps no type argument of a generic value class that a property holds unboxed: the Manifest's build refuses
 * the arguments that do not read back.
 */
internal object ValueClasses {
    val module: JacksonModule = object : JacksonModule() {
        override fun getModuleName(): String = "wow-value-classes"

        override fun version(): Version = Version.unknownVersion()

        override fun setupModule(context: SetupContext) {
            context.addSerializers(Writers)
            context.addSerializerModifier(ObjectArrayWriters)
            context.addDeserializers(Readers)
        }
    }

    private const val UNBOX = "unbox-impl"
    private const val BOX = "box-impl"
    private const val CONSTRUCTOR = "constructor-impl"

    private const val SHOWS_ANOTHER = "a value class that is itself a collection or a map is written as the one it " +
        "holds, and this one contains something else than that. Implement the interface by delegation (value class " +
        "Lines(val all: List<Line>) : List<Line> by all)"
    private const val NULL_SUBTYPE = "a value class that is a subtype of a polymorphic type, or that the @JsonValue " +
        "member of one gives, holds null here, beside which its type id cannot be written. Let it hold a type that is " +
        "not nullable"

    /** Of the type id that Jackson has a class's `@JsonValue` member written with, whose own class is private to it. */
    private val REROUTED = "${JsonValueSerializer::class.java.name}$"

    private val ANY_TO_ANY: MethodType = MethodType.methodType(Any::class.java, Any::class.java)

    private fun Class<*>.isValueClass(): Boolean =
        isAnnotationPresent(JvmInline::class.java) && !name.startsWith("kotlin.")

    /**
     * What a boxed value of [type] is written as, where that is a value class written as the value it holds: the type of
     * that value. Null for any other type, and for a value class written otherwise: the serializer that [ctxt] finds for
     * it tells, so that a function, a serializer or a converter of its own counts, as does what the Kotlin module keeps.
     */
    fun writtenAs(type: JavaType, ctxt: SerializationContext): JavaType? =
        if (type.rawClass.isValueClass()) (ctxt.findValueSerializer(type) as? Writer)?.held else null

    /** The type of the one value that [type], a value class, holds, its type arguments in place. */
    private fun heldBy(type: JavaType, types: TypeFactory): JavaType {
        val field = type.rawClass.declaredFields.single { !Modifier.isStatic(it.modifiers) }
        return types.resolveMemberType(field.genericType, type.bindings)
    }

    /** Whether the Kotlin module writes and reads [held] whole: a scalar, which the JVM holds as [jvm]. */
    private fun isLeftToKotlin(held: JavaType, jvm: Class<*>): Boolean = held.rawClass == jvm && isScalar(held)

    /**
     * Whether [type], a value class, can be written as the [held] value: one that is itself a collection or a map, which
     * Jackson writes and reads as one, only where it holds another of its kind.
     */
    private fun isWrittenAs(type: JavaType, held: JavaType): Boolean = when {
        type.isMapLikeType -> held.isMapLikeType
        type.isContainerType -> held.isCollectionLikeType
        else -> true
    }

    private fun isScalar(type: JavaType): Boolean = when {
        type.isPrimitive || type.isJavaLangObject || type.isEnumType -> true
        type.isContainerType || type.isReferenceType || type.hasGenericTypes() -> false
        else -> StateJson.isPlatform(type.rawClass)
    }

    private fun Class<*>.staticMethods(): Sequence<Method> =
        declaredMethods.asSequence().filter { Modifier.isStatic(it.modifiers) }

    private fun Method.toHandle(): MethodHandle {
        isAccessible = true
        return MethodHandles.lookup().unreflect(this).asType(ANY_TO_ANY)
    }

    /**
     * Whether [property] is declared as a type that the value class [type] is a subtype of, or as a container of it.
     * A `@JsonTypeInfo` of such a property names the value class; of any other, what the value class holds.
     */
    private fun isSubtypeAt(property: BeanProperty?, type: JavaType): Boolean {
        val declared = property?.declaredType() ?: return false
        if (declared.rawClass == type.rawClass ||
            property !is Within && property.member?.let(::valueClassOf) == type.rawClass
        ) {
            return false
        }
        val base = if (declared.holdsOthers()) declared.contentType else declared
        return base.rawClass != type.rawClass && type.isTypeOrSubTypeOf(base.rawClass)
    }

    /** A [member] whose `@JsonTypeInfo`, if it has one, is of what a value class holds, a [held]. */
    private class Named(val member: AnnotatedMember, val held: JavaType)

    /**
     * [property] as Jackson is given it for a value within a value class of that property, which holds a [held] when
     * the property's `@JsonTypeInfo` names that value class (null otherwise): from there on it is told what the
     * property's `@JsonTypeInfo` is of ([namedBy]), since the property's own type tells no value class within from
     * another of the same class around it.
     */
    private class Within(property: BeanProperty, val held: JavaType?) : BeanProperty by property

    private fun BeanProperty?.within(held: JavaType?): BeanProperty? = this?.let { Within(it, held) }

    /**
     * The member of [property] whose `@JsonTypeInfo` is of the [held] value of the value class [type]: of a property
     * declared as that value class, or one through which the property reaches it ([reaches]). Null for any other, whose
     * `@JsonTypeInfo` names something else: the class that gives the value class there by its `@JsonValue` member, or
     * the list that contains it in a map.
     */
    private fun namedBy(property: BeanProperty?, type: JavaType, held: JavaType, ctxt: DatabindContext): Named? {
        val member = property?.member ?: return null
        return when {
            isSubtypeAt(property, type) -> null
            property is Within ->
                if (property.held?.reaches(type, ctxt.typeFactory) == true) Named(member, held) else null
            property.type.reaches(type, ctxt.typeFactory) -> Named(member, held)
            ctxt.annotationIntrospector.findPolymorphicTypeInfo(ctxt.config, member) == null -> null
            // Its getter keeps the type arguments, which the Kotlin module leaves out of the value class.
            valueClassOf(member) == type.rawClass -> Named(member, property.type)
            else -> null
        }
    }

    /**
     * Whether a `@JsonTypeInfo` of a property of this type is of what the value class [type] holds: this one is it, or
     * holds or contains it, with nothing between them but value classes and what each contains. A container within
     * another has the type id for itself.
     */
    private fun JavaType.reaches(type: JavaType, types: TypeFactory): Boolean {
        val met = HashSet<Class<*>>()
        var current = this
        var isContained = false
        while (true) {
            if (current.rawClass.isValueClass()) {
                if (current.rawClass == type.rawClass) return true
                if (!met.add(current.rawClass)) return false
                current = heldBy(current, types)
                isContained = false
            } else {
                if (isContained || !current.holdsOthers()) return false
                current = current.contentType
                isContained = true
            }
        }
    }

    /**
     * The value class that [member] is declared as in Kotlin, where it is a getter that the JVM has return what that one
     * holds, by which its type names no value class (`Values<Any>` is a `List`); null for any other.
     */
    private fun valueClassOf(member: AnnotatedMember): Class<*>? {
        val getter = member.member as? Method ?: return null
        val declared = runCatching {
            getter.declaringClass.kotlin.declaredMemberProperties.firstOrNull { it.javaGetter == getter }?.returnType
                ?: getter.kotlinFunction?.returnType
        }.getOrNull()
        return (declared?.classifier as? KClass<*>)?.java?.takeIf { it.isValueClass() }
    }

    /** The type that this property holds; null inside a value class it does not name. */
    private fun BeanProperty.declaredType(): JavaType? = if (this is Within) held else type

    /** Whether a `@JsonTypeInfo` of a property of this type is of what it contains, not of itself. */
    private fun JavaType.holdsOthers(): Boolean = isContainerType || isReferenceType

    private object Writers : Serializers.Base() {
        override fun findSerializer(
            config: SerializationConfig,
            type: JavaType,
            beanDescRef: BeanDescription.Supplier?,
            formatOverrides: JsonFormat.Value?,
        ): ValueSerializer<*>? {
            val valueClass = type.rawClass
            if (!valueClass.isValueClass() || valueClass.hasJsonOfItsOwn()) {
                return null
            }
            val unbox = valueClass.getDeclaredMethod(UNBOX)
            val held = heldBy(type, config.typeFactory)
            return if (isLeftToKotlin(held, unbox.returnType) || !isWrittenAs(type, held)) {
                null
            } else {
                Writer(type, held, unbox.toHandle())
            }
        }

        override fun findCollectionSerializer(
            config: SerializationConfig,
            type: CollectionType,
            beanDescRef: BeanDescription.Supplier?,
            formatOverrides: JsonFormat.Value?,
            elementTypeSerializer: TypeSerializer?,
            elementValueSerializer: ValueSerializer<Any>?,
        ): ValueSerializer<*>? = findSerializer(config, type, beanDescRef, formatOverrides)

        override fun findMapSerializer(
            config: SerializationConfig,
            type: MapType,
            beanDescRef: BeanDescription.Supplier?,
            formatOverrides: JsonFormat.Value?,
            keySerializer: ValueSerializer<Any>?,
            elementTypeSerializer: TypeSerializer?,
            elementValueSerializer: ValueSerializer<Any>?,
        ): ValueSerializer<*>? = findSerializer(config, type, beanDescRef, formatOverrides)

        /** A function is static in a value class; a `@JsonValue` on the held property's getter is not, and says nothing. */
        private fun Class<*>.hasJsonOfItsOwn(): Boolean =
            staticMethods().any { it.getAnnotation(JsonValue::class.java)?.value == true }
    }

    /**
     * Writes the value that a value class of `type` holds as a property of its `held` type is written.
     *
     * The value's own type id is written by `typeId`, if it has one, and one that a property gives what the held container
     * contains by `contentTypeId`. A type id that comes from outside names the value class where that `isSubtype`, the
     * class whose `@JsonValue` member gives the value class where that has one, and otherwise what the value class holds,
     * which `typeId` knows as well.
     */
    private class Writer(
        private val type: JavaType,
        val held: JavaType,
        private val unbox: MethodHandle,
        private val typeId: TypeSerializer? = null,
        private val contentTypeId: TypeSerializer? = null,
        private val isSubtype: Boolean = false,
        private val property: BeanProperty? = null,
    ) : StdSerializer<Any>(type) {
        /** The serializer of each class the held value has been. */
        @Volatile
        private var serializers = PropertySerializerMap.emptyForProperties()

        override fun createContextual(ctxt: SerializationContext, property: BeanProperty?): ValueSerializer<*> {
            val named = namedBy(property, type, held, ctxt)
            val held = named?.held ?: held
            val contentTypeId = named?.takeIf { held.holdsOthers() }
                ?.let { ctxt.config.typeResolverProvider.findPropertyContentTypeSerializer(ctxt, it.member, held) }
            return Writer(
                type = type,
                held = contentTypeId?.let(held::withContentTypeHandler) ?: held,
                unbox = unbox,
                typeId = (named?.let { ctxt.findPropertyTypeSerializer(held, it.member) } ?: ctxt.findTypeSerializer(held))
                    ?.forProperty(ctxt, property),
                contentTypeId = contentTypeId?.forProperty(ctxt, property),
                isSubtype = isSubtypeAt(property, type) || ctxt.findTypeSerializer(type) != null,
                property = property.within(held.takeIf { named != null }),
            )
        }

        override fun isEmpty(ctxt: SerializationContext, value: Any): Boolean {
            val inner = unbox(value) ?: return true
            return serializerOf(inner, ctxt).isEmpty(ctxt, inner)
        }

        override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) =
            write(value, gen, ctxt, typeId)

        override fun serializeWithType(
            value: Any,
            gen: JsonGenerator,
            ctxt: SerializationContext,
            typeSer: TypeSerializer,
        ) {
            when {
                // A value class that is a subtype holds this one, and its type id stands for what is written here.
                typeSer is TypeIdOf -> write(value, gen, ctxt, typeSer)
                // One rerouted names the class with the `@JsonValue` member, whatever value it is given for.
                isSubtype || typeSer.javaClass.name.startsWith(REROUTED) ->
                    write(value, gen, ctxt, TypeIdOf(value, typeSer))
                else -> write(value, gen, ctxt, typeId)
            }
        }

        private fun write(value: Any, gen: JsonGenerator, ctxt: SerializationContext, typeId: TypeSerializer?) {
            val inner = unbox(value)
            when {
                type.isContainerType && !contains(value, inner) -> ctxt.reportBadDefinition<Any>(type, SHOWS_ANOTHER)
                inner == null && typeId is TypeIdOf -> ctxt.reportBadDefinition<Any>(type, NULL_SUBTYPE)
                inner == null -> ctxt.defaultSerializeNullValue(gen)
                typeId == null -> serializerOf(inner, ctxt).serialize(inner, gen, ctxt)
                else -> serializerOf(inner, ctxt).serializeWithType(inner, gen, ctxt, typeId)
            }
        }

        private fun unbox(value: Any): Any? = unbox.invoke(value)

        /** Whether [value], itself a collection or a map, contains just what [inner], the one it holds, does. */
        private fun contains(value: Any, inner: Any?): Boolean = when {
            value is Map<*, *> -> inner is Map<*, *> && value.entries.isJust(inner.entries)
            else -> inner is Collection<*> && (value as Collection<*>).isJust(inner)
        }

        private fun Collection<*>.isJust(others: Collection<*>): Boolean {
            val other = others.iterator()
            return all { other.hasNext() && it == other.next() } && !other.hasNext()
        }

        private fun serializerOf(inner: Any, ctxt: SerializationContext): ValueSerializer<Any> {
            serializers.serializerFor(inner.javaClass)?.let { return it }
            val found = ctxt.findPrimaryPropertySerializer(writtenAs(inner, ctxt), property).withContentTypeId()
            serializers = serializers.newWith(inner.javaClass, found)
            return found
        }

        /** The class of [inner], with the type arguments that [held] gives it. */
        private fun writtenAs(inner: Any, ctxt: SerializationContext): JavaType = when {
            held.isFinal -> held
            held.isContainerType || held.hasGenericTypes() -> ctxt.constructSpecializedType(held, inner.javaClass)
            else -> ctxt.constructType(inner.javaClass)
        }

        /** Jackson gives a container's serializer the property's type id this way, and does not take it from the type. */
        @Suppress("UNCHECKED_CAST")
        private fun ValueSerializer<Any>.withContentTypeId(): ValueSerializer<Any> =
            if (contentTypeId != null && this is StdContainerSerializer<*>) {
                withValueTypeSerializer(contentTypeId) as ValueSerializer<Any>
            } else {
                this
            }

        /**
         * Tells [StateJson.fingerprint] the held type of a map's key, or of a value its property writes by a serializer
         * of its own; elsewhere it asks [ValueClasses.writtenAs]. A value class that holds itself through a reference
         * (`Optional`), which no visitor is asked about, is told once: within itself it may be any value.
         */
        override fun acceptJsonFormatVisitor(visitor: JsonFormatVisitorWrapper, typeHint: JavaType?) {
            val context = visitor.context
            val visit = Visit(type)
            if (context.getAttribute(visit) != null) {
                visitor.expectAnyFormat(typeHint)
                return
            }
            context.setAttribute(visit, true)
            try {
                context.findPrimaryPropertySerializer(held, property).acceptJsonFormatVisitor(visitor, typeHint)
            } finally {
                context.setAttribute(visit, null)
            }
        }
    }

    /** The context's mark of a value class of [type] that a format visitor is within. */
    private data class Visit(val type: JavaType)

    /** Writes the type id of [value], a value class, where [to] would write that of the value it holds. */
    private class TypeIdOf(private val value: Any, private val to: TypeSerializer) : TypeSerializer() {
        override fun forProperty(ctxt: SerializationContext, prop: BeanProperty?): TypeSerializer =
            TypeIdOf(value, to.forProperty(ctxt, prop))

        override fun getTypeInclusion() = to.typeInclusion

        override fun getPropertyName(): String? = to.propertyName

        override fun getTypeIdResolver(): TypeIdResolver = to.typeIdResolver

        override fun writeTypePrefix(
            g: JsonGenerator,
            ctxt: SerializationContext,
            typeId: WritableTypeId,
        ): WritableTypeId {
            typeId.forValue = value
            typeId.forValueType = null
            return to.writeTypePrefix(g, ctxt, typeId)
        }

        override fun writeTypeSuffix(
            g: JsonGenerator,
            ctxt: SerializationContext,
            typeId: WritableTypeId,
        ): WritableTypeId = to.writeTypeSuffix(g, ctxt, typeId)
    }

    private object Readers : Deserializers.Base() {
        override fun hasDeserializerFor(config: DeserializationConfig, valueType: Class<*>): Boolean = false

        override fun findBeanDeserializer(
            type: JavaType,
            config: DeserializationConfig,
            beanDescRef: BeanDescription.Supplier?,
        ): ValueDeserializer<*>? {
            val valueClass = type.rawClass
            if (!valueClass.isValueClass() || !isWrittenAs(type, heldBy(type, config.typeFactory))) {
                return null
            }
            val unboxed = valueClass.getDeclaredMethod(UNBOX).returnType
            val creator = valueClass.jsonCreator()
            if (creator != null && (creator.parameterCount != 1 || creator.returnType != unboxed)) {
                return null
            }
            val make = creator ?: valueClass.getDeclaredMethod(CONSTRUCTOR, unboxed)
            val held = if (creator == null) {
                heldBy(type, config.typeFactory)
            } else {
                config.typeFactory.resolveMemberType(creator.genericParameterTypes.single(), type.bindings)
            }
            return if (isLeftToKotlin(held, make.parameterTypes.single())) {
                null
            } else {
                Reader(type, held, make.toHandle(), valueClass.getDeclaredMethod(BOX, unboxed).toHandle())
            }
        }

        override fun findCollectionDeserializer(
            type: CollectionType,
            config: DeserializationConfig,
            beanDescRef: BeanDescription.Supplier?,
            elementTypeDeserializer: TypeDeserializer?,
            elementDeserializer: ValueDeserializer<*>?,
        ): ValueDeserializer<*>? = findBeanDeserializer(type, config, beanDescRef)

        override fun findMapDeserializer(
            type: MapType,
            config: DeserializationConfig,
            beanDescRef: BeanDescription.Supplier?,
            keyDeserializer: KeyDeserializer?,
            elementTypeDeserializer: TypeDeserializer?,
            elementDeserializer: ValueDeserializer<*>?,
        ): ValueDeserializer<*>? = findBeanDeserializer(type, config, beanDescRef)

        /**
         * The one `@JsonCreator` that [this] class has: none of two, of which the JVM names neither first, nor one that
         * takes a type parameter of its own. The Manifest's build refuses both.
         */
        private fun Class<*>.jsonCreator(): Method? = staticMethods().singleOrNull { method ->
            method.getAnnotation(JsonCreator::class.java)?.let { it.mode != JsonCreator.Mode.DISABLED } ?: false
        }?.takeIf { creator ->
            val own = typeParameters.map { it.name }
            creator.genericParameterTypes.all { own.containsAll(it.typeVariables()) }
        }

        /** The names of the type variables in this type, at any depth. */
        private fun Type.typeVariables(): List<String> = when (this) {
            is TypeVariable<*> -> listOf(name)
            is ParameterizedType -> actualTypeArguments.flatMap { it.typeVariables() }
            is WildcardType -> upperBounds.flatMap { it.typeVariables() }
            is GenericArrayType -> genericComponentType.typeVariables()
            else -> emptyList()
        }
    }

    /**
     * Reads a value class of `type` from the value it holds, read as a property of its `held` type is.
     *
     * A `null` is the business of what holds the value class: the Kotlin module asks [getBoxedNullValue] for a
     * constructor's parameter that is not nullable, of a value class whose value is.
     *
     * `typeId` and `isSubtype` are as in [Writer].
     */
    private class Reader(
        private val type: JavaType,
        private val held: JavaType,
        private val make: MethodHandle,
        private val box: MethodHandle,
        private val typeId: TypeDeserializer? = null,
        private val isSubtype: Boolean = false,
        private val property: BeanProperty? = null,
    ) : WrapsNullableValueClassDeserializer<Any>(type) {
        /** Found at the first read: one found with this one would never end for a value class that holds itself. */
        @Volatile
        private var deserializer: ValueDeserializer<Any>? = null

        override fun createContextual(ctxt: DeserializationContext, property: BeanProperty?): ValueDeserializer<*> {
            val named = namedBy(property, type, held, ctxt)
            val contentTypeId = named?.takeIf { held.holdsOthers() }
                ?.let { ctxt.findPropertyContentTypeDeserializer(held, it.member) }
            return Reader(
                type = type,
                held = contentTypeId?.let(held::withContentTypeHandler) ?: held,
                make = make,
                box = box,
                typeId = (named?.let { ctxt.findPropertyTypeDeserializer(held, it.member) } ?: ctxt.findTypeDeserializer(held))
                    ?.forProperty(property),
                isSubtype = isSubtypeAt(property, type) || ctxt.findTypeDeserializer(type) != null,
                property = property.within(held.takeIf { named != null }),
            )
        }

        override fun getBoxedNullValue(): Any = boxed(null)

        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Any {
            val to = deserializer ?: deserializerOf(ctxt).also { deserializer = it }
            val inner = if (typeId == null) to.deserialize(p, ctxt) else to.deserializeWithType(p, ctxt, typeId)
            return try {
                boxed(inner)
            } catch (@Suppress("TooGenericExceptionCaught") refused: Exception) {
                ctxt.handleInstantiationProblem(type.rawClass, inner, refused)
            }
        }

        override fun deserializeWithType(
            p: JsonParser,
            ctxt: DeserializationContext,
            typeDeserializer: TypeDeserializer,
        ): Any? =
            if (isSubtype) typeDeserializer.deserializeTypedFromAny(p, ctxt) else deserialize(p, ctxt)

        @Suppress("UNCHECKED_CAST")
        private fun deserializerOf(ctxt: DeserializationContext): ValueDeserializer<Any> =
            ctxt.findContextualValueDeserializer(held, property) as ValueDeserializer<Any>

        /** Made as Kotlin makes one: what its `init` requires is asked of [inner]. */
        private fun boxed(inner: Any?): Any = box.invoke(make.invoke(inner))
    }
}
