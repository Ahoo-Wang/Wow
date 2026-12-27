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
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples.Sample
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.math.BigDecimal
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaField

/**
 * Member-preservation and property-subtree fidelity checks for [DeclaredTypeProbe] (#10389).
 *
 * Uses separator-free clean values (`"wowprobe1"`/`"wowprobe2"`, `23`/`24`, and time pairs differing in every field),
 * varies one leaf at a time (recursing into containers and nested constructor members), and trusts only public
 * constructors, so derived fields behind private constructors, hyphen-joined `@JsonValue` types, coarse time formats
 * (`HH:mm`, `yyyy-MM-dd`), plain-parameter opaque types, and canonicalizing writers are never falsely refused, while
 * genuine member drops (including inside containers/nested objects, Java records, and final-field classes) are caught.
 */
internal object DeclaredTypeFidelity {
    private class Context(
        val instanceType: JavaType,
        val wireType: JavaType,
        val command: Boolean,
        val reader: JsonMapper,
        val baseValue: Any,
        val baseJson: String,
        val baseBack: Any,
    )

    private enum class MemberOutcome { PRESERVED, CANONICALIZED, LOST, UNDECIDED }

    sealed interface MemberResult {
        data object Preserved : MemberResult
        data class Refused(val reason: String) : MemberResult
        data class Unprobed(val reason: String) : MemberResult
    }

    fun cleanScalar(raw: Class<*>, alt: Boolean): Any? = DeclaredTypeVariants.cleanScalar(raw, alt)

    fun distinctCleanScalar(raw: Class<*>, current: Any?, preferAlt: Boolean = false): Any? =
        DeclaredTypeVariants.distinctCleanScalar(raw, current, preferAlt)

    /**
     * Checks that a declared type preserves its mutable `var`s and (when publicly constructible) its constructor
     * `val`s / Java final fields across a JSON round trip. Returns [MemberResult.Refused] on confirmed loss,
     * [MemberResult.Unprobed] when the base sample fails or a differing member cannot be confirmed, and
     * [MemberResult.Preserved] otherwise.
     */
    @Suppress("ReturnCount")
    fun checkCustomMembers(
        instanceType: JavaType,
        wireType: JavaType,
        command: Boolean,
        reader: JsonMapper,
        baseSample: Sample? = null,
    ): MemberResult {
        val base = baseSample ?: DeclaredTypeSamples.sample(instanceType) ?: return MemberResult.Preserved
        val (baseJson, baseBack) = roundTrip(command, instanceType, wireType, base.value, reader)
            ?: return MemberResult.Unprobed("its base sample could not be round-tripped for member verification")
        if (!base.trusted) {
            return if (hasDifferingReadableMember(base.value, baseBack)) {
                MemberResult.Unprobed("its custom serializer/reader changed a member behind a non-public constructor")
            } else {
                MemberResult.Preserved
            }
        }
        val ctx = Context(instanceType, wireType, command, reader, base.value, baseJson, baseBack)
        val mutableNames = HashSet<String>()
        val (lostMutable, anyUndecided) = checkMutableMembers(ctx, mutableNames)
        if (lostMutable != null) return MemberResult.Refused(lostMutable)
        val ctor = DeclaredTypeLeafVariants.publicKotlinCtor(instanceType.rawClass)
        val ctorResult = if (ctor != null) {
            checkKotlinCtorVals(ctx, ctor, mutableNames)
        } else {
            checkJavaCtorMembers(ctx, mutableNames)
        }
        return when {
            ctorResult !is MemberResult.Preserved -> ctorResult
            anyUndecided -> MemberResult.Unprobed("the build could not vary a member that changed on round trip")
            else -> MemberResult.Preserved
        }
    }

    private fun checkMutableMembers(
        ctx: Context,
        mutableNames: MutableSet<String>,
    ): Pair<String?, Boolean> {
        var anyUndecided = false
        for (member in AssignableMembers.of(ctx.instanceType)) {
            mutableNames += member.name
            val slot = member.snapshotSlot ?: continue
            val (outcome, lostName) = checkMutable(ctx, member.name, slot)
            when (outcome) {
                MemberOutcome.LOST -> return (
                    "its custom serializer/reader does not preserve mutable member ${lostName ?: member.name} " +
                        "across a JSON round trip"
                    ) to anyUndecided
                MemberOutcome.UNDECIDED -> anyUndecided = true
                MemberOutcome.PRESERVED, MemberOutcome.CANONICALIZED -> Unit
            }
        }
        return null to anyUndecided
    }

