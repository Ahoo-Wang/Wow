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
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaField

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

    private class ParamVariants(val variants: List<Variant>, val hadUnvaried: Boolean)

    private enum class MemberOutcome { PRESERVED, LOST, UNDECIDED }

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
     * [MemberResult.Unprobed] when a member changed behind a non-public constructor or unvaried type, and
     * [MemberResult.Preserved] otherwise.
     */
    private fun checkMutableMembers(
        ctx: Context,
        mutableNames: MutableSet<String>,
    ): Pair<String?, Boolean> {
        var anyUndecided = false
        for (member in AssignableMembers.of(ctx.instanceType)) {
            mutableNames += member.name
            val slot = member.snapshotSlot ?: continue
            when (checkMutable(ctx, slot)) {
                MemberOutcome.LOST -> return (
                    "its custom serializer/reader does not preserve mutable member ${member.name} " +
                        "across a JSON round trip"
                    ) to anyUndecided
                MemberOutcome.UNDECIDED -> anyUndecided = true
                MemberOutcome.PRESERVED -> Unit
            }
        }
        return null to anyUndecided
    }

    @Suppress("ReturnCount")
    fun checkCustomMembers(
        instanceType: JavaType,
        wireType: JavaType,
        command: Boolean,
        reader: JsonMapper,
        baseSample: DeclaredTypeSamples.Sample? = null,
    ): MemberResult {
        val base = baseSample ?: DeclaredTypeSamples.sample(instanceType) ?: return MemberResult.Preserved
        val (baseJson, baseBack) = roundTrip(command, instanceType, wireType, base.value, reader)
            ?: return MemberResult.Preserved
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
        val ctor = publicKotlinCtor(instanceType.rawClass)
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

    private fun checkKotlinCtorVals(ctx: Context, ctor: KFunction<Any>, mutableNames: Set<String>): MemberResult {
        var anyUndecided = false
        for (param in ctor.parameters) {
            val name = param.name ?: continue
            if (name in mutableNames) continue
            when (checkCtorVal(ctx, name, param)) {
                MemberOutcome.LOST -> return MemberResult.Refused(
                    "its custom serializer/reader does not preserve member $name across a JSON round trip",
                )
                MemberOutcome.UNDECIDED -> anyUndecided = true
                MemberOutcome.PRESERVED -> Unit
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
        val ctors = DeclaredTypeSamples.javaPublicCtors(raw)
        for (ctor in ctors) {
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
            val altArg = distinctCleanValue(paramTypes[index], baseArgs[index], 0, preferAlt = true)
            if (altArg == null) {
                anyUndecided = true
                continue
            }
            val args = baseArgs.toMutableList().also { it[index] = altArg }
            val rebuilt = attempt { ctor.newInstance(*args.toTypedArray()) } ?: continue
            val changedField = fields.firstOrNull { field ->
                !StateSnapshotProbe.valuesEqual(attempt { field.get(rebuilt) }, attempt { field.get(ctx.baseValue) })
            } ?: continue
            val reader: (Any) -> Any? = { target -> changedField.get(target) }
            if (lostAfterRoundTrip(ctx, rebuilt, attempt { changedField.get(rebuilt) }, reader)) {
                return MemberResult.Refused(
                    "its custom serializer/reader does not preserve member ${changedField.name} " +
                        "across a JSON round trip",
                )
            }
        }
        return if (anyUndecided && hasDifferingReadableMember(ctx.baseValue, ctx.baseBack)) {
            MemberResult.Unprobed("the build could not vary a member that changed on round trip")
        } else {
            MemberResult.Preserved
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

    private fun isContainerType(raw: Class<*>): Boolean =
        raw.isArray ||
            Collection::class.java.isAssignableFrom(raw) ||
            Map::class.java.isAssignableFrom(raw) ||
            Optional::class.java.isAssignableFrom(raw) ||
            AtomicReference::class.java.isAssignableFrom(raw)

    private fun checkMutable(ctx: Context, slot: StateSnapshotProbe.Slot): MemberOutcome {
        val v1 = attempt { slot.read(ctx.baseValue) }
        val v2 = distinctCleanValue(slot.valueType, v1, 0)
            ?: if (isContainerType(slot.valueType.rawClass)) {
                slot.kotlinType?.let { StateSnapshotProbe.distinctForKType(it, v1, 0, slot.memberBindings) }
                    ?: StateSnapshotProbe.distinctForJavaType(slot.valueType, v1, 0)
            } else {
                null
            }
        if (v2 == null) {
            val back1 = attempt { slot.read(ctx.baseBack) }
            return if (StateSnapshotProbe.valuesEqual(v1, back1)) MemberOutcome.PRESERVED else MemberOutcome.UNDECIDED
        }
        val fresh = DeclaredTypeSamples.sample(ctx.instanceType)?.value ?: return MemberOutcome.PRESERVED
        val changed = attempt {
            slot.write(fresh, v2)
            slot.read(fresh)
        }
        return if (!StateSnapshotProbe.valuesEqual(changed, v1) && lostAfterRoundTrip(ctx, fresh, changed, slot.read)) {
            MemberOutcome.LOST
        } else {
            MemberOutcome.PRESERVED
        }
    }

    private fun checkCtorVal(ctx: Context, name: String, param: KParameter): MemberOutcome {
        val propReader = DeclaredTypeSamples.propertyReader(ctx.instanceType, name)
        val paramType = StateSnapshotProbe.resolveKType(param.type, ctx.instanceType.bindings)
        if (propReader == null || paramType == null) return MemberOutcome.PRESERVED
        val v1 = attempt { propReader(ctx.baseValue) }
        val v2 = distinctCleanValue(paramType, v1, 0)
            ?: if (isContainerType(paramType.rawClass)) {
                StateSnapshotProbe.distinctForKType(param.type, v1, 0, ctx.instanceType.bindings)
            } else {
                null
            }
        if (v2 == null) {
            val back1 = attempt { propReader(ctx.baseBack) }
            return if (StateSnapshotProbe.valuesEqual(v1, back1)) MemberOutcome.PRESERVED else MemberOutcome.UNDECIDED
        }
        val rebuilt = DeclaredTypeSamples.rebuildKotlinWith(ctx.instanceType, name, v2)
            ?: return MemberOutcome.PRESERVED
        val changed = attempt { propReader(rebuilt) }
        return if (!StateSnapshotProbe.valuesEqual(changed, v1) && lostAfterRoundTrip(ctx, rebuilt, changed, propReader)) {
            MemberOutcome.LOST
        } else {
            MemberOutcome.PRESERVED
        }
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
        val resolved = distinctPropertyVariants(propType, expectedValue)
        var verifiedAny = false
        var undecided = resolved.hadUnvaried
        for (variant in resolved.variants) {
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

    private fun distinctPropertyVariants(propType: JavaType, current: Any?): ParamVariants {
        val members = kotlinParamVariants(propType, current, 0)
        if (members.variants.isNotEmpty() || members.hadUnvaried) return members
        val scalar = distinctCleanValue(propType, current, 0)
            ?: return ParamVariants(emptyList(), hadUnvaried = false)
        return ParamVariants(
            listOf(Variant(null, scalar, confirmed = !StateSnapshotProbe.valuesEqual(scalar, current))),
            hadUnvaried = false,
        )
    }

    private fun kotlinParamVariants(type: JavaType, current: Any?, depth: Int): ParamVariants {
        val ctor = publicKotlinCtor(type.rawClass) ?: return ParamVariants(emptyList(), hadUnvaried = false)
        val variants = mutableListOf<Variant>()
        var hadUnvaried = false
        for (param in ctor.parameters) {
            val (variant, unvaried) = kotlinParamVariant(type, param, current, depth)
            if (unvaried) hadUnvaried = true
            if (variant != null) variants += variant
        }
        return ParamVariants(variants, hadUnvaried)
    }

    private fun kotlinParamVariant(
        type: JavaType,
        param: KParameter,
        current: Any?,
        depth: Int,
    ): Pair<Variant?, Boolean> {
        val name = param.name
        val paramType = StateSnapshotProbe.resolveKType(param.type, type.bindings)
        if (name == null || paramType == null) return null to true
        val propReader = DeclaredTypeSamples.propertyReader(type, name)
        val currentVal = if (current != null && propReader != null) attempt { propReader(current) } else null
        val altVal = distinctCleanValue(paramType, currentVal, depth, preferAlt = propReader == null)
            ?: if (isContainerType(paramType.rawClass)) {
                StateSnapshotProbe.distinctForKType(param.type, currentVal, depth, type.bindings)
            } else {
                null
            }
        val rebuilt = altVal?.let { DeclaredTypeSamples.rebuildKotlinWith(type, name, it) } ?: return null to true
        if (propReader != null && StateSnapshotProbe.valuesEqual(attempt { propReader(rebuilt) }, currentVal)) {
            return null to true
        }
        return Variant(name, rebuilt, confirmed = propReader != null) to false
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
        kotlinParamVariants(type, current, depth + 1).variants.firstOrNull()?.value?.let { return it }
        if (isContainerType(raw)) {
            StateSnapshotProbe.distinctForJavaType(type, current, depth)
                ?.takeIf { !StateSnapshotProbe.valuesEqual(it, current) }
                ?.let { return it }
        }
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
