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
import tools.jackson.databind.JsonNode
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.util.ArrayDeque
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
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaField
import java.lang.reflect.Array as JvmArray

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

    /** An assignable member slot on [ownerType]: how to read/write it and its full Kotlin/Java type. */
    class Slot(
        val ownerType: Class<*>,
        val rawType: Class<*>,
        val kotlinType: KType?,
        val genericType: Type,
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
        val mutated = distinctValue(slot, current) ?: return null
        if (valuesEqual(mutated, current)) return null
        val back = attempt {
            slot.write(instance, mutated)
            val json = StateJson.mapper.writeValueAsString(instance)
            StateJson.mapper.readValue(json, slot.ownerType)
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

    private fun distinctValue(slot: Slot, current: Any?): Any? {
        val kotlinSample = slot.kotlinType?.let { distinctForKType(it, current, 0) }
        if (kotlinSample != null && !valuesEqual(kotlinSample, current)) return kotlinSample
        val javaSample = distinctForType(slot.rawType, slot.genericType, current, 0)
        if (javaSample != null && !valuesEqual(javaSample, current)) return javaSample
        return null
    }

    private fun distinctForKType(type: KType, current: Any?, depth: Int): Any? {
        if (depth > MAX_DEPTH) return null
        val classifier = type.classifier as? KClass<*> ?: return null
        val raw = classifier.java
        return distinctScalar(raw, current)
            ?: distinctKotlinContainer(raw, type, depth)
            ?: distinctCustom(raw, current, depth)
    }

    private fun distinctKotlinContainer(raw: Class<*>, type: KType, depth: Int): Any? {
        val args = type.arguments.map { it.type }
        val firstElem = { args.firstOrNull()?.let { distinctForKType(it, null, depth + 1) } ?: PROBE_TEXT }
        return when {
            raw.isArray -> {
                val elem = args.firstOrNull()?.let { distinctForKType(it, null, depth + 1) }
                    ?: distinctForType(raw.componentType, raw.componentType, null, depth + 1)
                    ?: return null
                attempt { JvmArray.newInstance(raw.componentType, 1).also { JvmArray.set(it, 0, elem) } }
            }
            raw == Optional::class.java -> Optional.of(firstElem())
            Map::class.java.isAssignableFrom(raw) -> distinctKotlinMap(raw, args, depth)
            Collection::class.java.isAssignableFrom(raw) || raw == Iterable::class.java ->
                populateCollection(raw, firstElem())
            else -> null
        }
    }

    private fun distinctKotlinMap(raw: Class<*>, args: List<KType?>, depth: Int): Any? {
        val key = args.getOrNull(0)?.let { mapKeyForKType(it, depth + 1) } ?: PROBE_KEY
        val value = args.getOrNull(1)?.let { distinctForKType(it, null, depth + 1) } ?: PROBE_TEXT
        return populateMap(raw, key, value)
    }

    private fun mapKeyForKType(type: KType, depth: Int): Any {
        val raw = (type.classifier as? KClass<*>)?.java ?: return PROBE_KEY
        if (raw == String::class.java || raw == Any::class.java) return PROBE_KEY
        return distinctForKType(type, null, depth) ?: PROBE_KEY
    }

    private fun distinctForType(raw: Class<*>, generic: Type, current: Any?, depth: Int): Any? {
        if (depth > MAX_DEPTH) return null
        return distinctScalar(raw, current)
            ?: distinctJavaContainer(raw, generic, depth)
            ?: distinctCustom(raw, current, depth)
    }

    private fun distinctJavaContainer(raw: Class<*>, generic: Type, depth: Int): Any? {
        val typeArgs = (generic as? ParameterizedType)?.actualTypeArguments.orEmpty()
        return when {
            raw.isArray -> {
                val elem = distinctForType(raw.componentType, raw.componentType, null, depth + 1) ?: return null
                attempt { JvmArray.newInstance(raw.componentType, 1).also { JvmArray.set(it, 0, elem) } }
            }
            raw == Optional::class.java -> Optional.of(elementArg(typeArgs.firstOrNull(), depth + 1))
            Map::class.java.isAssignableFrom(raw) -> {
                val key = mapKeyArg(typeArgs.getOrNull(0), depth + 1)
                val value = elementArg(typeArgs.getOrNull(1), depth + 1)
                populateMap(raw, key, value)
            }
            Collection::class.java.isAssignableFrom(raw) || raw == Iterable::class.java ->
                populateCollection(raw, elementArg(typeArgs.firstOrNull(), depth + 1))
            else -> null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun populateCollection(raw: Class<*>, elem: Any): Any? {
        val container = newEmptyContainer(raw) as? MutableCollection<Any?> ?: return null
        return container.takeIf { attempt { it.add(elem) } != null }
    }

    @Suppress("UNCHECKED_CAST")
    private fun populateMap(raw: Class<*>, key: Any, value: Any): Any? {
        val container = newEmptyContainer(raw) as? MutableMap<Any?, Any?> ?: return null
        return container.takeIf { attempt { it[key] = value } != null }
    }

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

    private fun elementArg(type: Type?, depth: Int): Any {
        val raw = rawClassOf(type) ?: return PROBE_TEXT
        if (raw == Any::class.java) return PROBE_TEXT
        return distinctForType(raw, type ?: raw, null, depth) ?: PROBE_TEXT
    }

    private fun mapKeyArg(type: Type?, depth: Int): Any {
        val raw = rawClassOf(type) ?: return PROBE_KEY
        if (raw == String::class.java || raw == Any::class.java) return PROBE_KEY
        return distinctForType(raw, type ?: raw, null, depth) ?: PROBE_KEY
    }

    private fun rawClassOf(type: Type?): Class<*>? = when (type) {
        is Class<*> -> type
        is ParameterizedType -> type.rawType as? Class<*>
        else -> null
    }

    private val SCALAR_GENERATORS: Map<Class<*>, (Any?) -> Any> = mapOf(
        String::class.java to { current -> "${current ?: ""}$PROBE_TEXT" },
        Any::class.java to { _ -> PROBE_TEXT },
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
        LocalDateTime::class.java to { _ -> LocalDateTime.of(2025, 1, 2, 3, 4) },
        OffsetDateTime::class.java to { _ -> OffsetDateTime.parse("2025-01-02T03:04:05Z") },
        ZonedDateTime::class.java to { _ -> ZonedDateTime.parse("2025-01-02T03:04:05Z") },
        Duration::class.java to { current -> ((current as? Duration) ?: Duration.ZERO).plusSeconds(1) },
    )

    private fun distinctScalar(raw: Class<*>, current: Any?): Any? = SCALAR_GENERATORS[raw]?.invoke(current)

    private fun distinctCustom(raw: Class<*>, current: Any?, depth: Int): Any? {
        if (raw.isEnum) return raw.enumConstants?.firstOrNull { it != current }
        if (raw.isInterface || Modifier.isAbstract(raw.modifiers)) return null
        if (!raw.isAnnotationPresent(Metadata::class.java)) return null
        val ctor = attempt { raw.kotlin.primaryConstructor } ?: return null
        if (ctor.parameters.isEmpty()) return null
        return attempt {
            ctor.isAccessible = true
            val args = ctor.parameters.map { param ->
                distinctForKType(param.type, null, depth + 1) ?: if (param.type.isMarkedNullable) {
                    null
                } else {
                    return null
                }
            }
            ctor.call(*args.toTypedArray())
        }
    }

    /**
     * Constructs a baseline instance of [type] with non-empty, non-default sample arguments for any required Kotlin
     * constructor parameters and initializes uninitialized Kotlin `lateinit var`s so it serializes cleanly.
     */
    fun instantiate(type: Class<*>, depth: Int = 0): Any? {
        if (depth > MAX_DEPTH) return null
        if (type.isInterface || Modifier.isAbstract(type.modifiers) || type.isEnum) return null
        val created = attempt { StateJson.mapper.readValue("{}", type) }
            ?: instantiateKotlin(type, depth)
            ?: instantiateJava(type)
            ?: return null
        initializeLateinitVars(created, depth)
        return created
    }

    private fun instantiateKotlin(type: Class<*>, depth: Int): Any? {
        if (!type.isAnnotationPresent(Metadata::class.java)) return null
        val ctor = attempt { type.kotlin.primaryConstructor } ?: return null
        return attempt {
            ctor.isAccessible = true
            val args = HashMap<KParameter, Any?>()
            for (param in ctor.parameters) {
                if (param.isOptional) continue
                val raw = (param.type.classifier as? KClass<*>)?.java
                val value = distinctForKType(param.type, null, depth + 1)
                    ?: raw?.let { instantiate(it, depth + 1) }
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
    private fun initializeLateinitVars(instance: Any, depth: Int) {
        generateSequence<Class<*>>(instance.javaClass) { it.superclass }
            .takeWhile { type -> WrittenShapes.UNWALKED_PACKAGES.none { type.name.startsWith(it) } }
            .filter { it.isAnnotationPresent(Metadata::class.java) }
            .forEach { level ->
                level.kotlin.declaredMemberProperties
                    .filterIsInstance<KMutableProperty1<Any, Any?>>()
                    .filter { it.isLateinit }
                    .forEach { property ->
                        val field = attempt { property.javaField } ?: return@forEach
                        attempt {
                            field.isAccessible = true
                            if (field.get(instance) == null) {
                                val raw = (property.returnType.classifier as? KClass<*>)?.java
                                val sample = distinctForKType(property.returnType, null, depth + 1)
                                    ?: raw?.let { instantiate(it, depth + 1) }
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

    /** Creates a [Slot] for a Kotlin mutable property [property] backed by [field] on [ownerType]. */
    @Suppress("UNCHECKED_CAST")
    fun kotlinSlot(ownerType: Class<*>, property: KMutableProperty1<*, *>, field: Field): Slot {
        val mutable = property as KMutableProperty1<Any, Any?>
        return Slot(
            ownerType = ownerType,
            rawType = field.type,
            kotlinType = property.returnType,
            genericType = field.genericType,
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

    /** Creates a [Slot] for a Java non-final [field] on [ownerType]. */
    fun javaSlot(ownerType: Class<*>, field: Field): Slot = Slot(
        ownerType = ownerType,
        rawType = field.type,
        kotlinType = null,
        genericType = field.genericType,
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
