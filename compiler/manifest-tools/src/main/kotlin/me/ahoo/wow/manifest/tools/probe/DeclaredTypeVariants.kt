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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples.PropertySample
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples.Sample
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedMember
import java.lang.reflect.Constructor
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.MonthDay
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Calendar
import java.util.Date
import java.util.IdentityHashMap
import java.util.Optional
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KVisibility
import kotlin.reflect.full.primaryConstructor
import kotlin.time.Duration.Companion.days
import java.lang.reflect.Array as JvmArray

/**
 * Enumerates finite sample sets (every enum constant and every named/sealed subtype leaf) and alternative string shapes
 * (ISO codes, numeric text, dates, UUIDs) for [DeclaredTypeProbe] (#10389).
 */
internal object DeclaredTypeVariants {
    private const val PROBE_TEXT = "wowprobe1"
    private const val PROBE_TEXT_ALT = "wowprobe2"
    private const val PROBE_NUMBER = 23
    private const val PROBE_NUMBER_ALT = 24
    private val INSTANT_ONE: Instant = Instant.parse("2025-01-02T03:04:05Z")
    private val INSTANT_TWO: Instant = Instant.parse("2026-03-04T05:06:07Z")

    private val CLEAN_SCALARS: Map<Class<*>, Pair<Any, Any>> = mapOf(
        String::class.java to (PROBE_TEXT to PROBE_TEXT_ALT),
        Any::class.java to (PROBE_TEXT to PROBE_TEXT_ALT),
        Int::class.javaPrimitiveType!! to (PROBE_NUMBER to PROBE_NUMBER_ALT),
        Int::class.javaObjectType to (PROBE_NUMBER to PROBE_NUMBER_ALT),
        Long::class.javaPrimitiveType!! to (PROBE_NUMBER.toLong() to PROBE_NUMBER_ALT.toLong()),
        Long::class.javaObjectType to (PROBE_NUMBER.toLong() to PROBE_NUMBER_ALT.toLong()),
        Double::class.javaPrimitiveType!! to (PROBE_NUMBER.toDouble() to PROBE_NUMBER_ALT.toDouble()),
        Double::class.javaObjectType to (PROBE_NUMBER.toDouble() to PROBE_NUMBER_ALT.toDouble()),
        Float::class.javaPrimitiveType!! to (PROBE_NUMBER.toFloat() to PROBE_NUMBER_ALT.toFloat()),
        Float::class.javaObjectType to (PROBE_NUMBER.toFloat() to PROBE_NUMBER_ALT.toFloat()),
        Short::class.javaPrimitiveType!! to (PROBE_NUMBER.toShort() to PROBE_NUMBER_ALT.toShort()),
        Short::class.javaObjectType to (PROBE_NUMBER.toShort() to PROBE_NUMBER_ALT.toShort()),
        Byte::class.javaPrimitiveType!! to (PROBE_NUMBER.toByte() to PROBE_NUMBER_ALT.toByte()),
        Byte::class.javaObjectType to (PROBE_NUMBER.toByte() to PROBE_NUMBER_ALT.toByte()),
        BigDecimal::class.java to (BigDecimal(PROBE_NUMBER) to BigDecimal(PROBE_NUMBER_ALT)),
        BigInteger::class.java to
            (BigInteger.valueOf(PROBE_NUMBER.toLong()) to BigInteger.valueOf(PROBE_NUMBER_ALT.toLong())),
        Boolean::class.javaPrimitiveType!! to (true to false),
        Boolean::class.javaObjectType to (true to false),
        Char::class.javaPrimitiveType!! to ('a' to 'b'),
        Char::class.javaObjectType to ('a' to 'b'),
        LocalTime::class.java to (LocalTime.of(3, 4, 5) to LocalTime.of(5, 6, 7)),
        LocalDate::class.java to (LocalDate.of(2025, 1, 2) to LocalDate.of(2026, 3, 4)),
        LocalDateTime::class.java to
            (LocalDateTime.of(2025, 1, 2, 3, 4, 5) to LocalDateTime.of(2026, 3, 4, 5, 6, 7)),
        Instant::class.java to (INSTANT_ONE to INSTANT_TWO),
        Date::class.java to (Date.from(INSTANT_ONE) to Date.from(INSTANT_TWO)),
        OffsetDateTime::class.java to
            (OffsetDateTime.parse("2025-01-02T03:04:05+01:00") to OffsetDateTime.parse("2026-03-04T05:06:07+02:00")),
        ZonedDateTime::class.java to
            (ZonedDateTime.parse("2025-01-02T03:04:05Z") to ZonedDateTime.parse("2026-03-04T05:06:07Z")),
        OffsetTime::class.java to
            (OffsetTime.of(3, 4, 5, 0, ZoneOffset.ofHours(1)) to OffsetTime.of(5, 6, 7, 0, ZoneOffset.ofHours(2))),
        YearMonth::class.java to (YearMonth.of(2025, 1) to YearMonth.of(2026, 3)),
        MonthDay::class.java to (MonthDay.of(1, 2) to MonthDay.of(3, 4)),
        java.time.Duration::class.java to (java.time.Duration.ofDays(1) to java.time.Duration.ofDays(2)),
        kotlin.time.Duration::class.java to (1.days to 2.days),
    )

