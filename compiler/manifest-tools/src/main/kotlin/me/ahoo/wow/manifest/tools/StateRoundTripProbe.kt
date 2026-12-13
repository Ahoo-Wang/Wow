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
import java.util.Objects
import java.util.Optional
import java.util.OptionalDouble
import java.util.OptionalInt
import java.util.OptionalLong
import java.util.UUID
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
import me.ahoo.wow.manifest.tools.WrittenNode as Node

/**
 * Probes whether a state member subject to `@JsonInclude` suppression or `@JsonSetter(nulls = SKIP / AS_EMPTY)` loses
 * an assignable value across a real [StateJson.mapper] snapshot round trip (#9212).
 *
 * By constructing a default instance of the member's class and round-tripping each candidate omitted/skipped value
 * (respecting Kotlin nullability), the check refuses only members whose snapshot actually reads back a different value
 * than the one set (such as a non-null construction default replacing `null` or empty), with zero false refusals on
 * harmless shapes (such as `var banner: String? = null` with `NON_NULL`, or `var tags: List<String> = emptyList()` with
 * `NON_EMPTY`).
 */
internal object StateRoundTripProbe {
    private const val MAX_DEPTH = 4

    /** An assignable slot on an instance of [ownerType]: how to read and write it, its JVM type and nullability. */
    class Slot(
        val ownerType: Class<*>,
        val valueType: Class<*>,
        val nullable: Boolean,
        val read: (Any) -> Any?,
        val write: (Any, Any?) -> Unit,
    )

    /**
     * Whether [slot] loses any value omitted by [suppressed] (when not [Node.Suppressed.NEVER] or
     * [Node.Suppressed.CUSTOM]) across a [StateJson.mapper] round trip of [Slot.ownerType].
     */
    fun losesSuppressed(slot: Slot, suppressed: Node.Suppressed): Boolean {
        val candidates = suppressedCandidates(slot, suppressed)
        if (candidates.isEmpty()) return false
        return anyLostInRoundTrip(slot, candidates)
    }

    /**
     * Whether [slot] loses `null` under [nullHandling] ([Node.NullHandling.SKIP] or [Node.NullHandling.AS_EMPTY])
     * across a [StateJson.mapper] round trip of [Slot.ownerType].
     */
    fun losesNull(slot: Slot, nullHandling: Node.NullHandling): Boolean {
        if (!slot.nullable || nullHandling == Node.NullHandling.SET) return false
        val instance = instantiate(slot.ownerType)
        if (instance == null) return nullHandling == Node.NullHandling.AS_EMPTY
        return lostInRoundTrip(slot, instance, null)
    }

    private fun suppressedCandidates(slot: Slot, suppressed: Node.Suppressed): List<Any?> = buildList {
        when (suppressed) {
            Node.Suppressed.NULL -> if (slot.nullable) add(null)
            Node.Suppressed.ABSENT -> {
                if (slot.nullable) add(null)
                absentValueOf(slot.valueType)?.let(::add)
            }
            Node.Suppressed.EMPTY -> {
                if (slot.nullable) add(null)
                emptyValueOf(slot.valueType)?.let(::add)
            }
            Node.Suppressed.DEFAULT -> {
                if (slot.nullable) add(null)
                defaultValueOf(slot.valueType)?.let(::add)
            }
            Node.Suppressed.NEVER, Node.Suppressed.CUSTOM -> Unit
        }
    }

    private fun anyLostInRoundTrip(slot: Slot, candidates: List<Any?>): Boolean = candidates.any { candidate ->
        val instance = instantiate(slot.ownerType) ?: return false
        lostInRoundTrip(slot, instance, candidate)
    }

    private fun lostInRoundTrip(slot: Slot, instance: Any, candidate: Any?): Boolean = attempt {
        slot.write(instance, candidate)
        val json = StateJson.mapper.writeValueAsString(instance)
        val back = StateJson.mapper.readValue(json, slot.ownerType)
        !valuesEqual(slot.read(back), candidate)
    } == true

    private fun valuesEqual(actual: Any?, expected: Any?): Boolean = when {
        actual === expected -> true
        actual == null || expected == null -> false
        actual is AtomicReference<*> && expected is AtomicReference<*> -> valuesEqual(actual.get(), expected.get())
        actual.javaClass.isArray && expected.javaClass.isArray -> arrayEquals(actual, expected)
        else -> Objects.equals(actual, expected)
    }

    private fun arrayEquals(a: Any, b: Any): Boolean {
        val len = JvmArray.getLength(a)
        if (len != JvmArray.getLength(b)) return false
        return (0 until len).all { index -> valuesEqual(JvmArray.get(a, index), JvmArray.get(b, index)) }
    }

    private fun absentValueOf(type: Class<*>): Any? = when (type) {
        Optional::class.java -> Optional.empty<Any>()
        OptionalInt::class.java -> OptionalInt.empty()
        OptionalLong::class.java -> OptionalLong.empty()
        OptionalDouble::class.java -> OptionalDouble.empty()
        AtomicReference::class.java -> AtomicReference<Any?>(null)
        else -> null
    }

