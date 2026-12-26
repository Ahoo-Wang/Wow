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

import me.ahoo.wow.manifest.tools.schema.PolymorphicTypes
import me.ahoo.wow.manifest.tools.schema.UnreadValueClasses
import tools.jackson.databind.JavaType
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.type.TypeFactory
import java.lang.reflect.Modifier
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.allSupertypes
import kotlin.reflect.full.primaryConstructor

/**
 * The types of what Kotlin value classes hold, as the source declares them against what is kept of them on the JVM,
 * which is all that Wow's JSON can write and read by (#11049).
 *
 * A property of a value class is held as what that value class holds, and Jackson's Kotlin module writes one, and reads
 * a constructor's parameter of one, by the value class alone, with none of its type arguments ([keptUnboxed]): a
 * `Box<Card>` (`value class Box<T>(val value: T)`) is of an `Object`, and a `Values<Card>` over a `List<T>` of a `List`
 * of any value. Each type parameter is then its bound, by which the argument is read ([isRead]) and written
 * ([isWritten]). A setter and a field keep more, the `List<Card>`, by which the property is read, and a boxed value
 * class, an element of a list, keeps its arguments ([keptBy]).
 */
internal class ValueClassTypes(private val types: TypeFactory) {
    private val any: JavaType = types.constructType(Any::class.java)

    /** What [lossIn] is within: each value class, with what is kept of the value it holds. */
    private val within = HashSet<Pair<JavaType, JavaType>>()

    /** A value class, [wrapper], of whose [declared] value the JVM keeps no more than [kept]. */
    class Loss(val wrapper: JavaType, val declared: JavaType, val kept: JavaType)

    /**
     * [type] as the source declares it, its value classes among it, a type parameter as the argument that [owner], whose
     * member it types, has for it.
     */
    fun declaredAs(type: KType, owner: JavaType): JavaType {
        val classifier = type.classifier
        if (classifier is KTypeParameter) return owner.bindings.findBoundType(classifier.name) ?: any
        val raw = (classifier as KClass<*>).javaObjectType
        val arguments = type.arguments.map { argument -> argument.type?.let { declaredAs(it, owner) } ?: any }
        return when {
            raw.isArray && arguments.isNotEmpty() -> types.constructArrayType(arguments.single())
            // The arguments of an inner class are its outer class's as well, and those are not Jackson's to bind.
            arguments.isEmpty() || arguments.size != raw.typeParameters.size -> types.constructType(raw)
            else -> types.constructParametricType(raw, *arguments.toTypedArray())
        }
    }

    /** The type of the value that [wrapper], a value class, holds, as its source declares it. */
    fun heldBy(wrapper: JavaType): JavaType = declaredAs(valueTypeOf(wrapper), wrapper)

    /** What is kept of the value that a value class, boxed and kept as [wrapper], holds: its one field's type. */
    fun keptBy(wrapper: JavaType): JavaType {
        val field = wrapper.rawClass.declaredFields.single { !Modifier.isStatic(it.modifiers) }
        return types.resolveMemberType(field.genericType, wrapper.bindings)
    }

    /** What is kept of the value that [wrapper] holds where none of its type arguments is: each parameter its bound. */
    fun keptUnboxed(wrapper: JavaType): JavaType = keptBy(types.constructType(wrapper.rawClass))

    /**
     * The value that [wrapper] holds, through each value class that it holds unboxed: the JVM holds that one's value in
     * its place, so nothing that one says of its own JSON is asked. One that is boxed there is the value itself.
     */
    fun innermostHeldBy(wrapper: JavaType): JavaType {
        val declared = heldBy(wrapper)
        return if (isUnboxedIn(wrapper, declared, keptBy(wrapper))) innermostHeldBy(declared) else declared
    }

    /** Whether the value that [wrapper] holds, or that a value class it holds unboxed does, may be null. */
    fun mayHoldNull(wrapper: JavaType): Boolean {
        val declared = heldBy(wrapper)
        return valueTypeOf(wrapper).isMarkedNullable ||
            isUnboxedIn(wrapper, declared, keptBy(wrapper)) && mayHoldNull(declared)
    }

    /**
     * A value that Jackson writes in the place of another ([inPlaceOf]), of [type]. [mayBeNull] says that a `null` may be
     * written there, without the type id of its place. [unboxed] is the value class that the member giving it is declared
     * as, where the JVM has that member give what the value class holds; null for none.
     */
    class InPlace(
        val type: JavaType,
        val mayBeNull: Boolean = false,
        val unboxed: JavaType? = null,
        internal val isLast: Boolean = false,
    )

    /**
     * What Jackson writes in turn in the place of a [type], itself the first, each under the type id of the place: what a
     * value class, boxed, holds, what a reference refers to and what the `@JsonValue` member of a class gives. A value
     * class held unboxed is none of them, since the JVM keeps its value alone. It ends at a value of any other type, at
     * one that a function or a serializer of its author's writes, and at what a member gives as a type that others
     * extend: around that Jackson writes the type id, and then the value as one of no such place.
     *
     * It is told as it is asked for. One whose type arguments grow has no end, and is its caller's to stop.
     */
    fun inPlaceOf(type: JavaType): Sequence<InPlace> {
        val met = HashSet<JavaType>()
        return generateSequence(InPlace(type), ::after).takeWhile { met.add(it.type) }
    }

