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

import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.isValueClass
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeCollector.Target
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples.PropertySample
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples.Sample
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Modifier
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies that every class or readable property declared in `wow { schemaOverrides }` and reached in a readable
 * position of a state, event, or command actually round-trips through Wow's JSON (#10389): writes populated sample
 * instances (including every enum constant, every named/sealed subtype leaf, and `@JsonAnySetter` entries), reads them
 * back with the matching mapper (`StateJson.mapper` for states/events, `CommandBodyJson` + `WowJson.mapper` for
 * commands), and compares the value read back against what was written. Refuses structural/missing-reader failures,
 * non-synthetic codec failures, and value/member loss; tells [warn] once per class/property/leaf when no trustworthy
 * sample can be constructed or a custom codec rejects synthetic probe text. Service route payloads remain exempt.
 */
internal object DeclaredTypeProbe {
    private const val ANY_ENTRY_KEY = "wow_any"

    internal class UnionBox<T>(val value: T)

    private class PropertyCheck(
        val internalName: String,
        val wireName: String,
        val propType: JavaType,
        val expectedValue: Any?,
        val readProperty: (Any) -> Any?,
        val propMember: AnnotatedMember? = null,
        val isAnyEntry: Boolean = false,
    )

    private class ProbeResult(val outcome: Outcome, val sample: Sample)

    sealed interface Outcome {
        data object Passed : Outcome
        data class Refused(val reason: String) : Outcome
        data class Unprobed(val key: String, val label: String, val reason: String) : Outcome
    }

    fun requireRoundTrips(
        statesAndEvents: Collection<Class<*>>,
        commands: Collection<Class<*>>,
        declared: Set<String>,
        models: WrittenModels,
        warn: (String) -> Unit,
    ) {
        if (declared.isEmpty()) return
        val targets = LinkedHashMap<Target, MutableSet<String>>()
        statesAndEvents.distinct().forEach { root ->
            val model = models.of(root, StateJson.mapper, StateJson.mapper)
            DeclaredTypeCollector(model, command = false, declared, targets)
                .walk(model.root, root.name, readable = true)
        }
        commands.distinct().forEach { root ->
            val model = models.of(root, StateJson.mapper, WowJson.mapper)
            DeclaredTypeCollector(model, command = true, declared, targets)
                .walk(model.root, root.name, readable = true)
        }
        val problems = mutableListOf<String>()
        val warned = HashSet<String>()
        for ((target, paths) in targets) {
            val outcomes = runTarget(target)
            for (outcome in outcomes) {
                when (outcome) {
                    is Outcome.Passed -> Unit
                    is Outcome.Refused -> {
                        problems += "${paths.joinToString(", ")} (${targetLabel(target)}): ${outcome.reason}"
                        break
                    }
                    is Outcome.Unprobed -> if (warned.add(outcome.key)) {
                        warn(warning(outcome.label, outcome.reason))
                    }
                }
            }
        }
        check(problems.isEmpty()) { problem(problems) }
    }

    private fun targetLabel(target: Target): String = when (target) {
        is Target.Type -> target.instanceType.rawClass.name
        is Target.Property -> "${target.ownerType.rawClass.name}#${target.internalName}"
        is Target.AnyEntry -> "${target.ownerType.rawClass.name}{}"
    }

    private fun runTarget(target: Target): List<Outcome> = when (target) {
        is Target.Type -> runTypeTarget(target)
        is Target.Property -> runPropertyTarget(target)
        is Target.AnyEntry -> runAnyEntryTarget(target)
    }

    private fun runTypeTarget(target: Target.Type): List<Outcome> {
        val samples = DeclaredTypeVariants.allSamples(target.instanceType)
        val outcomes = mutableListOf<Outcome>()
        for (named in samples) {
            val baseKey = target.instanceType.rawClass.name
            val key = if (named.label != null) "$baseKey#${named.label}" else baseKey
            val label = if (named.label != null) {
                "declared type $baseKey (${named.label})"
            } else {
                "declared type $baseKey"
            }
            val sample = named.sample
            if (sample == null) {
                outcomes += Outcome.Unprobed(
                    key,
                    label,
                    named.unbuiltReason ?: UnprobedClasses.unbuiltReason(named.instanceType),
                )
                continue
            }
            val effectiveTarget = if (named.instanceType != target.instanceType) {
                target.copy(instanceType = named.instanceType)
            } else {
                target
            }
            val outcome = runTypeSample(effectiveTarget, sample, key, label, named.label)
            outcomes += outcome
            if (outcome is Outcome.Refused) return outcomes
        }
        return outcomes
    }

