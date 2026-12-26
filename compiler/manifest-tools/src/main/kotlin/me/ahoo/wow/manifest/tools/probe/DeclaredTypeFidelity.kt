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

import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Constructor
import java.lang.reflect.Field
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
import java.util.TimeZone
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KVisibility
import kotlin.reflect.full.primaryConstructor
import kotlin.time.Duration.Companion.days

/**
 * Member-preservation and property-subtree fidelity checks for [DeclaredTypeProbe] (#10389).
 *
 * Uses separator-free clean values (`"wowprobe1"`/`"wowprobe2"`, `23`/`24`, and time pairs differing in every field)
 * and trusts only public constructors, so derived fields behind private constructors, hyphen-joined `@JsonValue` types,
 * coarse time formats (`HH:mm`, `yyyy-MM-dd`), plain-parameter opaque types, and canonicalizing writers are never
 * falsely refused, while genuine member drops (including Java records and final-field classes) are still caught.
 */
internal object DeclaredTypeFidelity {
    private const val MAX_VARIANT_DEPTH = 2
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

    private class Context(
        val instanceType: JavaType,
        val wireType: JavaType,
        val command: Boolean,
        val reader: JsonMapper,
        val baseValue: Any,
        val baseJson: String,
        val baseBack: Any,
    )

    private class Variant(val memberName: String?, val value: Any, val confirmed: Boolean)