    private fun after(step: InPlace): InPlace? {
        val type = step.type
        return when {
            step.isLast || isWrittenByItself(type) -> null
            isValueClass(type) -> innermostHeldBy(type).let { InPlace(it, mayHoldNull(type) || it.isReferenceType) }
            type.isReferenceType -> InPlace(type.contentType, type.contentType.isReferenceType)
            else -> givenBy(type)
        }
    }

    /** Whether a function of [type]'s, a value class, or a serializer of its author's says what is written of it. */
    private fun isWrittenByItself(type: JavaType): Boolean =
        ValueClassJson.isWriter(type.rawClass.getAnnotation(JsonSerialize::class.java)) || isAsked(type)

    /** Whether Jackson asks [type], boxed, for a `@JsonValue` function, as it does a value class that has one. */
    fun isAsked(type: JavaType): Boolean = isValueClass(type) &&
        !ValueClassJson.isWriter(type.rawClass.getAnnotation(JsonSerialize::class.java)) &&
        ValueClassJson.functionOf(type.rawClass) != null

    /**
     * The type of what the `@JsonValue` member of [type] gives, which Jackson writes in its place: a value class as what
     * it holds, unless the JVM returns it boxed. Null for a type of no such member.
     */
    fun memberOf(type: JavaType): JavaType? = givenBy(type)?.type

    /** What the `@JsonValue` member of [type] gives, one that a supertype declares among them; null for no such member. */
    private fun givenBy(type: JavaType): InPlace? {
        val member = ValueMember.of(type.rawClass)?.takeIf { it.byJsonValue } ?: return null
        // The type parameters of an inherited one are those of the class that declares it.
        val owner = type.findSuperType(member.owner) ?: type
        val kept = types.resolveMemberType(member.javaType, owner.bindings)
        val unboxed = member.kotlinType?.let { declaredAs(it, owner) }
            ?.takeIf { isValueClass(it) && it.rawClass != kept.rawClass }
        // Of a final class, Jackson has the serializer before it has the value, and that writes the type id.
        val isLast = !kept.isFinal
        return InPlace(
            type = unboxed?.let(::innermostHeldBy) ?: kept,
            mayBeNull = isNullable(member, type.rawClass) || unboxed?.let(::mayHoldNull) == true ||
                !isLast && kept.isReferenceType,
            unboxed = unboxed,
            isLast = isLast,
        )
    }

    /**
     * Whether what [member] of [type] gives is nullable, as it is declared or, where that is a type parameter of the
     * supertype that declares it, as [type] names the argument (`class Maybe(v: Item?) : Gives<Item?>(v)`). What an
     * argument of [type] itself says is not kept.
     */
    private fun isNullable(member: ValueMember, type: Class<*>): Boolean {
        val declared = member.kotlinType ?: return false
        val index = member.owner.typeParameters.indexOfFirst { it.name == (declared.classifier as? KTypeParameter)?.name }
        if (declared.isMarkedNullable || index < 0) return declared.isMarkedNullable
        return type.kotlin.allSupertypes.any {
            it.classifier == member.owner.kotlin && it.arguments[index].type?.isMarkedNullable == true
        }
    }

    /**
     * Whether a value [declared] so is written with every type id by its class alone, all that Jackson asks of what a
     * `@JsonValue` function gives: its own type id its class says, and an array those of its elements, but the class of
     * a list, a map or any other generic one says nothing of its type arguments.
     */
    fun isWrittenByClass(declared: JavaType): Boolean = when {
        declared.isArrayType -> isWrittenByClass(declared.contentType)
        isValueClass(declared) -> isWritten(declared, any)
        else -> partsOf(declared).all { isWritten(it, any) }
    }

    /** Where Wow's JSON does not read what [wrapper] holds, kept as [held], as it is declared; null for nowhere. */
    fun readLoss(wrapper: JavaType, held: JavaType): Loss? = lossIn(wrapper, held, ::isRead)

    /** Where Wow's JSON leaves out a type id of what [wrapper] holds, kept as [held]; null for nowhere. */
    fun typeIdLoss(wrapper: JavaType, held: JavaType): Loss? = lossIn(wrapper, held, ::isWritten)

    /**
     * The loss in what [wrapper] holds, kept as [held], through value classes held unboxed in it. One that holds itself
     * (`value class Tree<T>(val children: List<Tree<T>>)`) loses within itself what it loses here, and no more; its
     * type arguments stay the same, as those that grow are refused before ([UnreadValueClasses]).
     */
    private fun lossIn(wrapper: JavaType, held: JavaType, isKept: (JavaType, JavaType) -> Boolean): Loss? {
        val place = wrapper to held
        if (!within.add(place)) return null
        try {
            val declared = heldBy(wrapper)
            return when {
                isUnboxedIn(wrapper, declared, held) -> lossIn(declared, held, isKept)
                isKept(declared, held) -> null
                else -> Loss(wrapper, declared, held)
            }
        } finally {
            within -= place
        }
    }