    private fun runTypeSample(
        target: Target.Type,
        sample: Sample,
        key: String,
        label: String,
        variantLabel: String?,
    ): Outcome {
        val result = probe(target, sample, null, key, label, allowRetry = true)
        if (result.outcome !is Outcome.Passed) return prefixRefusal(result.outcome, variantLabel)
        if (target.checkMembers && !UnheldStateMembers.isPlatform(target.instanceType.rawClass)) {
            val reader = if (target.command) WowJson.mapper else StateJson.mapper
            val member = DeclaredTypeFidelity.checkCustomMembers(
                target.instanceType,
                target.wireType,
                target.command,
                reader,
                result.sample,
            )
            when (member) {
                is DeclaredTypeFidelity.MemberResult.Preserved -> Unit
                is DeclaredTypeFidelity.MemberResult.Refused ->
                    return prefixRefusal(Outcome.Refused(member.reason), variantLabel)
                is DeclaredTypeFidelity.MemberResult.Unprobed ->
                    return Outcome.Unprobed(key, label, member.reason)
            }
        }
        return Outcome.Passed
    }

    private fun runPropertyTarget(target: Target.Property): List<Outcome> {
        val baseKey = "${target.ownerType.rawClass.name}#${target.internalName}"
        val baseLabel = "declared property $baseKey"
        val samples = DeclaredTypeVariants.allPropertySamples(
            target.ownerType,
            target.internalName,
            target.propType,
            target.propMember,
            target.extraSubTypes,
        )
        val outcomes = mutableListOf<Outcome>()
        for (named in samples) {
            val key = if (named.label != null) "$baseKey#${named.label}" else baseKey
            val label = if (named.label != null) "$baseLabel (${named.label})" else baseLabel
            val outcome = when (val populated = named.sample) {
                is PropertySample.Unbuilt -> Outcome.Unprobed(key, label, populated.reason)
                is PropertySample.Ready -> probe(
                    target = Target.Type(
                        target.ownerType,
                        target.ownerType,
                        target.command,
                        checkMembers = false,
                    ),
                    sample = Sample(populated.owner, populated.trusted),
                    propertyCheck = PropertyCheck(
                        target.internalName,
                        target.wireName,
                        target.propType,
                        populated.expectedValue,
                        populated.readProperty,
                        propMember = target.propMember,
                    ),
                    unprobedKey = key,
                    unprobedLabel = label,
                    allowRetry = true,
                ).outcome
            }
            val prefixed = prefixRefusal(outcome, named.label)
            outcomes += prefixed
            if (prefixed is Outcome.Refused) return outcomes
        }
        return outcomes
    }

    private fun runAnyEntryTarget(target: Target.AnyEntry): List<Outcome> {
        val baseKey = "${target.ownerType.rawClass.name}{}"
        val baseLabel = "declared @JsonAnySetter entry on ${target.ownerType.rawClass.name}"
        val entrySamples = DeclaredTypeVariants.allSamples(target.entryType)
        val outcomes = mutableListOf<Outcome>()
        for (named in entrySamples) {
            val key = if (named.label != null) "$baseKey#${named.label}" else baseKey
            val label = if (named.label != null) "$baseLabel (${named.label})" else baseLabel
            val entry = named.sample
            if (entry == null) {
                outcomes += Outcome.Unprobed(
                    key,
                    label,
                    named.unbuiltReason ?: UnprobedClasses.unbuiltReason(named.instanceType),
                )
                continue
            }
            val installed = DeclaredTypeVariants.installAnyEntry(target.ownerType, ANY_ENTRY_KEY, entry)
            if (installed == null) {
                outcomes += Outcome.Unprobed(key, label, "no @JsonAnySetter entry could be installed on the owner")
                continue
            }
            val check = PropertyCheck(
                internalName = ANY_ENTRY_KEY,
                wireName = ANY_ENTRY_KEY,
                propType = target.entryType,
                expectedValue = entry.value,
                readProperty = { owner -> DeclaredTypeVariants.readAnyEntry(owner, ANY_ENTRY_KEY)?.value },
                isAnyEntry = true,
            )
            val outcome = probe(
                target = Target.Type(target.ownerType, target.ownerType, target.command, checkMembers = false),
                sample = installed,
                propertyCheck = check,
                unprobedKey = key,
                unprobedLabel = label,
                allowRetry = true,
            ).outcome
            val prefixed = prefixRefusal(outcome, named.label)
            outcomes += prefixed
            if (prefixed is Outcome.Refused) return outcomes
        }
        return outcomes
    }