    private fun checkKotlinCtorVals(ctx: Context, ctor: KFunction<Any>, mutableNames: Set<String>): MemberResult {
        var anyUndecided = false
        for (param in ctor.parameters) {
            val name = param.name ?: continue
            if (name in mutableNames) continue
            val (outcome, lostName) = checkCtorVal(ctx, name, param)
            when (outcome) {
                MemberOutcome.LOST -> return MemberResult.Refused(
                    "its custom serializer/reader does not preserve member ${lostName ?: name} " +
                        "across a JSON round trip",
                )
                MemberOutcome.UNDECIDED -> anyUndecided = true
                MemberOutcome.PRESERVED, MemberOutcome.CANONICALIZED -> Unit
            }
        }
        return if (anyUndecided) {
            MemberResult.Unprobed("the build could not vary a constructor member that changed on round trip")
        } else {
            MemberResult.Preserved
        }
    }

    private fun checkJavaCtorMembers(ctx: Context, mutableNames: Set<String>): MemberResult {
        val raw = ctx.instanceType.rawClass
        val fields = readableJavaFields(raw, mutableNames)
        if (fields.isEmpty()) return MemberResult.Preserved
        val tf = StateJson.mapper.typeFactory
        for (ctor in DeclaredTypeSamples.javaPublicCtors(raw)) {
            val paramTypes = ctor.genericParameterTypes.map { tf.resolveMemberType(it, ctx.instanceType.bindings) }
            val baseArgs = paramTypes.map { DeclaredTypeSamples.sample(it, depth = 1)?.value }
            if (baseArgs.any { it == null }) continue
            return checkJavaCtorArgs(ctx, ctor, paramTypes, baseArgs.filterNotNull(), fields)
        }
        return if (hasDifferingReadableMember(ctx.baseValue, ctx.baseBack)) {
            MemberResult.Unprobed("its custom serializer/reader changed a member behind a non-public constructor")
        } else {
            MemberResult.Preserved
        }
    }

    private fun checkJavaCtorArgs(
        ctx: Context,
        ctor: Constructor<*>,
        paramTypes: List<JavaType>,
        baseArgs: List<Any>,
        fields: List<Field>,
    ): MemberResult {
        var anyUndecided = false
        for (index in paramTypes.indices) {
            val variants = DeclaredTypeLeafVariants.leafVariants(
                paramTypes[index],
                baseArgs[index],
                0,
                preferAlt = true,
            )
            if (variants.hadUnvaried || variants.variants.isEmpty()) anyUndecided = true
            for (variant in variants.variants) {
                val args = baseArgs.toMutableList().also { it[index] = variant.value }
                when (val result = probeJavaCtorVariant(ctx, ctor, args, fields, paramTypes[index])) {
                    is MemberResult.Refused -> return result
                    is MemberResult.Unprobed -> anyUndecided = true
                    MemberResult.Preserved -> Unit
                }
            }
        }
        return if (anyUndecided && hasDifferingReadableMember(ctx.baseValue, ctx.baseBack)) {
            MemberResult.Unprobed("the build could not vary a member that changed on round trip")
        } else {
            MemberResult.Preserved
        }
    }

    private fun probeJavaCtorVariant(
        ctx: Context,
        ctor: Constructor<*>,
        args: List<Any>,
        fields: List<Field>,
        paramType: JavaType,
    ): MemberResult {
        val rebuilt = attempt { ctor.newInstance(*args.toTypedArray()) } ?: return MemberResult.Unprobed("")
        val changedField = fields.firstOrNull { field ->
            !StateSnapshotProbe.valuesEqual(attempt { field.get(rebuilt) }, attempt { field.get(ctx.baseValue) })
        } ?: return MemberResult.Preserved
        val reader: (Any) -> Any? = { target -> changedField.get(target) }
        return when (probeVariant(ctx, rebuilt, attempt { changedField.get(rebuilt) }, reader)) {
            MemberOutcome.LOST -> MemberResult.Refused(
                "its custom serializer/reader does not preserve member ${changedField.name} across a JSON round trip",
            )
            MemberOutcome.PRESERVED -> MemberResult.Preserved
            MemberOutcome.CANONICALIZED ->
                if (acceptsCanonicalized(paramType.rawClass)) MemberResult.Preserved else MemberResult.Unprobed("")
            MemberOutcome.UNDECIDED -> MemberResult.Unprobed("")
        }
    }

