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

package me.ahoo.wow.manifest.tools

import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.type.TypeBindings
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.util.ArrayDeque
import java.util.Date
import java.util.EnumMap
import java.util.EnumSet
import java.util.LinkedList
import java.util.Objects
import java.util.Optional
import java.util.PriorityQueue
import java.util.TreeMap
import java.util.TreeSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.KParameter
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaField
import kotlin.time.Duration.Companion.seconds
import java.lang.reflect.Array as JvmArray
import kotlin.time.Duration as KotlinDuration

/**
 * Verifies whether an assignable state member survives a real [StateJson.mapper] snapshot round trip (#9213).
 *
 * Rather than guessing from Jackson descriptions whether a creator parameter, a setter of another name, an inherited
 * accessor pair, a Java getter/setter over an aliased field, or an `@JsonAnySetter` restores a private or renamed
 * member, this probe constructs an instance of the member's class where possible, assigns a distinct value to the
 * member, writes the instance with [StateJson.mapper] and reads it back:
 *
 * - `true` means the snapshot actually held the mutated value (zero false refusal).
 * - `false` means the instance round-tripped cleanly and the snapshot lost the mutated value.
 * - `null` means the class could not be instantiated, sampled distinctly, or round-tripped cleanly (indeterminate:
 *   the caller falls back only to provably-safe static checks).
 */
internal object StateSnapshotProbe {
    private const val MAX_DEPTH = 4
    private const val MAX_CAUSE_DEPTH = 16
    private const val SHIFT = 7
    private const val PROBE_KEY = "__wow_probe__"
    private const val PROBE_TEXT = "-wow-probe"

    /** An assignable member slot on [ownerType]: how to read/write it and its full resolved Kotlin/Java type. */
    class Slot(
        val ownerType: JavaType,
        val valueType: JavaType,
        val kotlinType: KType?,
        val memberBindings: TypeBindings,
        val nullable: Boolean,
        val read: (Any) -> Any?,
        val write: (Any, Any?) -> Unit,
    )

    /**
     * Tests whether [slot] survives a real [StateJson.mapper] snapshot round trip on a freshly constructed instance of
     * [Slot.ownerType]. Returns `true` if held, `false` if lost (including when reading back throws
     * [UninitializedPropertyAccessException] on an uninitialized `lateinit var`), or `null` if indeterminate.
     */
    @Suppress("TooGenericExceptionCaught")
    fun roundTrips(slot: Slot): Boolean? {
        val instance = instantiate(slot.ownerType) ?: return null
        val current = attempt { slot.read(instance) }
        val candidate = distinctValue(slot, current)
        val mutated: Any? = when {
            candidate != null && !valuesEqual(candidate, current) -> candidate
            slot.nullable && current != null -> null
            else -> return null
        }
        val back = attempt {
            slot.write(instance, mutated)
            val json = StateJson.mapper.writerFor(slot.ownerType).writeValueAsString(instance)
            StateJson.mapper.readerFor(slot.ownerType).readValue<Any>(json)
        } ?: return null
        return try {
            valuesEqual(slot.read(back), mutated)
        } catch (error: Exception) {
            if (isUninitializedProperty(error)) false else null
        }
    }

    /**
     * Whether [error] or any cause in its chain is [UninitializedPropertyAccessException] (`kotlin-reflect`'s
     * `KProperty1.get` invokes the getter reflectively and wraps it in [java.lang.reflect.InvocationTargetException]).
     */
    fun isUninitializedProperty(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH).any { it is UninitializedPropertyAccessException }

    /** Returns the Jackson [TypeBindings] for [level] within [ownerType]'s supertype hierarchy. */
    fun bindingsOf(ownerType: JavaType, level: Class<*>): TypeBindings =
        (ownerType.findSuperType(level) ?: ownerType).bindings

    /**
     * Resolves [type] against [bindings] (from the declaring supertype's Jackson [JavaType]) into a concrete
     * [JavaType], boxing primitives when [boxed] or nullable so generic arguments stay valid JVM reference types.
     */
    fun resolveKType(type: KType, bindings: TypeBindings, boxed: Boolean = false): JavaType? =
        when (val classifier = type.classifier) {
            is KTypeParameter -> bindings.findBoundType(classifier.name)
            is KClass<*> -> resolveKClassType(classifier, type, bindings, boxed)
            else -> null
        }

