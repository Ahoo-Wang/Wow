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
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KVisibility
import kotlin.reflect.full.primaryConstructor

/**
 * Member-preservation and property-subtree fidelity checks for [DeclaredTypeProbe] (#10389).
 *
 * Uses separator-free clean values (`"wowprobe1"`/`"wowprobe2"`, `23`/`24`) and trusts only public constructors, so
 * derived fields behind private constructors, hyphen-joined `@JsonValue` types, and canonicalizing writers (such as
 * uppercase or `BigDecimal.setScale(2)`) are never falsely refused, while genuine member drops are still caught.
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

    /**
     * Checks that a stored declared type preserves its mutable `var`s and (when publicly constructible) its constructor
     * `val`s across a JSON round trip. Returns a refusal reason, or `null` when preserved or undecided.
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
        val ctor = publicKotlinCtor(instanceType.rawClass) ?: return null
        for (param in ctor.parameters) {
            val name = param.name
            if (name != null && name !in mutableNames && isLostCtorVal(ctx, name, param)) {
                return "its custom serializer/reader does not preserve member $name across a JSON round trip"
            }
        }
        return null
    }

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
        for ((memberName, altProp) in variants) {
            val altOwner = DeclaredTypeSamples.installProperty(ownerType, internalName, altProp) ?: continue
            val altNode = writtenSubtree(command, ownerType, altOwner, wireName, reader) ?: continue
            if (altNode == expectedNode) {
                val reason = if (memberName != null) {
                    "its custom serializer/reader does not preserve member $memberName across a JSON round trip"
                } else {
                    "Wow's JSON read back a different value than it wrote of it"
                }
                return DeclaredTypeProbe.Outcome.Refused(reason)
            }
            verifiedAny = true
        }
        return if (verifiedAny) {
            DeclaredTypeProbe.Outcome.Passed
        } else {
            DeclaredTypeProbe.Outcome.Unprobed(
                unprobedKey,
                unprobedLabel,
                "its property serializer could not be verified for member preservation",
            )
        }
    }

    private fun distinctPropertyVariants(propType: JavaType, current: Any?): List<Pair<String?, Any>> {
        val members = kotlinParamVariants(propType, current, 0)
        if (members.isNotEmpty()) return members
        val scalar = distinctCleanValue(propType, current, 0) ?: return emptyList()
        return listOf(null to scalar)
    }

    private fun kotlinParamVariants(type: JavaType, current: Any?, depth: Int): List<Pair<String, Any>> {
        val ctor = publicKotlinCtor(type.rawClass) ?: return emptyList()
        return ctor.parameters.mapNotNull { param ->
            val name = param.name
            val paramType = StateSnapshotProbe.resolveKType(param.type, type.bindings)
            if (name == null || paramType == null) return@mapNotNull null
            val currentVal = current?.let { c -> DeclaredTypeSamples.propertyReader(type, name)?.invoke(c) }
            val altVal = distinctCleanValue(paramType, currentVal, depth)
            val rebuilt = altVal?.let { DeclaredTypeSamples.rebuildKotlinWith(type, name, it) }
            rebuilt?.let { name to it }
        }
    }

    private fun distinctCleanValue(type: JavaType, current: Any?, depth: Int): Any? {
        if (depth > MAX_VARIANT_DEPTH) return null
        val raw = type.rawClass
        DeclaredTypeSamples.distinctCleanScalar(raw, current)?.let { return it }
        kotlinParamVariants(type, current, depth + 1).firstOrNull()?.second?.let { return it }
        val concrete = current?.javaClass
        if (concrete != null && concrete != raw) {
            return distinctCleanValue(StateJson.mapper.constructType(concrete), current, depth + 1)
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