    private fun hasDifferingReadableMember(expected: Any, actual: Any): Boolean {
        if (expected.javaClass != actual.javaClass) return true
        val raw = expected.javaClass
        if (raw.isAnnotationPresent(Metadata::class.java) && !UnheldStateMembers.isPlatform(raw)) {
            val props = attempt { raw.kotlin.memberProperties }.orEmpty().filter { it.javaField != null }
            if (props.any { prop ->
                    val v1 = attempt { prop.apply { isAccessible = true }.getter.call(expected) }
                    val v2 = attempt { prop.apply { isAccessible = true }.getter.call(actual) }
                    !StateSnapshotProbe.valuesEqual(v1, v2)
                }
            ) {
                return true
            }
        }
        return readableJavaFields(raw, emptySet()).any { field ->
            !StateSnapshotProbe.valuesEqual(attempt { field.get(expected) }, attempt { field.get(actual) })
        }
    }

    private fun readableJavaFields(raw: Class<*>, skip: Set<String>): List<Field> =
        generateSequence<Class<*>>(raw) { it.superclass }
            .takeWhile { !UnheldStateMembers.isPlatform(it) }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) && it.name !in skip }
            .onEach { attempt { it.isAccessible = true } }
            .toList()

    private fun freshCopy(ctx: Context): Any? {
        val boxed = ctx.wireType != ctx.instanceType
        val probeType = if (boxed) {
            ctx.reader.typeFactory.constructParametricType(DeclaredTypeProbe.UnionBox::class.java, ctx.wireType)
        } else {
            ctx.wireType
        }
        val reread = readValue(probeType, ctx.baseJson, ctx.reader).getOrNull()
        val unwrapped = if (boxed) (reread as? DeclaredTypeProbe.UnionBox<*>)?.value else reread
        return unwrapped ?: DeclaredTypeSamples.sample(ctx.instanceType)?.value
    }

    private fun checkMutable(
        ctx: Context,
        name: String,
        slot: StateSnapshotProbe.Slot,
    ): Pair<MemberOutcome, String?> {
        val v1 = attempt { slot.read(ctx.baseValue) }
        val baseDiffers = !canonicalEqual(v1, attempt { slot.read(ctx.baseBack) })
        val resolved = DeclaredTypeLeafVariants.leafVariants(slot.valueType, v1, 0, prefix = name)
        return runMemberVariants(
            resolved,
            name,
            baseDiffers,
            acceptsCanonicalized(slot.valueType.rawClass)
        ) { altValue ->
            tryMutableVariant(ctx, slot, v1, altValue)
        }
    }

    private fun tryMutableVariant(
        ctx: Context,
        slot: StateSnapshotProbe.Slot,
        v1: Any?,
        altValue: Any,
    ): MemberOutcome? {
        val fresh = freshCopy(ctx) ?: return MemberOutcome.UNDECIDED
        val changed = attempt {
            slot.write(fresh, altValue)
            slot.read(fresh)
        }
        if (StateSnapshotProbe.valuesEqual(changed, v1)) return null
        return probeVariant(ctx, fresh, changed, slot.read)
    }

    private fun checkCtorVal(ctx: Context, name: String, param: KParameter): Pair<MemberOutcome, String?> {
        val propReader = DeclaredTypeSamples.propertyReader(ctx.instanceType, name)
        val paramType = StateSnapshotProbe.resolveKType(param.type, ctx.instanceType.bindings)
        if (propReader == null || paramType == null) return MemberOutcome.PRESERVED to null
        val v1 = attempt { propReader(ctx.baseValue) }
        val baseDiffers = !canonicalEqual(v1, attempt { propReader(ctx.baseBack) })
        val resolved = DeclaredTypeLeafVariants.leafVariants(paramType, v1, 0, prefix = name)
        return runMemberVariants(resolved, name, baseDiffers, acceptsCanonicalized(paramType.rawClass)) { altValue ->
            tryCtorVariant(ctx, name, v1, altValue, propReader)
        }
    }

    private fun runMemberVariants(
        resolved: DeclaredTypeLeafVariants.ParamVariants,
        fallbackName: String,
        baseDiffers: Boolean,
        scalar: Boolean,
        tryVariant: (Any) -> MemberOutcome?,
    ): Pair<MemberOutcome, String?> {
        var anyFailed = resolved.hadUnvaried || resolved.variants.isEmpty()
        var anySurvived = false
        for (variant in resolved.variants) {
            when (tryVariant(variant.value)) {
                MemberOutcome.LOST -> return MemberOutcome.LOST to (variant.memberName ?: fallbackName)
                MemberOutcome.UNDECIDED -> anyFailed = true
                MemberOutcome.CANONICALIZED -> if (scalar) anySurvived = true else anyFailed = true
                MemberOutcome.PRESERVED -> anySurvived = true
                null -> Unit
            }
        }
        val outcome = if (baseDiffers && (anyFailed || !anySurvived)) MemberOutcome.UNDECIDED else MemberOutcome.PRESERVED
        return outcome to null
    }

    private fun tryCtorVariant(
        ctx: Context,
        name: String,
        v1: Any?,
        altValue: Any,
        propReader: (Any) -> Any?,
    ): MemberOutcome? {
        val rebuilt = DeclaredTypeSamples.rebuildKotlinFrom(ctx.instanceType, ctx.baseValue, name, altValue)
            ?: return MemberOutcome.UNDECIDED
        val changed = attempt { propReader(rebuilt) }
        if (StateSnapshotProbe.valuesEqual(changed, v1)) return null
        return probeVariant(ctx, rebuilt, changed, propReader)
    }

    private fun probeVariant(
        ctx: Context,
        mutated: Any,
        expectedMember: Any?,
        readMember: (Any) -> Any?,
    ): MemberOutcome {
        val (json2, back2) = roundTrip(ctx.command, ctx.instanceType, ctx.wireType, mutated, ctx.reader)
            ?: return MemberOutcome.UNDECIDED
        val readBack2 = attempt { readMember(back2) }
        if (canonicalEqual(readBack2, expectedMember)) return MemberOutcome.PRESERVED
        val back1 = attempt { readMember(ctx.baseBack) }
        if (StateSnapshotProbe.valuesEqual(readBack2, back1) || sameJson(ctx.baseJson, json2, ctx.reader)) {
            return MemberOutcome.LOST
        }
        return MemberOutcome.CANONICALIZED
    }

    private fun canonicalEqual(a: Any?, b: Any?): Boolean =
        (a is BigDecimal && b is BigDecimal && a.compareTo(b) == 0) || StateSnapshotProbe.valuesEqual(a, b)

    private fun acceptsCanonicalized(raw: Class<*>): Boolean =
        isScalarType(raw) || attempt { raw.getMethod("equals", Any::class.java).declaringClass == Any::class.java } == true

    private fun isScalarType(raw: Class<*>): Boolean =
        raw.isPrimitive ||
            raw.isEnum ||
            raw == String::class.java ||
            Number::class.java.isAssignableFrom(raw) ||
            DeclaredTypeVariants.cleanScalar(raw, alt = false) != null

    /**
     * Verifies a declared property whose read-back value did not equal [expectedValue] by comparing its written JSON
     * subtree, checking that varying each leaf of the property actually changes that JSON subtree, and isolating
     * non-determinism checks to the property's own subtree rather than the whole owner.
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
        val resolved = DeclaredTypeLeafVariants.leafVariants(propType, expectedValue, 0)
        var verifiedAny = false
        var undecided = resolved.hadUnvaried
        for (variant in resolved.variants) {
            val altOwner = DeclaredTypeSamples.installProperty(ownerType, internalName, variant.value)
            if (altOwner == null) {
                undecided = true
                continue
            }
            val altNode = writtenSubtree(command, ownerType, altOwner, wireName, reader)
            if (altNode == null) {
                undecided = true
                continue
            }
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