    private fun resolveKClassType(
        classifier: KClass<*>,
        type: KType,
        bindings: TypeBindings,
        boxed: Boolean,
    ): JavaType {
        val tf = StateJson.mapper.typeFactory
        val raw = if (boxed || type.isMarkedNullable) classifier.javaObjectType else classifier.java
        if (raw.isArray) {
            if (raw.componentType.isPrimitive) return tf.constructType(raw)
            val elemType = type.arguments.firstOrNull()?.type?.let { resolveKType(it, bindings, boxed = true) }
                ?: tf.constructType(raw.componentType)
            return tf.constructArrayType(elemType)
        }
        val resolvedArgs = type.arguments.map { arg ->
            arg.type?.let { resolveKType(it, bindings, boxed = true) } ?: tf.constructType(Any::class.java)
        }
        return if (resolvedArgs.isNotEmpty() && raw.typeParameters.size == resolvedArgs.size) {
            tf.constructParametricType(raw, *resolvedArgs.toTypedArray())
        } else {
            tf.constructType(raw)
        }
    }

    /** Generates a map key value suitable for a map whose key type is [type]. */
    fun mapKeyFor(type: JavaType?): Any {
        val keyType = type ?: return PROBE_KEY
        val raw = keyType.rawClass
        if (raw == String::class.java || raw == Any::class.java) return PROBE_KEY
        return distinctForJavaType(keyType, null, 0) ?: PROBE_KEY
    }

    private fun distinctValue(slot: Slot, current: Any?): Any? {
        val kotlinSample = slot.kotlinType?.let { distinctForKType(it, current, 0, slot.memberBindings) }
        if (kotlinSample != null && !valuesEqual(kotlinSample, current)) return kotlinSample
        val javaSample = distinctForJavaType(slot.valueType, current, 0)
        if (javaSample != null && !valuesEqual(javaSample, current)) return javaSample
        return null
    }

    private fun distinctForKType(type: KType, current: Any?, depth: Int, bindings: TypeBindings): Any? {
        if (depth > MAX_DEPTH) return null
        return when (val classifier = type.classifier) {
            is KTypeParameter -> bindings.findBoundType(classifier.name)
                ?.let { distinctForJavaType(it, current, depth) }
            is KClass<*> -> {
                val raw = classifier.java
                val resolved = resolveKClassType(classifier, type, bindings, boxed = false)
                distinctScalar(raw, current)
                    ?: distinctKotlinContainer(resolved, type, current, depth, bindings)
                    ?: distinctCustom(raw, current, depth, resolved.bindings)
            }
            else -> null
        }
    }

    private fun nextKotlinElem(
        elemType: KType?,
        currentElem: Any?,
        depth: Int,
        bindings: TypeBindings,
        allowEmptyFallback: Boolean,
    ): Any? {
        if (elemType == null) return distinctScalar(Any::class.java, currentElem)
        return distinctForKType(elemType, currentElem, depth, bindings)
            ?: if (allowEmptyFallback) null else distinctScalar(Any::class.java, currentElem)
    }

    private fun distinctKotlinContainer(
        resolved: JavaType,
        type: KType,
        current: Any?,
        depth: Int,
        bindings: TypeBindings,
    ): Any? {
        val raw = resolved.rawClass
        val args = type.arguments.map { it.type }
        val elemType = args.firstOrNull()
        return when {
            raw.isArray -> distinctArray(raw.componentType, current) { currentElem ->
                elemType?.let { distinctForKType(it, currentElem, depth + 1, bindings) }
                    ?: distinctForJavaType(StateJson.mapper.constructType(raw.componentType), currentElem, depth + 1)
            }
            raw == Optional::class.java -> {
                val nonEmpty = current is Optional<*> && current.isPresent
                distinctOptional(current) { currentElem ->
                    nextKotlinElem(elemType, currentElem, depth + 1, bindings, nonEmpty)
                }
            }
            Map::class.java.isAssignableFrom(raw) -> distinctKotlinMap(resolved, args, current, depth, bindings)
            Collection::class.java.isAssignableFrom(raw) || raw == Iterable::class.java -> {
                val nonEmpty = current is Collection<*> && current.isNotEmpty()
                distinctCollection(resolved, current) { currentElem ->
                    nextKotlinElem(elemType, currentElem, depth + 1, bindings, nonEmpty)
                }
            }
            else -> null
        }
    }