    fun cleanScalar(raw: Class<*>, alt: Boolean): Any? {
        if (Calendar::class.java.isAssignableFrom(raw)) {
            return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                timeInMillis = (if (alt) INSTANT_TWO else INSTANT_ONE).toEpochMilli()
            }
        }
        return CLEAN_SCALARS[raw]?.let { if (alt) it.second else it.first }
    }

    /**
     * Separator-free scalar distinct from [current] (never emits hyphenated `"-wow-probe"` text, and time pairs differ
     * in every field so coarse patterns like `"HH:mm"` or `"yyyy-MM-dd"` stay distinct).
     */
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

    /**
     * Checks that a stored declared type preserves its mutable `var`s and (when publicly constructible) its constructor
     * `val`s / Java final fields across a JSON round trip. Returns a refusal reason, or `null` when preserved or
     * undecided.
     */
    fun checkCustomMembers(
        instanceType: JavaType,
        wireType: JavaType,
        command: Boolean,
        reader: JsonMapper,
    ): String? {
        val base = DeclaredTypeSamples.sample(instanceType)
        if (base == null || !base.trusted) return null
        val (baseJson, baseBack) = roundTrip(command, instanceType, wireType, base.value, reader) ?: return null
        val ctx = Context(instanceType, wireType, command, reader, base.value, baseJson, baseBack)
        val mutableNames = HashSet<String>()
        for (member in AssignableMembers.of(instanceType)) {
            mutableNames += member.name
            val slot = member.snapshotSlot
            if (slot != null && isLostMutable(ctx, slot)) {
                return "its custom serializer/reader does not preserve mutable member ${member.name} " +
                    "across a JSON round trip"
            }
        }
        val ctor = publicKotlinCtor(instanceType.rawClass)
        if (ctor != null) {
            return checkKotlinCtorVals(ctx, ctor, mutableNames)
        }
        return checkJavaCtorMembers(ctx, mutableNames)
    }

    private fun checkKotlinCtorVals(ctx: Context, ctor: KFunction<Any>, mutableNames: Set<String>): String? {
        for (param in ctor.parameters) {
            val name = param.name
            if (name != null && name !in mutableNames && isLostCtorVal(ctx, name, param)) {
                return "its custom serializer/reader does not preserve member $name across a JSON round trip"
            }
        }
        return null
    }

    private fun checkJavaCtorMembers(ctx: Context, mutableNames: Set<String>): String? {
        val raw = ctx.instanceType.rawClass
        val fields = readableJavaFields(raw, mutableNames)
        if (fields.isEmpty()) return null
        val tf = StateJson.mapper.typeFactory
        for (ctor in DeclaredTypeSamples.javaPublicCtors(raw)) {
            val paramTypes = ctor.genericParameterTypes.map { tf.resolveMemberType(it, ctx.instanceType.bindings) }
            val baseArgs = paramTypes.map { DeclaredTypeSamples.sample(it, depth = 1)?.value }
            if (baseArgs.any { it == null }) continue
            return checkJavaCtorArgs(ctx, ctor, paramTypes, baseArgs.filterNotNull(), fields)
        }
        return null
    }

    private fun checkJavaCtorArgs(
        ctx: Context,
        ctor: Constructor<*>,
        paramTypes: List<JavaType>,
        baseArgs: List<Any>,
        fields: List<Field>,
    ): String? {
        for (index in paramTypes.indices) {
            val altArg = distinctCleanValue(paramTypes[index], baseArgs[index], 0, preferAlt = true) ?: continue
            val args = baseArgs.toMutableList().also { it[index] = altArg }
            val rebuilt = attempt { ctor.newInstance(*args.toTypedArray()) } ?: continue
            val changedField = fields.firstOrNull { field ->
                !StateSnapshotProbe.valuesEqual(attempt { field.get(rebuilt) }, attempt { field.get(ctx.baseValue) })
            } ?: continue
            val reader: (Any) -> Any? = { target -> changedField.get(target) }
            if (lostAfterRoundTrip(ctx, rebuilt, attempt { changedField.get(rebuilt) }, reader)) {
                return "its custom serializer/reader does not preserve member ${changedField.name} " +
                    "across a JSON round trip"
            }
        }
        return null
    }

    private fun readableJavaFields(raw: Class<*>, skip: Set<String>): List<Field> =
        generateSequence<Class<*>>(raw) { it.superclass }
            .takeWhile { !UnheldStateMembers.isPlatform(it) }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) && it.name !in skip }
            .onEach { attempt { it.isAccessible = true } }
            .toList()

    private fun isLostMutable(ctx: Context, slot: StateSnapshotProbe.Slot): Boolean {
        val v1 = attempt { slot.read(ctx.baseValue) }
        val v2 = distinctCleanValue(slot.valueType, v1, 0) ?: return false
        val fresh = DeclaredTypeSamples.sample(ctx.instanceType)?.value ?: return false
        val changed = attempt {
            slot.write(fresh, v2)
            slot.read(fresh)
        }
        return !StateSnapshotProbe.valuesEqual(changed, v1) && lostAfterRoundTrip(ctx, fresh, changed, slot.read)
    }

    private fun isLostCtorVal(ctx: Context, name: String, param: KParameter): Boolean {
        val propReader = DeclaredTypeSamples.propertyReader(ctx.instanceType, name)
        val paramType = StateSnapshotProbe.resolveKType(param.type, ctx.instanceType.bindings)
        if (propReader == null || paramType == null) return false
        val v1 = attempt { propReader(ctx.baseValue) }
        val v2 = distinctCleanValue(paramType, v1, 0) ?: return false
        val rebuilt = DeclaredTypeSamples.rebuildKotlinWith(ctx.instanceType, name, v2) ?: return false
        val changed = attempt { propReader(rebuilt) }
        return !StateSnapshotProbe.valuesEqual(changed, v1) && lostAfterRoundTrip(ctx, rebuilt, changed, propReader)
    }

    private fun lostAfterRoundTrip(
        ctx: Context,
        mutated: Any,
        expectedMember: Any?,
        readMember: (Any) -> Any?,
    ): Boolean {
        val (json2, back2) = roundTrip(ctx.command, ctx.instanceType, ctx.wireType, mutated, ctx.reader)
            ?: return false
        val readBack2 = attempt { readMember(back2) }
        if (StateSnapshotProbe.valuesEqual(readBack2, expectedMember)) return false
        val back1 = attempt { readMember(ctx.baseBack) }
        return StateSnapshotProbe.valuesEqual(readBack2, back1) || sameJson(ctx.baseJson, json2, ctx.reader)
    }

    /**
     * Verifies a declared property whose read-back value did not equal [expectedValue] by comparing its written JSON
     * subtree, checking that varying the property (or its domain members) actually changes that JSON subtree, and
     * isolating non-determinism checks to the property's own subtree rather than the whole owner.
     */
    @Suppress("LongParameterList", "ReturnCount")
    fun verifyPropertySubtree(
        command: Boolean,
        ownerType: JavaType,
        ownerInstance: Any,
        internalName: String,
        wireName: String,
        propType: JavaType,
        expectedValue: Any?,
        writtenJson: String,
        actualOwner: Any,
        reader: JsonMapper,
        trusted: Boolean,
        unprobedKey: String,
        unprobedLabel: String,
    ): DeclaredTypeProbe.Outcome {
        val expectedNode = subtreeOf(writtenJson, wireName, reader)
        val rewrittenNode = writtenSubtree(command, ownerType, actualOwner, wireName, reader)
        if (expectedNode != null && expectedNode == rewrittenNode) {
            return verifyPropertySensitivity(
                command,
                ownerType,
                internalName,
                wireName,
                propType,
                expectedValue,
                expectedNode,
                reader,
                unprobedKey,
                unprobedLabel,
            )
        }
        val secondNode = writtenSubtree(command, ownerType, ownerInstance, wireName, reader)
        if (expectedNode != null && secondNode != expectedNode) {
            return DeclaredTypeProbe.Outcome.Unprobed(
                unprobedKey,
                unprobedLabel,
                "its serializer produces non-deterministic JSON across writes",
            )
        }
        return mismatchOutcome(trusted, unprobedKey, unprobedLabel)
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun verifyPropertySensitivity(
        command: Boolean,
        ownerType: JavaType,
        internalName: String,
        wireName: String,
        propType: JavaType,
        expectedValue: Any?,
        expectedNode: JsonNode,
        reader: JsonMapper,
        unprobedKey: String,
        unprobedLabel: String,
    ): DeclaredTypeProbe.Outcome {
        val variants = distinctPropertyVariants(propType, expectedValue)
        var verifiedAny = false
        var undecided = false
        for (variant in variants) {
            val altOwner = DeclaredTypeSamples.installProperty(ownerType, internalName, variant.value) ?: continue
            val altNode = writtenSubtree(command, ownerType, altOwner, wireName, reader) ?: continue
            if (altNode == expectedNode) {
                if (!variant.confirmed) {
                    undecided = true
                    continue
                }
                val reason = if (variant.memberName != null) {
                    "its custom serializer/reader does not preserve member ${variant.memberName} " +
                        "across a JSON round trip"
                } else {
                    "Wow's JSON read back a different value than it wrote of it"
                }
                return DeclaredTypeProbe.Outcome.Refused(reason)
            }
            verifiedAny = true
        }
        return if (verifiedAny && !undecided) {
            DeclaredTypeProbe.Outcome.Passed
        } else {
            DeclaredTypeProbe.Outcome.Unprobed(
                unprobedKey,
                unprobedLabel,
                "its property serializer could not be verified for member preservation",
            )
        }
    }

    private fun distinctPropertyVariants(propType: JavaType, current: Any?): List<Variant> {
        val members = kotlinParamVariants(propType, current, 0)
        if (members.isNotEmpty()) return members
        val scalar = distinctCleanValue(propType, current, 0) ?: return emptyList()
        return listOf(Variant(null, scalar, confirmed = !StateSnapshotProbe.valuesEqual(scalar, current)))
    }

    private fun kotlinParamVariants(type: JavaType, current: Any?, depth: Int): List<Variant> {
        val ctor = publicKotlinCtor(type.rawClass) ?: return emptyList()
        return ctor.parameters.mapNotNull { param ->
            val name = param.name
            val paramType = StateSnapshotProbe.resolveKType(param.type, type.bindings)
            if (name == null || paramType == null) return@mapNotNull null
            val propReader = DeclaredTypeSamples.propertyReader(type, name)
            val currentVal = if (current != null && propReader != null) attempt { propReader(current) } else null
            val altVal = distinctCleanValue(paramType, currentVal, depth, preferAlt = propReader == null)
            val rebuilt = altVal?.let { DeclaredTypeSamples.rebuildKotlinWith(type, name, it) }
                ?: return@mapNotNull null
            if (propReader != null && StateSnapshotProbe.valuesEqual(attempt { propReader(rebuilt) }, currentVal)) {
                return@mapNotNull null
            }
            Variant(name, rebuilt, confirmed = propReader != null)
        }
    }

    private fun distinctCleanValue(
        type: JavaType,
        current: Any?,
        depth: Int,
        preferAlt: Boolean = false,
    ): Any? {
        if (depth > MAX_VARIANT_DEPTH) return null
        val raw = type.rawClass
        distinctCleanScalar(raw, current, preferAlt)?.let { return it }
        kotlinParamVariants(type, current, depth + 1).firstOrNull()?.value?.let { return it }
        val concrete = current?.javaClass
        if (concrete != null && concrete != raw) {
            return distinctCleanValue(StateJson.mapper.constructType(concrete), current, depth + 1, preferAlt)
        }
        return null
    }

    private fun publicKotlinCtor(raw: Class<*>): KFunction<Any>? {
        if (!raw.isAnnotationPresent(Metadata::class.java) || UnheldStateMembers.isPlatform(raw)) return null
        return attempt { raw.kotlin.primaryConstructor }?.takeIf {
            it.visibility == KVisibility.PUBLIC && it.parameters.isNotEmpty()
        }
    }

    private fun writtenSubtree(
        command: Boolean,
        ownerType: JavaType,
        ownerValue: Any,
        wireName: String,
        reader: JsonMapper,
    ): JsonNode? = writeValue(command, ownerType, ownerValue, reader).getOrNull()
        ?.let { subtreeOf(it, wireName, reader) }

    /**
     * Extracts [wireName]'s JSON subtree from [json], falling back to the whole root tree when [wireName] is absent
     * (e.g. `WRAPPER_OBJECT`, `WRAPPER_ARRAY`, or `@JsonUnwrapped`) so `null == null` can never pass a mismatch.
     */
    private fun subtreeOf(json: String, wireName: String, reader: JsonMapper): JsonNode? = attempt {
        val tree = reader.readTree(json)
        tree.get(wireName) ?: tree
    }

    fun isNonDeterministic(
        command: Boolean,
        probeType: JavaType,
        probeValue: Any,
        firstJson: String,
        reader: JsonMapper,
    ): Boolean {
        val second = writeValue(command, probeType, probeValue, reader).getOrNull() ?: return false
        return attempt { reader.readTree(second) != reader.readTree(firstJson) } == true
    }

    fun mismatchOutcome(trusted: Boolean, key: String, label: String): DeclaredTypeProbe.Outcome = if (trusted) {
        DeclaredTypeProbe.Outcome.Refused("Wow's JSON read back a different value than it wrote of it")
    } else {
        DeclaredTypeProbe.Outcome.Unprobed(
            key,
            label,
            "Wow's JSON read back a different value for the synthetic sample the build made",
        )
    }

    private fun roundTrip(
        command: Boolean,
        instanceType: JavaType,
        wireType: JavaType,
        value: Any,
        reader: JsonMapper,
    ): Pair<String, Any>? {
        val boxed = wireType != instanceType
        val probeType = if (boxed) {
            reader.typeFactory.constructParametricType(DeclaredTypeProbe.UnionBox::class.java, wireType)
        } else {
            wireType
        }
        val probeValue = if (boxed) DeclaredTypeProbe.UnionBox(value) else value
        val json = writeValue(command, probeType, probeValue, reader).getOrNull() ?: return null
        val back = readValue(probeType, json, reader).getOrNull() ?: return null
        val actual = if (boxed) (back as DeclaredTypeProbe.UnionBox<*>).value else back
        return actual?.let { json to it }
    }

    fun writeValue(command: Boolean, type: JavaType, value: Any, reader: JsonMapper): Result<String> =
        UnprobedClasses.runProbe(reader::clearCaches) {
            if (command) {
                CommandBodyJson.text(value, type)
            } else {
                reader.writerFor(type).writeValueAsString(value)
            }
        }

    fun readValue(type: JavaType, json: String, reader: JsonMapper): Result<Any?> =
        UnprobedClasses.runProbe(reader::clearCaches) {
            reader.readerFor(type).readValue<Any?>(json)
        }

    private fun sameJson(first: String, second: String, reader: JsonMapper): Boolean =
        attempt { reader.readTree(first) == reader.readTree(second) } == true
}