    private fun prefixRefusal(outcome: Outcome, variantLabel: String?): Outcome =
        if (outcome is Outcome.Refused && variantLabel != null) {
            Outcome.Refused("$variantLabel: ${outcome.reason}")
        } else {
            outcome
        }

    @Suppress("LongParameterList", "ReturnCount")
    private fun probe(
        target: Target.Type,
        sample: Sample,
        propertyCheck: PropertyCheck?,
        unprobedKey: String,
        unprobedLabel: String,
        allowRetry: Boolean,
    ): ProbeResult {
        val reader = if (target.command) WowJson.mapper else StateJson.mapper
        val boxed = target.wireType != target.instanceType
        val probeType = if (boxed) {
            reader.typeFactory.constructParametricType(UnionBox::class.java, target.wireType)
        } else {
            target.wireType
        }
        val probeValue = if (boxed) UnionBox(sample.value) else sample.value
        fun fail(failure: Throwable, writing: Boolean) = handleFailure(
            failure,
            sample,
            writing,
            target,
            reader,
            propertyCheck,
            unprobedKey,
            unprobedLabel,
            allowRetry,
        )
        val json = DeclaredTypeFidelity.writeValue(target.command, probeType, probeValue, reader)
            .getOrElse { return fail(it, writing = true) }
        if (propertyCheck != null && propertyCheck.isAnyEntry && attempt { reader.readTree(json).has(ANY_ENTRY_KEY) } != true) {
            return ProbeResult(
                Outcome.Unprobed(
                    unprobedKey,
                    unprobedLabel,
                    "written JSON did not include the installed @JsonAnySetter entry"
                ),
                sample,
            )
        }
        val back = DeclaredTypeFidelity.readValue(probeType, json, reader)
            .getOrElse { return fail(it, writing = false) }
        val actual = if (boxed) (back as? UnionBox<*>)?.value else back
        if (actual == null) {
            return ProbeResult(nullOutcome(json, sample.value, sample.trusted, unprobedKey, unprobedLabel), sample)
        }
        val outcome = verifyFidelity(
            target,
            probeType,
            probeValue,
            sample.value,
            actual,
            json,
            boxed,
            reader,
            propertyCheck,
            sample.trusted,
            unprobedKey,
            unprobedLabel,
        )
        return ProbeResult(outcome, sample)
    }

    private fun nullOutcome(
        json: String,
        expected: Any,
        trusted: Boolean,
        key: String,
        label: String,
    ): Outcome = when {
        json == "null" && isAbsentWrapper(expected) -> Outcome.Passed
        trusted -> Outcome.Refused("Wow's JSON read back null for what it wrote of it")
        else -> Outcome.Unprobed(key, label, "Wow's JSON read back null for the synthetic sample the build made")
    }