    private fun distinctKotlinMap(
        resolved: JavaType,
        args: List<KType?>,
        current: Any?,
        depth: Int,
        bindings: TypeBindings,
    ): Any? {
        val currentMap = current as? Map<*, *>
        val nonEmpty = currentMap != null && currentMap.isNotEmpty()
        val currentVal = currentMap?.entries?.firstOrNull()?.value
        val key = args.getOrNull(0)?.let { mapKeyForKType(it, depth + 1, bindings) } ?: PROBE_KEY
        val valType = args.getOrNull(1)
        val value = if (valType == null) {
            distinctScalar(Any::class.java, currentVal)
        } else {
            distinctForKType(valType, currentVal, depth + 1, bindings)
                ?: if (nonEmpty) null else distinctScalar(Any::class.java, currentVal)
        }
        return distinctMapResult(resolved, key, value, current, nonEmpty)
    }

    private fun mapKeyForKType(type: KType, depth: Int, bindings: TypeBindings): Any {
        if (type.classifier is KTypeParameter) {
            return mapKeyFor(bindings.findBoundType((type.classifier as KTypeParameter).name))
        }
        val raw = (type.classifier as? KClass<*>)?.java ?: return PROBE_KEY
        if (raw == String::class.java || raw == Any::class.java) return PROBE_KEY
        return distinctForKType(type, null, depth, bindings) ?: PROBE_KEY
    }

    private fun distinctForJavaType(type: JavaType, current: Any?, depth: Int): Any? {
        if (depth > MAX_DEPTH) return null
        val raw = type.rawClass
        return distinctScalar(raw, current)
            ?: distinctJavaContainer(type, current, depth)
            ?: distinctCustom(raw, current, depth, type.bindings)
    }

    private fun distinctJavaContainer(type: JavaType, current: Any?, depth: Int): Any? {
        val raw = type.rawClass
        return when {
            raw.isArray -> distinctArray(raw.componentType, current) { currentElem ->
                distinctForJavaType(type.contentType, currentElem, depth + 1)
            }
            raw == Optional::class.java -> {
                val nonEmpty = current is Optional<*> && current.isPresent
                distinctOptional(current) { currentElem ->
                    elementArg(type.referencedType, currentElem, depth + 1, nonEmpty)
                }
            }
            type.isMapLikeType -> {
                val currentMap = current as? Map<*, *>
                val nonEmpty = currentMap != null && currentMap.isNotEmpty()
                val key = mapKeyArg(type.keyType, depth + 1)
                val value = elementArg(type.contentType, currentMap?.entries?.firstOrNull()?.value, depth + 1, nonEmpty)
                distinctMapResult(type, key, value, current, nonEmpty)
            }
            Collection::class.java.isAssignableFrom(raw) || raw == Iterable::class.java -> {
                val elemType = type.contentType ?: type.findTypeParameters(Iterable::class.java).firstOrNull()
                val nonEmpty = current is Collection<*> && current.isNotEmpty()
                distinctCollection(type, current) { currentElem ->
                    elementArg(elemType, currentElem, depth + 1, nonEmpty)
                }
            }
            else -> null
        }
    }

    private fun distinctMapResult(containerType: JavaType, key: Any, value: Any?, current: Any?, nonEmpty: Boolean): Any? {
        val one = value?.let { populateMap(containerType, key, it) }
        if (one != null && !valuesEqual(one, current)) return one
        return if (nonEmpty) newEmptyContainer(containerType) else one
    }

    private fun distinctArray(componentType: Class<*>, current: Any?, elemOf: (Any?) -> Any?): Any? {
        val nonEmptyCurrent = current != null && current.javaClass.isArray && JvmArray.getLength(current) > 0
        val currentElem = if (nonEmptyCurrent) JvmArray.get(current, 0) else null
        val elem = elemOf(currentElem)
        if (elem != null) {
            val one = attempt { JvmArray.newInstance(componentType, 1).also { JvmArray.set(it, 0, elem) } }
            if (one != null && !valuesEqual(one, current)) return one
        }
        return if (nonEmptyCurrent) attempt { JvmArray.newInstance(componentType, 0) } else null
    }

