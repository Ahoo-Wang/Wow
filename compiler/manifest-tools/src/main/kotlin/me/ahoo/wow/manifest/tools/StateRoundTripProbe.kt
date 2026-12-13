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
import tools.jackson.databind.exc.MismatchedInputException
import java.lang.reflect.Field
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.util.Optional
import java.util.OptionalDouble
import java.util.OptionalInt
import java.util.OptionalLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.jvm.isAccessible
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
     * across a [StateJson.mapper] round trip of [Slot.ownerType]. When [fallbackWhenUninstantiable] is `true`,
     * an uninstantiable owner still refuses [Node.NullHandling.AS_EMPTY] on a nullable slot.
     */
    fun losesNull(
        slot: Slot,
        nullHandling: Node.NullHandling,
        fallbackWhenUninstantiable: Boolean = true,
    ): Boolean {
        if (!slot.nullable || nullHandling == Node.NullHandling.SET) return false
        val instance = StateSnapshotProbe.instantiate(slot.ownerType)
        if (instance == null) return fallbackWhenUninstantiable && nullHandling == Node.NullHandling.AS_EMPTY
        return lostInRoundTrip(slot, instance, null, baselineRoundTrips(slot.ownerType, instance))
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

    private fun anyLostInRoundTrip(slot: Slot, candidates: List<Any?>): Boolean {
        var baselineOk: Boolean? = null
        return candidates.any { candidate ->
            val instance = StateSnapshotProbe.instantiate(slot.ownerType) ?: return false
            val baseline = baselineOk ?: baselineRoundTrips(slot.ownerType, instance).also { baselineOk = it }
            lostInRoundTrip(slot, instance, candidate, baseline)
        }
    }

    private fun baselineRoundTrips(ownerType: Class<*>, instance: Any): Boolean = attempt {
        val json = StateJson.mapper.writeValueAsString(instance)
        StateJson.mapper.readValue(json, ownerType)
        true
    } == true

    @Suppress("TooGenericExceptionCaught")
    private fun lostInRoundTrip(slot: Slot, instance: Any, candidate: Any?, baselineOk: Boolean): Boolean {
        val json = attempt {
            slot.write(instance, candidate)
            StateJson.mapper.writeValueAsString(instance)
        } ?: return false
        val back = try {
            StateJson.mapper.readValue(json, slot.ownerType)
        } catch (_: MismatchedInputException) {
            return baselineOk
        } catch (_: Exception) {
            return false
        }
        return try {
            !StateSnapshotProbe.valuesEqual(slot.read(back), candidate)
        } catch (error: Exception) {
            StateSnapshotProbe.isUninitializedProperty(error)
        }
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
        type.isArray -> JvmArray.newInstance(type.componentType, 0)
        else -> StateSnapshotProbe.newEmptyContainer(type)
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