    private fun isAbsentWrapper(value: Any): Boolean = when {
        value is Optional<*> -> value.isEmpty || isAbsentWrapper(value.get())
        value is AtomicReference<*> -> value.get() == null || isAbsentWrapper(value.get())
        value.javaClass.isValueClass() -> {
            val field = value.javaClass.declaredFields.firstOrNull { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
            val inner = field?.let { attempt { it.apply { isAccessible = true }.get(value) } }
            inner == null || isAbsentWrapper(inner)
        }
        else -> false
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun verifyFidelity(
        target: Target.Type,
        probeType: JavaType,
        probeValue: Any,
        expected: Any,
        actual: Any,
        writtenJson: String,
        boxed: Boolean,
        reader: JsonMapper,
        propertyCheck: PropertyCheck?,
        trusted: Boolean,
        unprobedKey: String,
        unprobedLabel: String,
    ): Outcome {
        if (propertyCheck != null) {
            if (propertyCheck.isAnyEntry && DeclaredTypeVariants.readAnyEntry(actual, ANY_ENTRY_KEY) == null) {
                return Outcome.Unprobed(
                    unprobedKey,
                    unprobedLabel,
                    "the owner's @JsonAnyGetter map could not be read back after round trip",
                )
            }
            val actualProp = attempt { propertyCheck.readProperty(actual) }
            if (StateSnapshotProbe.valuesEqual(actualProp, propertyCheck.expectedValue)) return Outcome.Passed
            if (DeclaredTypeVariants.isDiscreteIdentity(propertyCheck.expectedValue)) {
                return DeclaredTypeFidelity.mismatchOutcome(trusted, unprobedKey, unprobedLabel)
            }
            return DeclaredTypeFidelity.verifyPropertySubtree(
                command = target.command,
                ownerType = probeType,
                ownerInstance = probeValue,
                internalName = propertyCheck.internalName,
                wireName = propertyCheck.wireName,
                propType = propertyCheck.propType,
                expectedValue = propertyCheck.expectedValue,
                writtenJson = writtenJson,
                actualOwner = actual,
                reader = reader,
                trusted = trusted,
                unprobedKey = unprobedKey,
                unprobedLabel = unprobedLabel,
            )
        }
        if (expected == actual) return Outcome.Passed
        if (DeclaredTypeVariants.isDiscreteIdentity(expected)) {
            return DeclaredTypeFidelity.mismatchOutcome(trusted, unprobedKey, unprobedLabel)
        }
        val rewritten = DeclaredTypeFidelity.writeValue(
            target.command,
            probeType,
            if (boxed) UnionBox(actual) else actual,
            reader,
        ).getOrNull()
        val sameTree = rewritten != null && attempt {
            reader.readTree(rewritten) == reader.readTree(writtenJson)
        } == true
        if (sameTree) return Outcome.Passed
        if (DeclaredTypeFidelity.isNonDeterministic(target.command, probeType, probeValue, writtenJson, reader)) {
            return Outcome.Unprobed(
                unprobedKey,
                unprobedLabel,
                "its serializer produces non-deterministic JSON across writes",
            )
        }
        return DeclaredTypeFidelity.mismatchOutcome(trusted, unprobedKey, unprobedLabel)
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun handleFailure(
        failure: Throwable,
        sample: Sample,
        writing: Boolean,
        target: Target.Type,
        reader: JsonMapper,
        propertyCheck: PropertyCheck?,
        unprobedKey: String,
        unprobedLabel: String,
        allowRetry: Boolean,
    ): ProbeResult {
        if (failure is StackOverflowError) {
            val phase = if (writing) "writing" else "reading back what it wrote of"
            return ProbeResult(
                Outcome.Refused("Wow's JSON overflowed the stack while $phase an instance of it"),
                sample,
            )
        }
        siblingFailureOutcome(failure, sample, propertyCheck, unprobedKey, unprobedLabel)?.let {
            return ProbeResult(it, sample)
        }
        val hardRefuse = DeclaredTypeFailures.isHardRefuse(failure)
        val missingReader = !writing && DeclaredTypeFailures.isMissingReaderFailure(
            failure,
            target.instanceType,
            reader,
            propertyCheck?.wireName,
            propertyCheck?.isAnyEntry == true,
        )
        val syntheticRejection = !hardRefuse &&
            !missingReader &&
            isSyntheticFormatRejection(failure, sample, writing, target, reader, propertyCheck, retrying = !allowRetry)
        if (allowRetry && syntheticRejection) {
            retryWithAltStrings(target, propertyCheck, unprobedKey, unprobedLabel)?.let { return it }
        }
        val outcome = classifyFailureOutcome(
            failure,
            sample,
            writing,
            hardRefuse || missingReader,
            syntheticRejection,
            unprobedKey,
            unprobedLabel,
        )
        return ProbeResult(outcome, sample)
    }

    private fun siblingFailureOutcome(
        failure: Throwable,
        sample: Sample,
        propertyCheck: PropertyCheck?,
        unprobedKey: String,
        unprobedLabel: String,
    ): Outcome? {
        if (propertyCheck == null || DeclaredTypeFailures.isHardRefuse(failure)) return null
        val failingProp = DeclaredTypeFailures.failingTopProperty(failure)
        if (failingProp != null) {
            if (failingProp == propertyCheck.wireName || failingProp == propertyCheck.internalName) return null
            return Outcome.Unprobed(
                unprobedKey,
                unprobedLabel,
                "a sibling property ($failingProp) failed during owner round trip " +
                    "(${UnprobedClasses.summary(failure)})",
            )
        }
        if (DeclaredTypeFailures.isPathlessOwnerFailure(failure) &&
            DeclaredTypeVariants.valueContainsSyntheticText(sample.value)
        ) {
            return Outcome.Unprobed(
                unprobedKey,
                unprobedLabel,
                "owner round trip failed without a target property path (${UnprobedClasses.summary(failure)})",
            )
        }
        return null
    }

    @Suppress("LongParameterList")
    private fun isSyntheticFormatRejection(
        failure: Throwable,
        sample: Sample,
        writing: Boolean,
        target: Target.Type,
        reader: JsonMapper,
        propertyCheck: PropertyCheck?,
        retrying: Boolean,
    ): Boolean {
        val value = propertyCheck?.expectedValue ?: sample.value
        val hasSynthetic = retrying || DeclaredTypeFailures.hasSyntheticTextForCodec(
            value,
            target.instanceType,
            reader,
            propertyCheck?.wireName,
            propertyCheck?.propMember,
            writing,
        )
        if (!hasSynthetic) return false
        return writing || DeclaredTypeFailures.isCustomReader(
            target.instanceType,
            reader,
            propertyCheck?.wireName,
            propertyCheck?.propType,
            propertyCheck?.propMember,
            propertyCheck?.isAnyEntry == true,
            failure,
        )
    }

    @Suppress("LongParameterList")
    private fun classifyFailureOutcome(
        failure: Throwable,
        sample: Sample,
        writing: Boolean,
        mustRefuse: Boolean,
        syntheticRejection: Boolean,
        unprobedKey: String,
        unprobedLabel: String,
    ): Outcome {
        val reason = if (writing) {
            "Wow's JSON could not write an instance of it (${UnprobedClasses.summary(failure)})"
        } else {
            "Wow's JSON could not read back what it wrote of it (${UnprobedClasses.summary(failure)})"
        }
        return when {
            mustRefuse -> Outcome.Refused(reason)
            syntheticRejection -> Outcome.Unprobed(unprobedKey, unprobedLabel, "$reason on synthetic probe sample")
            sample.trusted -> Outcome.Refused(reason)
            else -> Outcome.Unprobed(unprobedKey, unprobedLabel, reason)
        }
    }

    private fun retryWithAltStrings(
        target: Target.Type,
        propertyCheck: PropertyCheck?,
        unprobedKey: String,
        unprobedLabel: String,
    ): ProbeResult? {
        if (propertyCheck != null && !propertyCheck.isAnyEntry) {
            val alts = DeclaredTypeVariants.altStringPropertySamples(
                target.instanceType,
                propertyCheck.internalName,
                propertyCheck.propType,
                propertyCheck.readProperty,
            )
            for ((altOwner, altProp) in alts) {
                val altCheck = PropertyCheck(
                    propertyCheck.internalName,
                    propertyCheck.wireName,
                    propertyCheck.propType,
                    altProp,
                    propertyCheck.readProperty,
                    propMember = propertyCheck.propMember,
                )
                val result = probe(target, altOwner, altCheck, unprobedKey, unprobedLabel, allowRetry = false)
                if (result.outcome is Outcome.Passed || result.outcome is Outcome.Refused) return result
            }
            return null
        }
        if (propertyCheck != null) return null
        for (alt in DeclaredTypeVariants.altStringTypeSamples(target.instanceType)) {
            val result = probe(target, alt, null, unprobedKey, unprobedLabel, allowRetry = false)
            if (result.outcome is Outcome.Passed || result.outcome is Outcome.Refused) return result
        }
        return null
    }

    private fun warning(label: String, reason: String): String =
        "The build could not probe $label by a JSON round trip: $reason. " +
            "Verify that Wow's JSON can read back what its serializer writes."

    private fun problem(problems: List<String>): String =
        "Declared types whose JSON Wow's JSON cannot write and read back: ${problems.joinToString("; ")}. " +
            "A declared schema says how a value is written, not that Wow's JSON can read it back: give each " +
            "declared type or property a matching reader (@JsonDeserialize using or converter)."
}