    private fun distinctOptional(current: Any?, elemOf: (Any?) -> Any?): Any {
        val currentElem = (current as? Optional<*>)?.orElse(null)
        val elem = elemOf(currentElem)
        if (elem != null) {
            val present = Optional.of(elem)
            if (!valuesEqual(present, current)) return present
        }
        return Optional.empty<Any>()
    }

    private fun distinctCollection(containerType: JavaType, current: Any?, elemOf: (Any?) -> Any?): Any? {
        val currentElem = (current as? Iterable<*>)?.firstOrNull()
        val one = elemOf(currentElem)?.let { populateCollection(containerType, it) }
        if (one != null && !valuesEqual(one, current)) return one
        return if (current is Collection<*> && current.isNotEmpty()) newEmptyContainer(containerType) else one
    }

    @Suppress("UNCHECKED_CAST")
    private fun populateCollection(containerType: JavaType, elem: Any): Any? {
        val container = newEmptyContainer(containerType) as? MutableCollection<Any?> ?: return null
        return container.takeIf { attempt { it.add(elem) } != null }
    }

    @Suppress("UNCHECKED_CAST")
    private fun populateMap(containerType: JavaType, key: Any, value: Any): Any? {
        val container = newEmptyContainer(containerType) as? MutableMap<Any?, Any?> ?: return null
        return container.takeIf { attempt { it[key] = value } != null }
    }

