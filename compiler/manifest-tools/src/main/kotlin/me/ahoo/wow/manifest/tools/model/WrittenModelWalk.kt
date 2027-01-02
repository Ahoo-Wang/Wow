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

import me.ahoo.wow.manifest.ContractShapes.Shape
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.ser.jackson.JacksonSerializableSerializer
import tools.jackson.databind.ser.jackson.JsonValueSerializer
import tools.jackson.databind.ser.jdk.EnumSerializer
import tools.jackson.databind.ser.std.ReferenceTypeSerializer
import tools.jackson.databind.ser.std.StdContainerSerializer
import tools.jackson.databind.ser.std.StdConvertingSerializer
import java.lang.reflect.TypeVariable
import java.util.EnumMap
import java.util.EnumSet
import kotlin.reflect.KClass
import kotlin.reflect.KType
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The one walk of what a writer writes and a reader reads of a type, the serializers and deserializers they build
 * (the H7 probe's calls, #7812), into a [WrittenModel]. A node is classed by its serializer's class where nothing else
 * tells ([WrittenShapes.SERIALIZERS]): a converter's by what it converts to, a class that serializes itself by whether
 * it is a tree. The shapes no class tells ([WrittenShapes.UNCLASSED]) are read from the writers' and the readers'
 * state. An object is [WrittenObjectWalk]'s, its properties [WrittenPropertyWalk]'s and a value of several classes
 * [WrittenUnionWalk]'s, which all go on by [nodeOf].
 *
 * One walk makes the model of one root ([model]), or of every type asked as declared ([declared]), which share the
 * objects they meet. It answers what the nodes refer to for as long as a model of it is used ([WalkedNodes]).
 */
internal class WrittenModelWalk(writer: JsonMapper, reader: JsonMapper) : WalkedNodes {
    private val scope = WalkScope(writer, reader)
    private val writing = scope.writing
    private val heldValues = scope.heldValues
    private val unions = WrittenUnionWalk(scope, this)
    private val objects = WrittenObjectWalk(scope, this)

    /** The model of [root], as a value of it is written at the root of a JSON text. */
    fun model(root: JavaType): WrittenModel =
        modelOf(nodeOf(root, attempt { writing.findTypeSerializer(root) }, null, null))

    /** The model of [type] by its own serializer, whatever class a value of it is and whatever type id it has. */
    fun declared(type: JavaType): WrittenModel = modelOf(nodeOf(type, null, null, null, static = true))

    private fun modelOf(root: Node): WrittenModel {
        val reached = objects.size
        heldValues.walkQueued()
        return WrittenModel(root, this, reached)
    }

    override fun objectAt(ref: Int): Node.Object = objects.objectAt(ref)

    override fun heldAt(ref: Int): Node = heldValues.nodeAt(ref)

    @Synchronized
    override fun laterAt(ref: Int): Node = scope.laterValues.nodeAt(ref).also { heldValues.walkQueued() }

    /**
     * [type] as written: by [serializer], [typed] type id, [property]/[holder] context, and [static] typing; [kotlin] is
     * the Kotlin type of the value, or of one it is written in the place of ([KotlinArguments]), null for none known.
     */
    fun nodeOf(
        type: JavaType,
        typed: TypeSerializer?,
        property: BeanProperty?,
        serializer: ValueSerializer<*>?,
        holder: JavaType? = null,
        static: Boolean = false,
        readProperty: BeanProperty? = null,
        readMembers: List<AnnotatedMember> = emptyList(),
        checkMapKey: Boolean = true,
        kotlin: KType? = null,
    ): Node {
        // Each branch written by the property's own serializer (or declared type's under static typing, #8096 item 3).
        if (typed != null) return unions.unionOf(type, typed, property, serializer, static, readProperty, kotlin)
        // Written as its runtime class, unless the property gave it a serializer of its own.
        val open = scope.hierarchies.isOpen(type) && (serializer == null || unions.isPlain(serializer, type))
        if (open) unions.openUnionOf(type, property, holder, static, readProperty, kotlin)?.let { return it }
        // Stop before Jackson builds infinitely deep generic types (unless the property uses its own serializer).
        if (scope.growing.isGrowing(type.rawClass) && WrittenModelWalkHelpers.goesOn(serializer)) {
            return Node.Unknown(type, "", Node.Unknown.GROWING)
        }
        // Contextual, as the writer writes a value: a class's own format (an array's shape) applies.
        val found = serializer ?: scope.lookups.found(type, property, content = true)
            ?: return Node.Unknown(type, "", scope.lookups.refusedFor(type, property))
        // Not the abstract type's own getters: the writer writes each value as its own class, which none names.
        if (open && !static && found is BeanSerializerBase) {
            return Node.Unknown(
                type,
                found.javaClass.name,
                "an abstract type no subtype of which is named",
                unreadable = isUnreadableAt(type, holder, readProperty),
            )
        }
        return classed(type, found, property, holder, readProperty, readMembers, checkMapKey, kotlin)
    }

    /**
     * The value of [type] that is written, or taken, where the model has no place of its own for it, walked when it is
     * first asked for: by the [serializer] the writer has for it as [type], or by the one it finds, with its type id;
     * [kotlin] is its Kotlin type, and [property]/[readProperty] carry a holder's contextual ignorals/inclusions.
     */
    fun laterOf(
        type: JavaType,
        serializer: ValueSerializer<*>? = null,
        kotlin: KType? = null,
        property: BeanProperty? = null,
        readProperty: BeanProperty? = null,
    ): Node.Later {
        val seen = KotlinArguments.seenAs(type, kotlin)
        return scope.laterValues.of(
            type,
            serializer,
            KotlinArguments.nullableIn(seen),
            property?.member,
            readProperty?.member,
        ) {
            val typed = if (serializer == null) scope.typeSerializerOf(type, null) else null
            nodeOf(
                type,
                typed,
                property,
                serializer,
                static = serializer != null,
                readProperty = readProperty,
                kotlin = seen,
            )
        }
    }

    private fun classed(
        type: JavaType,
        serializer: ValueSerializer<*>,
        property: BeanProperty?,
        holder: JavaType?,
        readProperty: BeanProperty?,
        readMembers: List<AnnotatedMember>,
        checkMapKey: Boolean,
        kotlin: KType?,
    ): Node = when (serializer) {
        is BeanSerializerBase -> objects.beanOf(type, serializer, property, holder, readProperty, kotlin)
        is StdConvertingSerializer ->
            convertedOf(type, serializer, property, readProperty, readMembers, checkMapKey, kotlin)
        is JacksonSerializableSerializer -> when (val node = WrittenModelWalkHelpers.selfWrittenOf(type)) {
            is Node.Declared -> node.copy(unreadable = isUnreadable(type))
            else -> node
        }
        // An enumeration's constants, by its names or a scalar `@JsonValue`; any other `@JsonValue` is its own value.
        is JsonValueSerializer, is EnumSerializer ->
            WrittenModelWalkHelpers.enumValuesOf(scope.writer, writing, type, serializer)?.let { Node.Enum(type, it) }
                ?: jsonValueOf(type, property, kotlin)
        else -> rowedOf(type, serializer, property, holder, readProperty, readMembers, checkMapKey, kotlin)
    }

    /**
     * A value written as what its class's `@JsonValue` member gives. Holder-level write ignorals ([property]) apply
     * to the serialized value, while Jackson does not forward holder-level read ignorals onto a `@JsonValue` class's
     * inner delegate deserializer (so `readProperty` is omitted on the read side).
     */
    private fun jsonValueOf(
        type: JavaType,
        property: BeanProperty?,
        kotlin: KType?,
    ): Node {
        val given = attempt { ValueClassTypes(writing.typeFactory).memberOf(type) }
        val member = ValueMember.of(type.rawClass)
        val seen = KotlinArguments.seenAs(type, kotlin)
        val holder = KotlinHolder(type.rawClass, seen)
        val writtenKotlin = holder.resolved(member?.kotlinType) ?: javaMemberKotlinType(member, seen)
        val mayBeNull = writtenKotlin?.isMarkedNullable == true || member?.isNullableAnnotated == true
        val reader = scope.lookups.readerOf(type, null)
        return Node.Declared(
            type,
            "its @JsonValue",
            written = given?.let {
                laterOf(
                    it,
                    kotlin = writtenKotlin,
                    property = property,
                )
            },
            by = Node.DeclaredBy.JSON_VALUE,
            canReadObject = canReadObject(reader, scope.reading, scope.lookups),
            unreadable = isUnreadable(reader),
            writtenMayBeNull = mayBeNull,
        )
    }

    /**
     * Resolves a Java generic `@JsonValue` member returning a [TypeVariable] against the use-site Kotlin type [seen]
     * so nullable Kotlin type arguments (`Res<Item?>` with Java subtype `JavaDone<T>`) are preserved (#11159).
     */
    private fun javaMemberKotlinType(member: ValueMember?, seen: KType?): KType? {
        if (member == null || seen == null) return null
        val tv = member.javaType as? TypeVariable<*> ?: return null
        val owner = member.owner
        val idx = owner.typeParameters.indexOfFirst { it.name == tv.name }
        if (idx < 0) return null
        val seenRaw = (seen.classifier as? KClass<*>)?.javaObjectType ?: return null
        val ownerType = if (seenRaw == owner) seen else KotlinArguments.supertypeOf(seenRaw, owner) ?: return null
        val arg = ownerType.arguments.getOrNull(idx)?.type ?: return null
        return KotlinArguments.reflected {
            KotlinArguments.resolved(arg, KotlinArguments.bindingsOf(seenRaw.kotlin, seen))
        }
    }

    private fun convertedOf(
        type: JavaType,
        serializer: StdConvertingSerializer,
        property: BeanProperty?,
        readProperty: BeanProperty?,
        readMembers: List<AnnotatedMember>,
        checkMapKey: Boolean,
        kotlin: KType?,
    ): Node {
        val base = WrittenModelWalkHelpers.convertedOf(writing, type, serializer)
        if (base !is Node.Declared) return base
        val target = heldValues.boxedClassOf(serializer)?.let(writing::constructType)
            ?: attempt { serializer.converter.getOutputType(writing.typeFactory) }
        // Boxed, a value class is the one the property is declared as; another converter's says no Kotlin type.
        val given = kotlin.takeIf { base.held != null }
        // The converter's own serializer of what it gives, which it found by the type it says it gives.
        val declared = base.copy(
            written = target?.let { laterOf(it, serializer.delegatee, given, property, readProperty) },
            unreadable = base.held == null && isUnreadable(type),
        )
        if (declared.held == null || !heldValues.isConvertedHeld(serializer)) return declared
        val nullable = KotlinArguments.nullableIn(KotlinArguments.seenAs(type, kotlin))
        val place = HeldValues.Place(type, property?.member, readProperty?.member, typed = false, checkMapKey, nullable)
        val ref = heldValues.refAt(place) {
            val found = scope.lookups.found(type, property, content = true)
            nodeOf(type, null, property, found, null, false, readProperty, readMembers, checkMapKey, kotlin)
        }
        return declared.copy(ref = ref)
    }

    /** A value its serializer's class alone classes, by the serializer's row. */
    private fun rowedOf(
        type: JavaType,
        serializer: ValueSerializer<*>,
        property: BeanProperty?,
        holder: JavaType?,
        readProperty: BeanProperty?,
        readMembers: List<AnnotatedMember>,
        checkMapKey: Boolean,
        kotlin: KType?,
    ): Node {
        val unwrapped = StateJson.unwrapGuardSerializer(serializer)
        val name = unwrapped.javaClass.name
        return when (val shapeOf = WrittenShapes.SERIALIZERS[name]) {
            Shape.SCALAR -> Node.Scalar(type, name, unreadable = isUnreadableAt(type, holder, readProperty))
            Shape.CONTAINER -> containerOf(type, unwrapped, property, readProperty, readMembers, checkMapKey, kotlin)
            Shape.REFERENCE -> referenceOf(type, unwrapped, property, readProperty, checkMapKey, kotlin)
            Shape.VALUE -> Node.Declared(
                type,
                "its serializer $name",
                unreadable = isUnreadableAt(type, holder, readProperty),
            )
            null -> if (name.startsWith(JACKSON) && !WrittenModelWalkHelpers.writesMember(unwrapped)) {
                Node.Unknown(
                    type,
                    name,
                    "no row classes its serializer",
                    unreadable = isUnreadableAt(type, holder, readProperty),
                )
            } else {
                declaredValueOf(type, unwrapped, property, holder, readProperty, checkMapKey, kotlin)
            }
            // The unknown row (a class the writer finds no property of), and a row of no value's place.
            else -> Node.Unknown(
                type,
                name,
                "its serializer's row is $shapeOf",
                unreadable = isUnreadableAt(type, holder, readProperty),
            )
        }
    }

    private fun declaredValueOf(
        type: JavaType,
        serializer: ValueSerializer<*>,
        property: BeanProperty?,
        holder: JavaType?,
        readProperty: BeanProperty?,
        checkMapKey: Boolean,
        kotlin: KType?,
    ): Node {
        val base = WrittenModelWalkHelpers.declaredOf(writing, type, serializer)
        // What the value class holds, as it declares that; a class not generic says it with no type of its value known.
        val seen = KotlinArguments.seenAs(type, kotlin) ?: KotlinArguments.plainOf(type)
        val writtenKotlin = if (base.by == Node.DeclaredBy.VALUE_FUNCTION) {
            KotlinHolder(type.rawClass, seen).resolved(ValueMember.of(type.rawClass)?.kotlinType)
        } else {
            seen
        }
        val reader = scope.lookups.readerOf(type, null)
        val declared = base.copy(
            written = base.held?.let {
                laterOf(
                    it,
                    kotlin = writtenKotlin,
                    property = property.takeIf { base.by != Node.DeclaredBy.VALUE_FUNCTION },
                    readProperty = readProperty,
                )
            },
            canReadObject = base.by == Node.DeclaredBy.OWN ||
                canReadObject(reader, scope.reading, scope.lookups),
            unreadable = !isReadableByHolder(holder, readProperty) && isUnreadable(reader),
        )
        val heldType = heldValues.boxedContainerHeld(type, serializer, declared) ?: return declared
        val nullable = KotlinArguments.nullableIn(KotlinArguments.seenAs(heldType, seen))
        val place = HeldValues.Place(
            heldType,
            property?.member,
            readProperty?.member,
            typed = false,
            checkMapKey,
            nullable,
        )
        val ref = heldValues.refAt(place) {
            nodeOf(
                heldType,
                null,
                property,
                null,
                readProperty = readProperty,
                checkMapKey = checkMapKey,
                kotlin = seen,
            )
        }
        return declared.copy(ref = ref, honorsOwnOverride = true)
    }

    private fun containerOf(
        type: JavaType,
        serializer: ValueSerializer<*>,
        property: BeanProperty?,
        readProperty: BeanProperty?,
        readMembers: List<AnnotatedMember>,
        checkMapKey: Boolean,
        kotlin: KType?,
    ): Node {
        // None for a content type the writer finds a serializer of as it writes each element, with the property's.
        val content = (serializer as? StdContainerSerializer<*>)?.contentSerializer
        val static = isStaticContent(writing, property)
        fun contentOf(contentType: JavaType) = nodeOf(
            contentType,
            scope.typeSerializerOf(contentType, property),
            property,
            content,
            type,
            static,
            readProperty = readProperty,
            checkMapKey = checkMapKey,
            kotlin = KotlinArguments.contentOf(type, kotlin),
        )
        return when {
            // One element written alone is no array: no schema of one describes it.
            !type.isMapLikeType && scope.lookups.unwrapsSingle(serializer, property) ->
                Node.Unknown(type, serializer.javaClass.name, "an array written unwrapped when it holds one element")
            type.isMapLikeType -> Node.Map(
                type,
                WrittenModelWalkHelpers.keyOf(scope.writer, writing, type.keyType),
                contentOf(type.contentType),
                readableKey = !checkMapKey || scope.lookups.hasKeyReader(type.keyType, readProperty, readMembers),
                unreadable = isUnreadableContainer(type, readProperty),
            )
            type.isArrayType || type.isCollectionLikeType ->
                Node.Array(type, contentOf(type.contentType), unreadable = isUnreadableContainer(type, readProperty))
            Iterable::class.java.isAssignableFrom(type.rawClass) -> {
                val elem = type.findTypeParameters(Iterable::class.java).firstOrNull()
                    ?: writing.constructType(Any::class.java)
                Node.Array(type, contentOf(elem), unreadable = isUnreadableContainer(type, readProperty))
            }
            else -> Node.Unknown(type, serializer.javaClass.name, "a container's serializer of no container type")
        }
    }

    private fun referenceOf(
        type: JavaType,
        serializer: ValueSerializer<*>,
        property: BeanProperty?,
        readProperty: BeanProperty?,
        checkMapKey: Boolean,
        kotlin: KType?,
    ): Node {
        // Jackson's type factory gives `Optional`, `AtomicReference` and their subclasses their content type.
        val content = type.referencedType ?: return Node.Unknown(type, "", "a reference whose content type is not known")
        val referred = (serializer as? ReferenceTypeSerializer<*>)?.referredType ?: content
        val contentSerializer = referenceContentSerializer(writing, property)
        if (contentSerializer == null && isOrderDependentReferenceTyping(writing, content, referred, property)) {
            return Node.Unknown(
                type,
                serializer.javaClass.name,
                "a reference whose static typing depends on serialization order",
            )
        }
        val static = isStaticReference(writing, referred, property)
        return Node.Reference(
            type,
            nodeOf(
                content,
                scope.typeSerializerOf(content, property),
                property,
                contentSerializer,
                type,
                static,
                readProperty = readProperty,
                checkMapKey = checkMapKey,
                kotlin = KotlinArguments.contentOf(type, kotlin),
            ),
            unreadable = isUnreadable(type, readProperty),
        )
    }

    private fun isReadableByHolder(holder: JavaType?, readProperty: BeanProperty?): Boolean = if (holder != null) {
        hasContentReader(readProperty?.member)
    } else {
        hasValueReader(readProperty?.member)
    }

    private fun isUnreadableAt(type: JavaType, holder: JavaType?, readProperty: BeanProperty?): Boolean =
        !isReadableByHolder(holder, readProperty) && isUnreadable(type)

    @Suppress("UNCHECKED_CAST")
    private fun isUnreadableContainer(type: JavaType, readProperty: BeanProperty?): Boolean {
        if (type.isArrayType || hasValueReader(readProperty?.member)) return false
        val raw = type.rawClass
        val probe = when {
            EnumSet::class.java.isAssignableFrom(raw) -> type
            type.isMapLikeType && Map::class.java.isAssignableFrom(raw) -> {
                val keyType = if (EnumMap::class.java.isAssignableFrom(raw)) {
                    type.keyType
                } else {
                    writing.constructType(String::class.java)
                }
                attempt {
                    writing.typeFactory.constructMapType(
                        raw as Class<out Map<*, *>>,
                        keyType,
                        writing.constructType(Any::class.java),
                    )
                }
            }
            type.isCollectionLikeType && Collection::class.java.isAssignableFrom(raw) -> attempt {
                writing.typeFactory.constructCollectionType(
                    raw as Class<out Collection<*>>,
                    Any::class.java,
                )
            }
            else -> null
        } ?: type
        return isUnreadable(probe)
    }

    private fun isUnreadable(type: JavaType, readProperty: BeanProperty? = null): Boolean =
        isUnreadable(scope.lookups.readerOf(type, readProperty))

    private companion object {
        const val JACKSON = "tools.jackson."
    }
}