    private fun emptyValueOf(type: Class<*>): Any? = absentValueOf(type) ?: when {
        type == String::class.java -> ""
        type == MutableList::class.java || type == List::class.java || type == Collection::class.java ||
            type == Iterable::class.java -> mutableListOf<Any?>()
        type == MutableSet::class.java || type == Set::class.java -> linkedSetOf<Any?>()
        type == MutableMap::class.java || type == Map::class.java -> linkedMapOf<Any?, Any?>()
        type.isArray -> JvmArray.newInstance(type.componentType, 0)
        else -> null
    }

    private fun defaultValueOf(type: Class<*>): Any? = emptyValueOf(type) ?: when (type) {
        Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> false
        Byte::class.javaPrimitiveType, Byte::class.javaObjectType -> 0.toByte()
        Short::class.javaPrimitiveType, Short::class.javaObjectType -> 0.toShort()
        Int::class.javaPrimitiveType, Int::class.javaObjectType -> 0
        Long::class.javaPrimitiveType, Long::class.javaObjectType -> 0L
        Float::class.javaPrimitiveType, Float::class.javaObjectType -> 0.0f
        Double::class.javaPrimitiveType, Double::class.javaObjectType -> 0.0
        Char::class.javaPrimitiveType, Char::class.javaObjectType -> '\u0000'
        BigInteger::class.java -> BigInteger.ZERO
        BigDecimal::class.java -> BigDecimal.ZERO
        Duration::class.java -> Duration.ZERO
        else -> null
    }

    /** Constructs a default instance of [type], initializing any uninitialized Kotlin `lateinit var`s so it serializes. */
    private fun instantiate(type: Class<*>, depth: Int = 0): Any? {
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
                val value = sampleFor(param.type, depth + 1) ?: if (param.type.isMarkedNullable) {
                    null
                } else {
                    return null
                }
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
                                sampleFor(property.returnType, depth + 1)?.let { value ->
                                    property.isAccessible = true
                                    property.set(instance, value)
                                }
                            }
                        }
                    }
            }
    }

    private fun sampleFor(type: KType, depth: Int): Any? {
        val raw = (type.classifier as? KClass<*>)?.java ?: return null
        return sampleForClass(raw, depth)
    }

    private val SCALAR_SAMPLES: Map<Class<*>, Any> = mapOf(
        String::class.java to "",
        Boolean::class.javaPrimitiveType!! to false,
        Boolean::class.javaObjectType to false,
        Int::class.javaPrimitiveType!! to 0,
        Int::class.javaObjectType to 0,
        Long::class.javaPrimitiveType!! to 0L,
        Long::class.javaObjectType to 0L,
        Double::class.javaPrimitiveType!! to 0.0,
        Double::class.javaObjectType to 0.0,
        Float::class.javaPrimitiveType!! to 0.0f,
        Float::class.javaObjectType to 0.0f,
        Short::class.javaPrimitiveType!! to 0.toShort(),
        Short::class.javaObjectType to 0.toShort(),
        Byte::class.javaPrimitiveType!! to 0.toByte(),
        Byte::class.javaObjectType to 0.toByte(),
        Char::class.javaPrimitiveType!! to 'a',
        Char::class.javaObjectType to 'a',
        BigDecimal::class.java to BigDecimal.ZERO,
        BigInteger::class.java to BigInteger.ZERO,
        UUID::class.java to UUID(0L, 0L),
        Instant::class.java to Instant.EPOCH,
        LocalDate::class.java to LocalDate.ofEpochDay(0),
        LocalDateTime::class.java to LocalDateTime.of(1970, 1, 1, 0, 0),
        OffsetDateTime::class.java to OffsetDateTime.parse("1970-01-01T00:00:00Z"),
        ZonedDateTime::class.java to ZonedDateTime.parse("1970-01-01T00:00:00Z"),
        Duration::class.java to Duration.ZERO,
    )

    private fun sampleForClass(raw: Class<*>, depth: Int): Any? =
        SCALAR_SAMPLES[raw]
            ?: if (raw.isEnum) raw.enumConstants?.firstOrNull() else emptyValueOf(raw) ?: instantiate(raw, depth + 1)

    /** Creates a [Slot] for a Kotlin mutable property [property] on [ownerType]. */
    @Suppress("UNCHECKED_CAST")
    fun kotlinSlot(ownerType: Class<*>, property: KMutableProperty1<*, *>, field: Field): Slot {
        val mutable = property as KMutableProperty1<Any, Any?>
        return Slot(
            ownerType = ownerType,
            valueType = field.type,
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

    /** Creates a [Slot] for a Java non-final field [field] on [ownerType]. */
    fun javaSlot(ownerType: Class<*>, field: Field): Slot = Slot(
        ownerType = ownerType,
        valueType = field.type,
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