    /**
     * Constructs an empty container assignable to [type], including enum-keyed [EnumMap] and [EnumSet] whose key or
     * element enum class comes from [type]'s type arguments (#9405), falling back to [newEmptyContainer] on the raw
     * class.
     */
    fun newEmptyContainer(type: JavaType): Any? {
        val raw = type.rawClass
        if (raw == EnumMap::class.java) {
            val keyClass = type.keyType.rawClass
            if (!keyClass.isEnum) return null
            return newEnumMap<Nothing>(keyClass)
        }
        if (EnumSet::class.java.isAssignableFrom(raw)) {
            val elemClass = type.contentType.rawClass
            if (!elemClass.isEnum) return null
            return newEnumSet<Nothing>(elemClass)
        }
        return newEmptyContainer(raw)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <E : Enum<E>> newEnumMap(keyClass: Class<*>): EnumMap<E, Any?> = EnumMap(keyClass as Class<E>)

    @Suppress("UNCHECKED_CAST")
    private fun <E : Enum<E>> newEnumSet(elemClass: Class<*>): EnumSet<E> = EnumSet.noneOf(elemClass as Class<E>)

    /**
     * Constructs an empty container assignable to [type] (concrete JVM `Collection`/`Map` via its no-arg constructor,
     * or a standard concrete implementation matching subinterfaces such as `SortedSet`, `Queue`/`Deque`, `SortedMap`,
     * `ConcurrentMap`, `List`, `Set`, `Map`). Returns `null` if [type] is not a supported container type.
     */
    fun newEmptyContainer(type: Class<*>): Any? {
        val isCollection = Collection::class.java.isAssignableFrom(type)
        val isMap = Map::class.java.isAssignableFrom(type)
        val isIterable = Iterable::class.java.isAssignableFrom(type)
        if (!isCollection && !isMap && !isIterable) return null
        if (!type.isInterface && !Modifier.isAbstract(type.modifiers)) {
            attempt { type.getDeclaredConstructor().apply { isAccessible = true }.newInstance() }
                ?.takeIf(type::isInstance)
                ?.let { return it }
        }
        val fallbacks: List<() -> Any> = when {
            isMap -> listOf(
                { LinkedHashMap<Any?, Any?>() },
                { TreeMap<Any?, Any?>() },
                { ConcurrentHashMap<Any?, Any?>() },
                { ConcurrentSkipListMap<Any?, Any?>() },
            )
            else -> listOf(
                { ArrayList<Any?>() },
                { LinkedHashSet<Any?>() },
                { TreeSet<Any?>() },
                { ArrayDeque<Any?>() },
                { LinkedList<Any?>() },
                { PriorityQueue<Any?>() },
                { LinkedBlockingDeque<Any?>() },
            )
        }
        return fallbacks.firstNotNullOfOrNull { create -> create().takeIf(type::isInstance) }
    }

    private fun elementArg(type: JavaType?, current: Any?, depth: Int, allowEmptyFallback: Boolean): Any? {
        val fallback = distinctScalar(Any::class.java, current)
        if (type == null || type.rawClass == Any::class.java) return fallback
        return distinctForJavaType(type, current, depth) ?: if (allowEmptyFallback) null else fallback
    }

    private fun mapKeyArg(type: JavaType?, depth: Int): Any {
        val raw = type?.rawClass ?: return PROBE_KEY
        if (raw == String::class.java || raw == Any::class.java) return PROBE_KEY
        return distinctForJavaType(type, null, depth) ?: PROBE_KEY
    }

    private val SCALAR_GENERATORS: Map<Class<*>, (Any?) -> Any> = mapOf(
        String::class.java to { current -> "${current ?: ""}$PROBE_TEXT" },
        Any::class.java to { current -> if (current == PROBE_TEXT) "$PROBE_TEXT-2" else PROBE_TEXT },
        Boolean::class.javaPrimitiveType!! to { current -> !((current as? Boolean) ?: false) },
        Boolean::class.javaObjectType to { current -> !((current as? Boolean) ?: false) },
        Int::class.javaPrimitiveType!! to { current -> ((current as? Int) ?: 0) + SHIFT },
        Int::class.javaObjectType to { current -> ((current as? Int) ?: 0) + SHIFT },
        Long::class.javaPrimitiveType!! to { current -> ((current as? Long) ?: 0L) + SHIFT },
        Long::class.javaObjectType to { current -> ((current as? Long) ?: 0L) + SHIFT },
        Double::class.javaPrimitiveType!! to { current -> ((current as? Double) ?: 0.0) + SHIFT },
        Double::class.javaObjectType to { current -> ((current as? Double) ?: 0.0) + SHIFT },
        Float::class.javaPrimitiveType!! to { current -> ((current as? Float) ?: 0.0f) + SHIFT },
        Float::class.javaObjectType to { current -> ((current as? Float) ?: 0.0f) + SHIFT },
        Short::class.javaPrimitiveType!! to { current -> (((current as? Short)?.toInt() ?: 0) + SHIFT).toShort() },
        Short::class.javaObjectType to { current -> (((current as? Short)?.toInt() ?: 0) + SHIFT).toShort() },
        Byte::class.javaPrimitiveType!! to { current -> (((current as? Byte)?.toInt() ?: 0) + SHIFT).toByte() },
        Byte::class.javaObjectType to { current -> (((current as? Byte)?.toInt() ?: 0) + SHIFT).toByte() },
        Char::class.javaPrimitiveType!! to { current -> if (current == 'a') 'b' else 'a' },
        Char::class.javaObjectType to { current -> if (current == 'a') 'b' else 'a' },
        BigDecimal::class.java to { current -> ((current as? BigDecimal) ?: BigDecimal.ZERO).add(BigDecimal.ONE) },
        BigInteger::class.java to { current -> ((current as? BigInteger) ?: BigInteger.ZERO).add(BigInteger.ONE) },
        UUID::class.java to { current -> if (current == UUID(0L, 1L)) UUID(0L, 2L) else UUID(0L, 1L) },
        Instant::class.java to { current ->
            val first = Instant.ofEpochSecond(1)
            if (current == first) Instant.ofEpochSecond(2) else first
        },
        LocalDate::class.java to { current ->
            val first = LocalDate.ofEpochDay(1)
            if (current == first) LocalDate.ofEpochDay(2) else first
        },
        LocalDateTime::class.java to { current ->
            val first = LocalDateTime.of(2025, 1, 2, 3, 4)
            if (current == first) LocalDateTime.of(2025, 1, 3, 3, 4) else first
        },
        OffsetDateTime::class.java to { current ->
            val first = OffsetDateTime.parse("2025-01-02T03:04:05Z")
            if (current == first) OffsetDateTime.parse("2025-01-03T03:04:05Z") else first
        },
        ZonedDateTime::class.java to { current ->
            val first = ZonedDateTime.parse("2025-01-02T03:04:05Z")
            if (current == first) ZonedDateTime.parse("2025-01-03T03:04:05Z") else first
        },
        Date::class.java to { current ->
            val first = Date(1000L)
            if (current == first) Date(2000L) else first
        },
        Duration::class.java to { current -> ((current as? Duration) ?: Duration.ZERO).plusSeconds(1) },
        KotlinDuration::class.java to { current -> ((current as? KotlinDuration) ?: KotlinDuration.ZERO) + 1.seconds },
    )

    private fun distinctScalar(raw: Class<*>, current: Any?): Any? = SCALAR_GENERATORS[raw]?.invoke(current)

    private fun distinctCustom(raw: Class<*>, current: Any?, depth: Int, bindings: TypeBindings): Any? {
        if (raw.isEnum) return raw.enumConstants?.firstOrNull { it != current }
        if (raw.isInterface || Modifier.isAbstract(raw.modifiers)) return null
        if (!raw.isAnnotationPresent(Metadata::class.java)) return null
        val ctor = attempt { raw.kotlin.primaryConstructor } ?: return null
        if (ctor.parameters.isEmpty()) return null
        val propertiesByName = if (current != null && raw.isInstance(current)) {
            attempt { raw.kotlin.memberProperties.associateBy { it.name } }.orEmpty()
        } else {
            emptyMap()
        }
        return attempt {
            ctor.isAccessible = true
            val args = ctor.parameters.map { param ->
                val currentParam = param.name?.let { propertiesByName[it] }?.let { prop ->
                    attempt {
                        prop.isAccessible = true
                        prop.getter.call(current)
                    }
                }
                distinctForKType(param.type, currentParam, depth + 1, bindings)
                    ?: currentParam
                    ?: if (param.type.isMarkedNullable) null else return null
            }
            ctor.call(*args.toTypedArray())
        }
    }

    /**
     * Constructs a baseline instance of [type] with non-empty, non-default sample arguments for any required Kotlin
     * constructor parameters and initializes uninitialized Kotlin `lateinit var`s so it serializes cleanly.
     */
    fun instantiate(type: JavaType, depth: Int = 0): Any? {
        if (depth > MAX_DEPTH) return null
        val raw = type.rawClass
        if (raw.isInterface || Modifier.isAbstract(raw.modifiers) || raw.isEnum) return null
        val created = attempt { StateJson.mapper.readerFor(type).readValue<Any>("{}") }
            ?: instantiateKotlin(type, depth)
            ?: instantiateJava(raw)
            ?: return null
        initializeLateinitVars(created, type, depth)
        return created
    }

    private fun instantiateKotlin(type: JavaType, depth: Int): Any? {
        val raw = type.rawClass
        if (!raw.isAnnotationPresent(Metadata::class.java)) return null
        val ctor = attempt { raw.kotlin.primaryConstructor } ?: return null
        return attempt {
            ctor.isAccessible = true
            val args = HashMap<KParameter, Any?>()
            for (param in ctor.parameters) {
                if (param.isOptional) continue
                val resolved = resolveKType(param.type, type.bindings)
                val value = distinctForKType(param.type, null, depth + 1, type.bindings)
                    ?: resolved?.let { instantiate(it, depth + 1) }
                    ?: if (param.type.isMarkedNullable) null else return null
                args[param] = value
            }
            ctor.callBy(args)
        }
    }

    private fun instantiateJava(type: Class<*>): Any? = attempt {
        type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    }

    @Suppress("UNCHECKED_CAST")
    private fun initializeLateinitVars(instance: Any, ownerType: JavaType, depth: Int) {
        generateSequence<Class<*>>(instance.javaClass) { it.superclass }
            .takeWhile { type -> WrittenShapes.UNWALKED_PACKAGES.none { type.name.startsWith(it) } }
            .filter { it.isAnnotationPresent(Metadata::class.java) }
            .forEach { level ->
                val levelBindings = bindingsOf(ownerType, level)
                level.kotlin.declaredMemberProperties
                    .filterIsInstance<KMutableProperty1<Any, Any?>>()
                    .filter { it.isLateinit }
                    .forEach { property ->
                        val field = attempt { property.javaField } ?: return@forEach
                        attempt {
                            field.isAccessible = true
                            if (field.get(instance) == null) {
                                val resolved = resolveKType(property.returnType, levelBindings)
                                val sample = distinctForKType(property.returnType, null, depth + 1, levelBindings)
                                    ?: resolved?.let { instantiate(it, depth + 1) }
                                sample?.let { value ->
                                    property.isAccessible = true
                                    property.set(instance, value)
                                }
                            }
                        }
                    }
            }
    }

    fun valuesEqual(actual: Any?, expected: Any?): Boolean = when {
        actual === expected -> true
        actual == null || expected == null -> false
        actual is AtomicReference<*> && expected is AtomicReference<*> -> valuesEqual(actual.get(), expected.get())
        actual is Optional<*> && expected is Optional<*> -> optionalEquals(actual, expected)
        actual.javaClass.isArray && expected.javaClass.isArray -> arrayEquals(actual, expected)
        else -> containerEquals(actual, expected)
            ?: if (usesIdentityEquals(actual, expected)) jsonEqual(actual, expected) else Objects.equals(actual, expected)
    }

    private fun optionalEquals(actual: Optional<*>, expected: Optional<*>): Boolean =
        actual.isPresent == expected.isPresent && (!actual.isPresent || valuesEqual(actual.get(), expected.get()))

    private fun containerEquals(actual: Any, expected: Any): Boolean? = when {
        actual is List<*> && expected is List<*> ->
            actual.size == expected.size && actual.indices.all { valuesEqual(actual[it], expected[it]) }
        actual is Set<*> && expected is Set<*> -> setEquals(actual, expected)
        actual is Map<*, *> && expected is Map<*, *> ->
            actual.size == expected.size && expected.entries.all { (k, v) -> k in actual && valuesEqual(actual[k], v) }
        actual is Collection<*> && expected is Collection<*> -> collectionEquals(actual, expected)
        else -> null
    }

    private fun collectionEquals(actual: Collection<*>, expected: Collection<*>): Boolean {
        if (actual.size != expected.size) return false
        val left = actual.iterator()
        val right = expected.iterator()
        while (left.hasNext() && right.hasNext()) {
            if (!valuesEqual(left.next(), right.next())) return false
        }
        return !left.hasNext() && !right.hasNext()
    }

    private fun setEquals(actual: Set<*>, expected: Set<*>): Boolean =
        actual.size == expected.size && expected.all { exp -> actual.any { act -> valuesEqual(act, exp) } }

    private fun usesIdentityEquals(actual: Any, expected: Any): Boolean =
        actual.javaClass == expected.javaClass &&
            attempt { actual.javaClass.getMethod("equals", Any::class.java).declaringClass == Any::class.java } == true

    private fun jsonEqual(actual: Any, expected: Any): Boolean = attempt {
        val actualTree = StateJson.mapper.valueToTree<JsonNode>(actual)
        val expectedTree = StateJson.mapper.valueToTree<JsonNode>(expected)
        actualTree == expectedTree && !actualTree.isNull && !actualTree.isMissingNode &&
            (!actualTree.isObject || !actualTree.isEmpty)
    } == true

    private fun arrayEquals(a: Any, b: Any): Boolean {
        val len = JvmArray.getLength(a)
        if (len != JvmArray.getLength(b)) return false
        return (0 until len).all { index -> valuesEqual(JvmArray.get(a, index), JvmArray.get(b, index)) }
    }

    /** Creates a [Slot] for a Kotlin mutable property [property] declared on [level], backed by [field], on [ownerType]. */
    @Suppress("UNCHECKED_CAST")
    fun kotlinSlot(ownerType: JavaType, level: Class<*>, property: KMutableProperty1<*, *>, field: Field): Slot {
        val mutable = property as KMutableProperty1<Any, Any?>
        val levelBindings = bindingsOf(ownerType, level)
        val valueType = resolveKType(property.returnType, levelBindings) ?: StateJson.mapper.constructType(field.type)
        return Slot(
            ownerType = ownerType,
            valueType = valueType,
            kotlinType = property.returnType,
            memberBindings = levelBindings,
            nullable = property.returnType.isMarkedNullable,
            read = { target ->
                mutable.isAccessible = true
                mutable.get(target)
            },
            write = { target, value ->
                mutable.isAccessible = true
                mutable.set(target, value)
            },
        )
    }

    /** Creates a [Slot] for a Java non-final [field] declared on [level] on [ownerType]. */
    fun javaSlot(ownerType: JavaType, level: Class<*>, field: Field): Slot {
        val levelBindings = bindingsOf(ownerType, level)
        val valueType = StateJson.mapper.typeFactory.resolveMemberType(field.genericType, levelBindings)
        return Slot(
            ownerType = ownerType,
            valueType = valueType,
            kotlinType = null,
            memberBindings = levelBindings,
            nullable = !field.type.isPrimitive,
            read = { target ->
                field.isAccessible = true
                field.get(target)
            },
            write = { target, value ->
                field.isAccessible = true
                field.set(target, value)
            },
        )
    }
}
