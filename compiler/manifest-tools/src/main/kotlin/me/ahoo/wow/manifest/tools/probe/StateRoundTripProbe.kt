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

import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.type.TypeBindings
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.util.Date
import java.util.Optional
import java.util.OptionalDouble
import java.util.OptionalInt
import java.util.OptionalLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import java.lang.reflect.Array as JvmArray
import kotlin.time.Duration as KotlinDuration
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Probes whether a state member subject to `@JsonInclude` (value or content) suppression or
 * `@JsonSetter(nulls / contentNulls = SKIP / AS_EMPTY)` loses an assignable value across a real [StateJson.mapper]
 * snapshot round trip (#9212, #9319, #9320).
 *
 * By constructing a default instance of the member's class and round-tripping each candidate omitted/skipped value
 * (respecting Kotlin nullability on both the property and container elements), the check refuses only members whose
 * snapshot actually reads back a different value than the one set (such as a non-null construction default replacing
 * `null` or empty, or a container entry dropped/coerced), with zero false refusals on harmless shapes (such as
 * `var banner: String? = null` with `NON_NULL`, `var tags: List<String> = emptyList()` with `NON_EMPTY`, or
 * non-nullable `Map<String, String>` under `content = NON_NULL`).
 */
internal object StateRoundTripProbe {
    private const val MAX_VALUE_DEPTH = 4
    private const val MAX_SUPER_DEPTH = 8

    /** A probed member slot on [ownerType]: how to read it, build an instance carrying a candidate, and its type. */
    class Slot(
        val ownerType: JavaType,
        val valueType: JavaType,
        val kotlinType: KType?,
        val nullable: Boolean,
        val read: (Any) -> Any?,
        val make: (Any?) -> Any?,
        val baseline: () -> Any? = { StateSnapshotProbe.instantiate(ownerType) },
    ) {
        /** Whether the instance a probe of it starts from can be built and round-trips: else a probe tells nothing. */
        fun roundTripsAsBuilt(): Boolean = baseline()?.let { StateSnapshotProbe.snapshotOf(ownerType, it) } != null
    }

    private enum class ContentKind { MAP, COLLECTION, ARRAY, OPTIONAL, ATOMIC_REFERENCE }

    private class ContentDescriptor(val kind: ContentKind, val type: JavaType, val nullable: Boolean)

    private sealed interface Wrapped {
        class Ready(val value: Any) : Wrapped
        data object Rejected : Wrapped
        data object Unconstructible : Wrapped
    }

    /**
     * Whether [slot] loses any value omitted by [suppressed] (when not [Node.Suppressed.NEVER] or
     * [Node.Suppressed.CUSTOM]) across a [StateJson.mapper] round trip of [Slot.ownerType].
     */
    fun losesSuppressed(slot: Slot, suppressed: Node.Suppressed): Boolean {
        val candidates = suppressedValuesOf(slot.valueType, slot.nullable, suppressed)
        if (candidates.isEmpty()) return false
        return anyLostInRoundTrip(slot, candidates)
    }

    /**
     * Whether [slot] loses any container/reference content value omitted by [contentSuppressed]
     * (`@JsonInclude(content = ...)`) across a [StateJson.mapper] round trip of [Slot.ownerType] (#9320, #9405).
     * When [fallbackWhenUninstantiable] is `true`, a container type that cannot be constructed for probing fails
     * closed rather than silently passing.
     */
    fun losesContentSuppressed(
        slot: Slot,
        contentSuppressed: Node.Suppressed,
        fallbackWhenUninstantiable: Boolean = true,
    ): Boolean {
        if (contentSuppressed == Node.Suppressed.NEVER || contentSuppressed == Node.Suppressed.CUSTOM) return false
        val content = contentDescriptorOf(slot) ?: return false
        val elemCandidates = suppressedValuesOf(content.type, content.nullable, contentSuppressed)
        if (elemCandidates.isEmpty()) return false
        val wrapped = elemCandidates.map { elem -> wrapContent(slot.valueType, content, elem) }
        val containers = wrapped.filterIsInstance<Wrapped.Ready>().map { it.value }
        if (containers.isEmpty()) {
            return fallbackWhenUninstantiable && wrapped.any { it is Wrapped.Unconstructible }
        }
        return anyLostInRoundTrip(slot, containers)
    }

    /**
     * Whether [slot] loses `null` under [nullHandling] ([Node.NullHandling.SKIP] or [Node.NullHandling.AS_EMPTY])
     * across a [StateJson.mapper] round trip of [Slot.ownerType]. When [fallbackWhenUninstantiable] is `true`,
     * an uninstantiable owner still refuses [Node.NullHandling.AS_EMPTY] on a nullable slot.
     */
    fun losesNull(
        slot: Slot,
        nullHandling: Node.NullHandling,
        fallbackWhenUninstantiable: Boolean = true,
    ): Boolean {
        if (!slot.nullable || nullHandling == Node.NullHandling.SET) return false
        val baseline = slot.baseline()
        if (baseline == null) return fallbackWhenUninstantiable && nullHandling == Node.NullHandling.AS_EMPTY
        return lostInRoundTrip(slot, null, baselineRoundTripsJson(slot.ownerType, baseline))
    }

    /**
     * Whether [slot] loses a `null` container element or map value under [contentNullHandling]
     * (`@JsonSetter(contentNulls = SKIP / AS_EMPTY)`) across a [StateJson.mapper] round trip (#9320, #9405).
     * When [fallbackWhenUninstantiable] is `true`, a container type that cannot be constructed for probing fails
     * closed rather than silently passing.
     */
    fun losesContentNull(
        slot: Slot,
        contentNullHandling: Node.NullHandling,
        fallbackWhenUninstantiable: Boolean = true,
    ): Boolean {
        if (contentNullHandling == Node.NullHandling.SET) return false
        val content = contentDescriptorOf(slot) ?: return false
        if (!content.nullable) return false
        val container = when (val wrapped = wrapContent(slot.valueType, content, null)) {
            is Wrapped.Ready -> wrapped.value
            Wrapped.Rejected -> return false
            Wrapped.Unconstructible -> return fallbackWhenUninstantiable
        }
        val baseline = slot.baseline()
        if (baseline == null) return fallbackWhenUninstantiable && contentNullHandling == Node.NullHandling.AS_EMPTY
        return lostInRoundTrip(slot, container, baselineRoundTripsJson(slot.ownerType, baseline))
    }

    /** The empty and the zero value of [type], as `@JsonInclude(NON_DEFAULT)` takes them, in a value class of it too. */
    fun defaultsOf(type: JavaType): List<Any> =
        suppressedValuesOf(type, nullable = false, Node.Suppressed.DEFAULT).filterNotNull()

    /**
     * A container of [slot]'s type for each value [itemsOf] gives of what it contains, asked with that one's type and
     * whether it may be null: each value with what it is called, and the container that holds it alone. None where the
     * slot holds no container, or its container takes no such value.
     */
    fun contentsOf(
        slot: Slot,
        itemsOf: (JavaType, Boolean) -> List<Pair<String, Any?>>,
    ): List<Triple<String, Any?, Any>> {
        val content = contentDescriptorOf(slot) ?: return emptyList()
        return itemsOf(content.type, content.nullable).mapNotNull { (kind, item) ->
            (wrapContent(slot.valueType, content, item) as? Wrapped.Ready)?.let { Triple(kind, item, it.value) }
        }
    }

    private fun suppressedValuesOf(
        type: JavaType,
        nullable: Boolean,
        suppressed: Node.Suppressed,
        depth: Int = 0,
    ): List<Any?> {
        if (depth > MAX_VALUE_DEPTH) return emptyList()
        val raw = type.rawClass
        return buildList {
            when (suppressed) {
                Node.Suppressed.NULL -> if (nullable) add(null)
                Node.Suppressed.ABSENT -> {
                    if (nullable) add(null)
                    absentValueOf(raw)?.let(::add)
                }
                Node.Suppressed.EMPTY -> {
                    if (nullable) add(null)
                    emptyValueOf(type)?.let(::add)
                }
                Node.Suppressed.DEFAULT -> {
                    if (nullable) add(null)
                    defaultValueOf(type)?.let(::add)
                }
                Node.Suppressed.NEVER, Node.Suppressed.CUSTOM -> return emptyList()
            }
            if (raw != KotlinDuration::class.java) {
                addAll(valueClassCandidates(type, suppressed, depth))
            }
        }
    }

    private fun valueClassCandidates(type: JavaType, suppressed: Node.Suppressed, depth: Int): List<Any> {
        val raw = type.rawClass
        if (!raw.isAnnotationPresent(Metadata::class.java) || attempt { raw.kotlin.isValue } != true) return emptyList()
        val param = attempt { raw.kotlin.primaryConstructor }?.parameters?.singleOrNull() ?: return emptyList()
        val innerType = StateSnapshotProbe.resolveKType(param.type, type.bindings) ?: return emptyList()
        val ctor = raw.kotlin.primaryConstructor!!
        return suppressedValuesOf(innerType, param.type.isMarkedNullable, suppressed, depth + 1).mapNotNull { inner ->
            attempt {
                ctor.isAccessible = true
                ctor.call(inner)
            }
        }
    }

    private fun contentDescriptorOf(slot: Slot): ContentDescriptor? {
        val type = slot.valueType
        val raw = type.rawClass
        return when {
            type.isMapLikeType -> ContentDescriptor(
                ContentKind.MAP,
                type.contentType,
                contentNullableOf(slot, type.contentType, argIndex = 1, Map::class),
            )
            raw.isArray -> {
                val nullable = !raw.componentType.isPrimitive &&
                    (slot.kotlinType == null || kotlinArgNullable(slot.kotlinType, 0, null))
                ContentDescriptor(ContentKind.ARRAY, type.contentType, nullable)
            }
            Collection::class.java.isAssignableFrom(raw) || raw == Iterable::class.java -> {
                val elemType = type.contentType
                    ?: type.findTypeParameters(Iterable::class.java).firstOrNull()
                    ?: StateJson.mapper.constructType(Any::class.java)
                ContentDescriptor(
                    ContentKind.COLLECTION,
                    elemType,
                    contentNullableOf(slot, elemType, argIndex = 0, Iterable::class),
                )
            }
            raw == Optional::class.java -> ContentDescriptor(
                ContentKind.OPTIONAL,
                type.referencedType,
                nullable = false,
            )
            raw == AtomicReference::class.java -> ContentDescriptor(
                ContentKind.ATOMIC_REFERENCE,
                type.referencedType,
                contentNullableOf(slot, type.referencedType, argIndex = 0, AtomicReference::class),
            )
            else -> null
        }
    }

    private fun contentNullableOf(
        slot: Slot,
        contentType: JavaType,
        argIndex: Int,
        baseClass: KClass<*>,
    ): Boolean {
        val kotlinType = slot.kotlinType ?: return !contentType.rawClass.isPrimitive
        return kotlinArgNullable(kotlinType, argIndex, baseClass)
    }

    private fun kotlinArgNullable(kotlinType: KType, argIndex: Int, baseClass: KClass<*>?): Boolean {
        val direct = kotlinType.arguments.getOrNull(argIndex)?.type
        if (direct != null) return direct.isMarkedNullable
        if (baseClass == null) return false
        return resolveSuperTypeArg(kotlinType, baseClass, argIndex)?.isMarkedNullable == true
    }

    private fun resolveSuperTypeArg(type: KType, target: KClass<*>, argIndex: Int): KType? {
        var current: KType? = type
        var subst = emptyMap<KTypeParameter, KType?>()
        repeat(MAX_SUPER_DEPTH) {
            val kClass = current?.classifier as? KClass<*> ?: return null
            val resolvedArgs = current.arguments.map { proj ->
                val t = proj.type
                (t?.classifier as? KTypeParameter)?.let { subst[it] } ?: t
            }
            if (kClass == target) return resolvedArgs.getOrNull(argIndex)
            subst = kClass.typeParameters.zip(resolvedArgs).toMap()
            current = kClass.supertypes.firstOrNull { st ->
                val c = st.classifier as? KClass<*>
                c != null && target.java.isAssignableFrom(c.java)
            }
        }
        return null
    }

    @Suppress("UNCHECKED_CAST")
    private fun wrapContent(containerType: JavaType, content: ContentDescriptor, elem: Any?): Wrapped =
        when (content.kind) {
            ContentKind.MAP -> {
                val map = StateSnapshotProbe.newEmptyContainer(containerType) as? MutableMap<Any?, Any?>
                    ?: return Wrapped.Unconstructible
                val key = StateSnapshotProbe.mapKeyFor(containerType.keyType)
                ProbeContainers.tryMutate {
                    map[key] = elem
                    map
                }?.let(Wrapped::Ready) ?: Wrapped.Rejected
            }
            ContentKind.COLLECTION -> {
                val collection = StateSnapshotProbe.newEmptyContainer(containerType) as? MutableCollection<Any?>
                    ?: return Wrapped.Unconstructible
                ProbeContainers.tryMutate {
                    collection.add(elem)
                    collection
                }?.let(Wrapped::Ready) ?: Wrapped.Rejected
            }
            ContentKind.ARRAY -> Wrapped.Ready(
                JvmArray.newInstance(containerType.rawClass.componentType, 1).also { JvmArray.set(it, 0, elem) },
            )
            ContentKind.OPTIONAL -> Wrapped.Ready(Optional.of(elem!!))
            ContentKind.ATOMIC_REFERENCE -> Wrapped.Ready(AtomicReference<Any?>(elem))
        }

    private fun anyLostInRoundTrip(slot: Slot, candidates: List<Any?>): Boolean {
        var baselineJson: String? = null
        var baselineResolved = false
        return candidates.any { candidate ->
            if (!baselineResolved) {
                val instance = slot.baseline() ?: return false
                baselineJson = baselineRoundTripsJson(slot.ownerType, instance)
                baselineResolved = true
            }
            lostInRoundTrip(slot, candidate, baselineJson)
        }
    }

    private fun baselineRoundTripsJson(ownerType: JavaType, instance: Any): String? = attempt {
        val json = StateJson.mapper.writerFor(ownerType).writeValueAsString(instance)
        StateJson.mapper.readerFor(ownerType).readValue<Any>(json)
        json
    }

    private fun lostInRoundTrip(slot: Slot, candidate: Any?, baselineJson: String?): Boolean {
        val instance = attempt { slot.make(candidate) } ?: return false
        val json = attempt { StateJson.mapper.writerFor(slot.ownerType).writeValueAsString(instance) } ?: return false
        val back = try {
            StateJson.mapper.readerFor(slot.ownerType).readValue<Any>(json)
        } catch (failure: JacksonException) {
            return baselineJson != null &&
                !domainRejectedWrittenCandidate(slot.ownerType, failure, baselineJson, json, candidate)
        }
        return try {
            // What the instance holds once built/assigned: a setter or init may store another value than given.
            !StateSnapshotProbe.valuesEqual(slot.read(back), slot.read(instance))
        } catch (_: UninitializedPropertyAccessException) {
            true
        } catch (error: InvocationTargetException) {
            if (StateSnapshotProbe.isUninitializedProperty(error)) true else throw error
        }
    }

    /**
     * Whether [failure] came from domain code (a creator's `init`, a guarded setter, or a converter) rejecting a
     * reflection-forced candidate that [candidateJson] actually carried, rather than a property or container entry
     * omitted from [baselineJson] or a Jackson binding/input error (#9290, #11565).
     */
    private fun domainRejectedWrittenCandidate(
        ownerType: JavaType,
        failure: JacksonException,
        baselineJson: String,
        candidateJson: String,
        candidate: Any?,
    ): Boolean {
        if (failure is MismatchedInputException) return false
        val cause = failure.cause ?: return false
        if (cause is JacksonException) return false
        return !omittedFrom(ownerType, baselineJson, candidateJson, candidate)
    }

    private fun omittedFrom(
        ownerType: JavaType,
        baselineJson: String,
        candidateJson: String,
        candidate: Any?,
    ): Boolean {
        val base = objectNodeOf(ownerType, StateJson.mapper.readTree(baselineJson)) ?: return false
        val cand = objectNodeOf(ownerType, StateJson.mapper.readTree(candidateJson)) ?: return false
        if (base.propertyNames().any { !cand.has(it) }) return true
        val expectedEntries = (candidate as? Map<*, *>)?.size?.takeIf { it > 0 } ?: return false
        return cand.propertyNames().any { name ->
            val node = cand.get(name)
            node.isObject && node != base.get(name) && node.size() < expectedEntries
        }
    }

    /**
     * The object that holds the members of an [ownerType] written as [root], out of the wrapper its type id may put
     * around it. Only the type tells a wrapper object from an owner with a single member.
     */
    private fun objectNodeOf(ownerType: JavaType, root: JsonNode): JsonNode? {
        val typed = attempt { StateJson.mapper._serializationContext().findTypeSerializer(ownerType) }
        return when {
            typed?.typeInclusion == JsonTypeInfo.As.WRAPPER_OBJECT -> root.values().singleOrNull()
            root.isArray && root.size() == 2 -> root.get(1)
            else -> root
        }?.takeIf { it.isObject }
    }

    private fun absentValueOf(type: Class<*>): Any? = when (type) {
        Optional::class.java -> Optional.empty<Any>()
        OptionalInt::class.java -> OptionalInt.empty()
        OptionalLong::class.java -> OptionalLong.empty()
        OptionalDouble::class.java -> OptionalDouble.empty()
        AtomicReference::class.java -> AtomicReference<Any?>(null)
        else -> null
    }

    private fun emptyValueOf(type: JavaType): Any? = absentValueOf(type.rawClass) ?: when {
        type.rawClass == String::class.java -> ""
        type.rawClass.isArray -> JvmArray.newInstance(type.rawClass.componentType, 0)
        else -> StateSnapshotProbe.newEmptyContainer(type)
    }

    private val DEFAULT_VALUES: Map<Class<*>, () -> Any> = mapOf(
        Boolean::class.javaPrimitiveType!! to { false },
        Boolean::class.javaObjectType to { false },
        Byte::class.javaPrimitiveType!! to { 0.toByte() },
        Byte::class.javaObjectType to { 0.toByte() },
        Short::class.javaPrimitiveType!! to { 0.toShort() },
        Short::class.javaObjectType to { 0.toShort() },
        Int::class.javaPrimitiveType!! to { 0 },
        Int::class.javaObjectType to { 0 },
        Long::class.javaPrimitiveType!! to { 0L },
        Long::class.javaObjectType to { 0L },
        Float::class.javaPrimitiveType!! to { 0.0f },
        Float::class.javaObjectType to { 0.0f },
        Double::class.javaPrimitiveType!! to { 0.0 },
        Double::class.javaObjectType to { 0.0 },
        Char::class.javaPrimitiveType!! to { '\u0000' },
        Char::class.javaObjectType to { '\u0000' },
        BigInteger::class.java to { BigInteger.ZERO },
        BigDecimal::class.java to { BigDecimal.ZERO },
        Date::class.java to { Date(0L) },
        Duration::class.java to { Duration.ZERO },
        KotlinDuration::class.java to { KotlinDuration.ZERO },
    )

    private fun defaultValueOf(type: JavaType): Any? = emptyValueOf(type) ?: DEFAULT_VALUES[type.rawClass]?.invoke()

    /** Creates a [Slot] for a Kotlin mutable property [property] declared on [level] on [ownerType]. */
    @Suppress("UNCHECKED_CAST")
    fun kotlinSlot(ownerType: JavaType, level: Class<*>, property: KMutableProperty1<*, *>, field: Field): Slot {
        val mutable = property as KMutableProperty1<Any, Any?>
        val levelBindings = StateSnapshotProbe.bindingsOf(ownerType, level)
        val valueType = StateSnapshotProbe.resolveKType(property.returnType, levelBindings)
            ?: StateJson.mapper.constructType(field.type)
        return Slot(
            ownerType = ownerType,
            valueType = valueType,
            kotlinType = property.returnType,
            nullable = property.returnType.isMarkedNullable,
            read = { target ->
                mutable.isAccessible = true
                mutable.get(target)
            },
            make = { value ->
                StateSnapshotProbe.instantiate(ownerType)?.also { target ->
                    mutable.isAccessible = true
                    mutable.set(target, value)
                }
            },
        )
    }

    /** Creates a [Slot] for a Java non-final [field] declared on [level] on [ownerType]. */
    fun javaSlot(ownerType: JavaType, level: Class<*>, field: Field): Slot {
        val levelBindings: TypeBindings = StateSnapshotProbe.bindingsOf(ownerType, level)
        val valueType = StateJson.mapper.typeFactory.resolveMemberType(field.genericType, levelBindings)
        return Slot(
            ownerType = ownerType,
            valueType = valueType,
            kotlinType = null,
            nullable = !field.type.isPrimitive,
            read = { target ->
                field.isAccessible = true
                field.get(target)
            },
            make = { value ->
                StateSnapshotProbe.instantiate(ownerType)?.also { target ->
                    field.isAccessible = true
                    field.set(target, value)
                }
            },
        )
    }
}