    val ALT_PROBE_STRINGS: List<String> = listOf(
        "US",
        "USD",
        "23",
        "AA-01",
        "2025-01-02",
        "00000000-0000-0000-0000-000000000001",
    )

    fun cleanScalar(raw: Class<*>, alt: Boolean): Any? {
        if (Calendar::class.java.isAssignableFrom(raw)) {
            return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                timeInMillis = (if (alt) INSTANT_TWO else INSTANT_ONE).toEpochMilli()
            }
        }
        return CLEAN_SCALARS[raw]?.let { if (alt) it.second else it.first }
    }

    fun distinctCleanScalar(raw: Class<*>, current: Any?, preferAlt: Boolean = false): Any? {
        if (raw.isEnum) {
            val constants = raw.enumConstants ?: return null
            if (current == null && preferAlt && constants.size > 1) return constants[1]
            return constants.firstOrNull { !StateSnapshotProbe.valuesEqual(it, current) }
        }
        val first = cleanScalar(raw, alt = false)
        if (first != null) {
            val useAlt = (current == null && preferAlt) || StateSnapshotProbe.valuesEqual(first, current)
            return if (useAlt) cleanScalar(raw, alt = true) else first
        }
        return attempt { ProbeScalars.distinct(raw, current) }
    }

    data class NamedSample(
        val label: String?,
        val instanceType: JavaType,
        val sample: Sample?,
        val unbuiltReason: String?,
    )

    data class NamedPropertySample(val label: String?, val sample: PropertySample)

    /** Every finite sample for [type]: all enum constants, all named/sealed leaves, or the single sample of [type]. */
    fun allSamples(
        type: JavaType,
        propertyMember: AnnotatedMember? = null,
        extraSubTypes: List<Class<*>> = emptyList(),
    ): List<NamedSample> {
        val raw = type.rawClass
        if (raw.isEnum) {
            val constants = raw.enumConstants?.filterIsInstance<Enum<*>>().orEmpty()
            if (constants.isEmpty()) {
                return listOf(NamedSample(null, type, null, UnprobedClasses.unbuiltReason(type)))
            }
            return constants.map { constant ->
                NamedSample("enum constant ${constant.name}", type, Sample(constant, trusted = true), null)
            }
        }
        if (raw.isInterface || Modifier.isAbstract(raw.modifiers)) {
            val leaves = DeclaredTypeSamples.subtypeLeaves(raw, propertyMember, extraSubTypes)
            if (leaves.isNotEmpty()) {
                return leaves.map { leaf ->
                    val specialized = attempt { StateJson.mapper.typeFactory.constructSpecializedType(type, leaf) }
                        ?: StateJson.mapper.constructType(leaf)
                    val built = DeclaredTypeSamples.sample(specialized, depth = 1)
                    NamedSample(
                        label = "subtype ${leaf.name}",
                        instanceType = specialized,
                        sample = built,
                        unbuiltReason = if (built == null) UnprobedClasses.unbuiltReason(specialized) else null,
                    )
                }
            }
        }
        val single = DeclaredTypeSamples.sample(type, 0, propertyMember, extraSubTypes = extraSubTypes)
        return listOf(
            NamedSample(
                label = null,
                instanceType = type,
                sample = single,
                unbuiltReason = if (single == null) UnprobedClasses.unbuiltReason(type) else null,
            ),
        )
    }

    /** Every finite property sample for [ownerType]#[internalName] (all enum constants or subtype leaves, including inside containers). */
    fun allPropertySamples(
        ownerType: JavaType,
        internalName: String,
        propType: JavaType,
        propMember: AnnotatedMember?,
        extraSubTypes: List<Class<*>>,
    ): List<NamedPropertySample> {
        val reader = DeclaredTypeSamples.propertyReader(ownerType, internalName)
            ?: return listOf(
                NamedPropertySample(
                    null,
                    PropertySample.Unbuilt("the build could not read property $internalName on ${ownerType.rawClass.name}"),
                ),
            )
        val raw = propType.rawClass
        val multi = when {
            DeclaredTypeSamples.isContainerOrReference(raw) ->
                containerElementSamples(propType, propMember, extraSubTypes)
            raw.isEnum || raw.isInterface || Modifier.isAbstract(raw.modifiers) ->
                allSamples(propType, propMember, extraSubTypes)
            else -> emptyList()
        }
        if (multi.size <= 1) {
            return listOf(
                NamedPropertySample(
                    null,
                    DeclaredTypeSamples.populateProperty(ownerType, internalName, propType, propMember, extraSubTypes),
                ),
            )
        }
        val builtAll = multi.map { named ->
            val built = named.sample
                ?: return@map NamedPropertySample(
                    named.label,
                    PropertySample.Unbuilt(named.unbuiltReason ?: UnprobedClasses.unbuiltReason(named.instanceType)),
                )
            val sample = installSample(ownerType, internalName, built, reader)
            NamedPropertySample(named.label, sample)
        }
        if (builtAll.all { it.sample is PropertySample.Unbuilt }) {
            val fallback = DeclaredTypeSamples.populateProperty(
                ownerType,
                internalName,
                propType,
                propMember,
                extraSubTypes,
            )
            if (fallback is PropertySample.Ready) {
                return listOf(NamedPropertySample(null, fallback))
            }
        }
        return builtAll
    }

    private fun containerElementSamples(
        containerType: JavaType,
        propMember: AnnotatedMember?,
        extraSubTypes: List<Class<*>>,
    ): List<NamedSample> {
        val innerType = containerInnerType(containerType) ?: return emptyList()
        val innerRaw = innerType.rawClass
        if (!innerRaw.isEnum && !innerRaw.isInterface && !Modifier.isAbstract(innerRaw.modifiers)) return emptyList()
        val innerSamples = allSamples(innerType, propMember, extraSubTypes)
        if (innerSamples.size <= 1) return emptyList()
        return innerSamples.map { named ->
            val wrapped = named.sample?.let { wrapContainer(containerType, it) }
            NamedSample(named.label, containerType, wrapped, named.unbuiltReason)
        }
    }

    private fun containerInnerType(containerType: JavaType): JavaType? {
        val raw = containerType.rawClass
        return when {
            raw == Optional::class.java || raw == AtomicReference::class.java -> containerType.referencedType
            raw.isArray || Map::class.java.isAssignableFrom(raw) -> containerType.contentType
            Collection::class.java.isAssignableFrom(raw) || raw == Iterable::class.java ->
                containerType.contentType ?: containerType.findTypeParameters(Iterable::class.java).firstOrNull()
            else -> null
        }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun wrapContainer(containerType: JavaType, inner: Sample): Sample? {
        val raw = containerType.rawClass
        return when {
            raw == Optional::class.java -> Sample(Optional.of(inner.value), inner.trusted)
            raw == AtomicReference::class.java -> Sample(AtomicReference(inner.value), inner.trusted)
            raw.isArray -> attempt {
                JvmArray.newInstance(raw.componentType, 1).also { JvmArray.set(it, 0, inner.value) }
            }?.let { Sample(it, inner.trusted) }
            Collection::class.java.isAssignableFrom(raw) || raw == Iterable::class.java -> {
                val list = DeclaredTypeSamples.emptyContainer(containerType) as? MutableCollection<Any?> ?: return null
                attempt { list.add(inner.value) }?.let { Sample(list, inner.trusted) }
            }
            Map::class.java.isAssignableFrom(raw) -> {
                val map = DeclaredTypeSamples.emptyContainer(containerType) as? MutableMap<Any?, Any?> ?: return null
                val key = StateSnapshotProbe.mapKeyFor(containerType.keyType)
                attempt { map[key] = inner.value }?.let { Sample(map, inner.trusted) }
            }
            else -> null
        }
    }

    private fun installSample(
        ownerType: JavaType,
        internalName: String,
        propSample: Sample,
        reader: (Any) -> Any?,
    ): PropertySample {
        val ownerSample = DeclaredTypeSamples.installPropertySample(ownerType, internalName, propSample.value)
            ?: return PropertySample.Unbuilt(
                "property $internalName (${ownerType.rawClass.name}) could not be installed with sample value",
            )
        val installed = attempt { reader(ownerSample.value) }
        if (DeclaredTypeSamples.isUnpopulated(installed)) {
            return PropertySample.Unbuilt("property $internalName has no non-null, non-empty sample the build can make")
        }
        return PropertySample.Ready(ownerSample.value, installed, reader, ownerSample.trusted && propSample.trusted)
    }

    /** Whether [value] holds the synthetic probe text `"wowprobe1"` / `"wowprobe2"` directly or inside a member/container. */
    fun valueContainsSyntheticText(value: Any?, seen: IdentityHashMap<Any, Boolean> = IdentityHashMap()): Boolean {
        if (value == null) return false
        if (value is String) return value == PROBE_TEXT || value == PROBE_TEXT_ALT
        if (seen.put(value, true) != null) return false
        return when (value) {
            is Optional<*> -> value.isPresent && valueContainsSyntheticText(value.get(), seen)
            is AtomicReference<*> -> valueContainsSyntheticText(value.get(), seen)
            is Iterable<*> -> value.any { valueContainsSyntheticText(it, seen) }
            is Map<*, *> -> value.entries.any {
                valueContainsSyntheticText(it.key, seen) || valueContainsSyntheticText(it.value, seen)
            }
            else -> containerOrObjectSyntheticText(value, seen)
        }
    }

    private fun containerOrObjectSyntheticText(value: Any, seen: IdentityHashMap<Any, Boolean>): Boolean {
        val raw = value.javaClass
        if (raw.isArray) {
            return (0 until JvmArray.getLength(value)).any { i ->
                valueContainsSyntheticText(JvmArray.get(value, i), seen)
            }
        }
        if (raw.isEnum || UnheldStateMembers.isPlatform(raw)) return false
        return generateSequence<Class<*>>(raw) { it.superclass }
            .takeWhile { !UnheldStateMembers.isPlatform(it) }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
            .any { field ->
                val v = attempt {
                    field.isAccessible = true
                    field.get(value)
                }
                valueContainsSyntheticText(v, seen)
            }
    }

    /** Whether [value] is an enum constant, Kotlin `object` singleton, or container/reference of one. */
    fun isDiscreteIdentity(value: Any?): Boolean = when {
        value == null -> false
        value is Enum<*> -> true
        value is Optional<*> -> value.isPresent && isDiscreteIdentity(value.get())
        value is AtomicReference<*> -> isDiscreteIdentity(value.get())
        value is Collection<*> -> value.isNotEmpty() && value.all(::isDiscreteIdentity)
        value is Map<*, *> -> value.isNotEmpty() && value.values.all(::isDiscreteIdentity)
        value.javaClass.isArray -> {
            val len = JvmArray.getLength(value)
            len > 0 && (0 until len).all { isDiscreteIdentity(JvmArray.get(value, it)) }
        }
        else -> attempt { value.javaClass.kotlin.objectInstance } != null
    }

    /** Installs a sampled `@JsonAnySetter` entry under [key] into a fresh instance of [ownerType] (#10389). */
    @Suppress("UNCHECKED_CAST")
    fun installAnyEntry(ownerType: JavaType, key: String, entry: Sample): Sample? {
        val owner = DeclaredTypeSamples.sample(ownerType) ?: return null
        val raw = ownerType.rawClass
        val setterMethod = generateSequence<Class<*>>(raw) { it.superclass }
            .takeWhile { it != Any::class.java }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.isAnnotationPresent(JsonAnySetter::class.java) && it.parameterCount == 2 }
        if (setterMethod != null) {
            attempt {
                setterMethod.isAccessible = true
                setterMethod.invoke(owner.value, key, entry.value)
                true
            } ?: return null
            return Sample(owner.value, owner.trusted && entry.trusted)
        }
        val setterField = generateSequence<Class<*>>(raw) { it.superclass }
            .takeWhile { it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.isAnnotationPresent(JsonAnySetter::class.java) }
        if (setterField != null) {
            val map = attempt {
                setterField.isAccessible = true
                setterField.get(owner.value) as? MutableMap<Any?, Any?>
            } ?: return null
            attempt {
                map[key] = entry.value
                true
            } ?: return null
            return Sample(owner.value, owner.trusted && entry.trusted)
        }
        return null
    }

    /** Reads [key] back from [owner]'s `@JsonAnyGetter` map if present (#10389). */
    fun readAnyEntry(owner: Any, key: String): Any? {
        val raw = owner.javaClass
        val getterMethod = generateSequence<Class<*>>(raw) { it.superclass }
            .takeWhile { it != Any::class.java }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.isAnnotationPresent(JsonAnyGetter::class.java) && it.parameterCount == 0 }
        if (getterMethod != null) {
            val map = attempt {
                getterMethod.isAccessible = true
                getterMethod.invoke(owner) as? Map<*, *>
            }
            return map?.get(key)
        }
        val getterField = generateSequence<Class<*>>(raw) { it.superclass }
            .takeWhile { it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.isAnnotationPresent(JsonAnyGetter::class.java) }
        if (getterField != null) {
            val map = attempt {
                getterField.isAccessible = true
                getterField.get(owner) as? Map<*, *>
            }
            return map?.get(key)
        }
        return null
    }

    /** Alternative domain-shaped string instances for retrying a format-checking codec (#10389). */
    fun altStringTypeSamples(type: JavaType): List<Sample> {
        val raw = type.rawClass
        if (raw == String::class.java) return ALT_PROBE_STRINGS.map { Sample(it, trusted = true) }
        val singleStringKotlin = singleStringKotlinParam(raw)
        if (singleStringKotlin != null) {
            return ALT_PROBE_STRINGS.mapNotNull { text ->
                val rebuilt = DeclaredTypeSamples.rebuildKotlinWith(type, singleStringKotlin, text)
                rebuilt?.let { Sample(it, trusted = true) }
            }
        }
        val javaCtor = DeclaredTypeSamples.javaPublicCtors(raw)
            .firstOrNull { it.parameterCount == 1 && it.parameterTypes[0] == String::class.java }
            ?: return emptyList()
        return ALT_PROBE_STRINGS.mapNotNull { text ->
            attempt { javaCtor.newInstance(text) }?.let { Sample(it, trusted = true) }
        }
    }

    /** Alternative owner instances with domain-shaped strings installed on [internalName] (#10389). */
    fun altStringPropertySamples(
        ownerType: JavaType,
        internalName: String,
        propType: JavaType,
        reader: (Any) -> Any?,
    ): List<Pair<Sample, Any>> = altStringTypeSamples(propType).mapNotNull { candidate ->
        val owner = DeclaredTypeSamples.installPropertySample(ownerType, internalName, candidate.value)
            ?: return@mapNotNull null
        val actual = attempt { reader(owner.value) } ?: return@mapNotNull null
        Sample(owner.value, owner.trusted && candidate.trusted) to actual
    }

    private fun singleStringKotlinParam(raw: Class<*>): String? {
        if (!raw.isAnnotationPresent(Metadata::class.java) || UnheldStateMembers.isPlatform(raw)) return null
        val ctor = attempt { raw.kotlin.primaryConstructor } ?: return null
        if (ctor.visibility != KVisibility.PUBLIC) return null
        val single = ctor.parameters.singleOrNull() ?: return null
        return single.name?.takeIf { single.type.classifier == String::class }
    }

    /** Rebuilds a Java record or public-constructor class with [internalName] replaced by [value] (#10389). */
    fun rebuildJavaWith(ownerType: JavaType, internalName: String, value: Any): Sample? {
        val raw = ownerType.rawClass
        if (raw.isAnnotationPresent(Metadata::class.java) || UnheldStateMembers.isPlatform(raw)) return null
        if (raw.isRecord) return rebuildJavaRecord(ownerType, raw, internalName, value)
        val tf = StateJson.mapper.typeFactory
        val reader = DeclaredTypeSamples.propertyReader(ownerType, internalName)
        for (ctor in DeclaredTypeSamples.javaPublicCtors(raw)) {
            val paramTypes = ctor.genericParameterTypes.map { tf.resolveMemberType(it, ownerType.bindings) }
            val byName = ctor.parameters.indexOfFirst { it.isNamePresent && it.name == internalName }
            val idx = if (byName >= 0) {
                byName
            } else {
                paramTypes.indices.filter { paramTypes[it].rawClass.isAssignableFrom(value.javaClass) }.singleOrNull()
                    ?: continue
            }
            val built = invokeJavaCtorWith(ctor, paramTypes, idx, value) ?: continue
            if (reader == null || StateSnapshotProbe.valuesEqual(attempt { reader(built.value) }, value)) {
                return built
            }
        }
        return null
    }

    private fun rebuildJavaRecord(ownerType: JavaType, raw: Class<*>, internalName: String, value: Any): Sample? {
        val components = raw.recordComponents ?: return null
        val idx = components.indexOfFirst { it.name == internalName }
        if (idx < 0) return null
        val ctor = attempt { raw.getDeclaredConstructor(*components.map { it.type }.toTypedArray()) } ?: return null
        val tf = StateJson.mapper.typeFactory
        val paramTypes = components.map { tf.resolveMemberType(it.genericType, ownerType.bindings) }
        return invokeJavaCtorWith(ctor, paramTypes, idx, value)
    }

    private fun invokeJavaCtorWith(
        ctor: Constructor<*>,
        paramTypes: List<JavaType>,
        replaceIndex: Int,
        value: Any,
    ): Sample? {
        val isPublic = Modifier.isPublic(ctor.modifiers)
        val args = arrayOfNulls<Any>(paramTypes.size)
        var trusted = isPublic
        for (i in paramTypes.indices) {
            if (i == replaceIndex) {
                args[i] = value
                continue
            }
            val sampled = DeclaredTypeSamples.sample(paramTypes[i], depth = 1) ?: return null
            args[i] = sampled.value
            trusted = trusted && sampled.trusted
        }
        val instance = attempt {
            ctor.isAccessible = true
            ctor.newInstance(*args)
        } ?: return null
        return Sample(instance, trusted = trusted && DeclaredTypeSamples.hasNoNullReferenceFields(instance))
    }
}