    /**
     * Whether what [wrapper] holds, a [declared] kept as [held], is a value class that the JVM holds as its own value.
     * One held as the value of a type parameter is boxed, as every generic value is.
     */
    private fun isUnboxedIn(wrapper: JavaType, declared: JavaType, held: JavaType): Boolean =
        isValueClass(declared) && declared.rawClass != held.rawClass &&
            valueTypeOf(wrapper).classifier !is KTypeParameter

    /**
     * Whether a value [declared] so reads back as itself where Jackson reads a [kept] one: of any value, one that JSON
     * itself tells apart; of a bound, one of the bound itself, or of a subtype that a type id names.
     */
    private fun isRead(declared: JavaType, kept: JavaType): Boolean = when {
        declared == kept -> true
        isValueClass(declared) ->
            declared.rawClass == kept.rawClass && lossIn(declared, keptBy(kept), ::isRead) == null
        kept.isJavaLangObject -> isToldByJson(declared)
        declared.rawClass == kept.rawClass -> arePartsRead(declared, kept)
        // A scalar of Kotlin's own, a Duration, as the JVM holds it.
        !kept.rawClass.isAssignableFrom(declared.rawClass) -> true
        PolymorphicTypes.hasTypeId(kept.rawClass) -> isRead(declared, specialized(kept, declared))
        else -> declared.rawClass == TOLD_BY_BOUND[kept.rawClass]
    }

    /** Whether Jackson reads JSON of no declared type as the [declared] one that wrote it. */
    private fun isToldByJson(declared: JavaType): Boolean = when (declared.rawClass) {
        in TOLD_BY_JSON -> true
        List::class.java, Collection::class.java -> isRead(declared.contentType, any)
        Map::class.java -> isKeyRead(declared.keyType, any) && isRead(declared.contentType, any)
        else -> false
    }

    private fun arePartsRead(declared: JavaType, kept: JavaType): Boolean =
        if (declared.isMapLikeType) {
            isKeyRead(declared.keyType, kept.keyType) && isRead(declared.contentType, kept.contentType)
        } else {
            partsOf(declared).zip(partsOf(kept)).all { (part, keptPart) -> isRead(part, keptPart) }
        }

    /** A key is a name in JSON: read as text where the JVM keeps no type of it. */
    private fun isKeyRead(declared: JavaType, kept: JavaType): Boolean =
        declared == kept || kept.isJavaLangObject && declared.rawClass == String::class.java

    /**
     * Whether a value [declared] so is written with every type id where Jackson writes a [kept] one: a value class's own
     * serializer writes what it holds, another value is written as its class alone, which names no subtype.
     */
    private fun isWritten(declared: JavaType, kept: JavaType): Boolean = when {
        declared == kept -> true
        isValueClass(declared) -> {
            val held = if (declared.rawClass == kept.rawClass) keptBy(kept) else keptUnboxed(declared)
            lossIn(declared, held, ::isWritten) == null
        }
        declared.rawClass == kept.rawClass ->
            partsOf(declared).zip(partsOf(kept)).all { (part, keptPart) -> isWritten(part, keptPart) }
        PolymorphicTypes.hasTypeId(kept.rawClass) && kept.rawClass.isAssignableFrom(declared.rawClass) ->
            isWritten(declared, specialized(kept, declared))
        else -> !PolymorphicTypes.hasTypeId(declared.rawClass) && partsOf(declared).all { isWritten(it, any) }
    }

    private fun specialized(kept: JavaType, declared: JavaType): JavaType =
        types.constructSpecializedType(kept, declared.rawClass)

    /** An array's elements, or the type arguments of any other type. */
    private fun partsOf(type: JavaType): List<JavaType> =
        if (type.isArrayType) listOf(type.contentType) else type.bindings.typeParameters

    /** A value class has a primary constructor of one parameter. */
    private fun valueTypeOf(wrapper: JavaType): KType =
        checkNotNull(wrapper.rawClass.kotlin.primaryConstructor).parameters.single().type

    companion object {
        /** Whether [type] is a value class of the application's: Kotlin's own are scalars to Wow's JSON. */
        fun isValueClass(type: JavaType): Boolean =
            !type.rawClass.name.startsWith("kotlin.") && type.rawClass.isValueClass()

        /** The scalars that a JSON value of no declared type is read as. */
        private val TOLD_BY_JSON: Set<Class<*>> = setOf(
            Any::class.java,
            String::class.java,
            Int::class.javaObjectType,
            Boolean::class.javaObjectType,
        )

        /** The scalar that Jackson reads each platform interface as. */
        private val TOLD_BY_BOUND: Map<Class<*>, Class<*>> = mapOf(
            CharSequence::class.java to String::class.java,
            Number::class.java to Int::class.javaObjectType,
        )
    }
}
