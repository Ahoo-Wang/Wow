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
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeCollector.Target
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples.PropertySample
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.deser.AbstractDeserializer
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.exc.ValueInstantiationException
import tools.jackson.databind.json.JsonMapper
import java.time.DateTimeException
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies that every class or readable property declared in `wow { schemaOverrides }` and reached in a readable
 * position of a state, event, or command actually round-trips through Wow's JSON (#10389): writes populated sample
 * instances (including every enum constant and every named/sealed subtype leaf), reads them back with the matching
 * mapper (`StateJson.mapper` for states/events, `CommandBodyJson` + `WowJson.mapper` for commands), and compares the
 * value read back against what was written. Refuses when writing, reading back, or fidelity fails; tells [warn] once
 * per class/property/leaf when no trustworthy sample can be constructed or a format-validating codec rejects synthetic
 * probe text. Service route payloads remain exempt.
 */
internal object DeclaredTypeProbe {
    internal class UnionBox<T>(val value: T)

    private class PropertyCheck(
        val internalName: String,
        val wireName: String,
        val propType: JavaType,
        val expectedValue: Any?,
        val readProperty: (Any) -> Any?,
    )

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
            DeclaredTypeCollector(model, command = false, stored = true, declared, targets)
                .walk(model.root, root.name, readable = true)
        }
        commands.distinct().forEach { root ->
            val model = models.of(root, StateJson.mapper, WowJson.mapper)
            DeclaredTypeCollector(model, command = true, stored = false, declared, targets)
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
    }

    private fun runTarget(target: Target): List<Outcome> = when (target) {
        is Target.Type -> runTypeTarget(target)
        is Target.Property -> runPropertyTarget(target)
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
                outcomes += Outcome.Unprobed(key, label, named.unbuiltReason ?: UnprobedClasses.unbuiltReason(named.instanceType))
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
        sample: DeclaredTypeSamples.Sample,
        key: String,
        label: String,
        variantLabel: String?,
    ): Outcome {
        val roundTrip = probeWithStringRetry(target, sample.value, sample.trusted, null, key, label)
        if (roundTrip !is Outcome.Passed) return prefixRefusal(roundTrip, variantLabel)
        if (target.checkMembers && !UnheldStateMembers.isPlatform(target.instanceType.rawClass)) {
            val reader = if (target.command) WowJson.mapper else StateJson.mapper
            val member = DeclaredTypeFidelity.checkCustomMembers(
                target.instanceType,
                target.wireType,
                target.command,
                reader,
                sample,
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
                is PropertySample.Ready -> probeWithStringRetry(
                    target = Target.Type(
                        target.ownerType,
                        target.ownerType,
                        target.command,
                        target.stored,
                        checkMembers = false,
                    ),
                    instance = populated.owner,
                    trusted = populated.trusted,
                    propertyCheck = PropertyCheck(
                        target.internalName,
                        target.wireName,
                        target.propType,
                        populated.expectedValue,
                        populated.readProperty,
                    ),
                    unprobedKey = key,
                    unprobedLabel = label,
                )
            }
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

    @Suppress("LongParameterList")
    private fun probeWithStringRetry(
        target: Target.Type,
        instance: Any,
        trusted: Boolean,
        propertyCheck: PropertyCheck?,
        unprobedKey: String,
        unprobedLabel: String,
    ): Outcome {
        val primary = probe(target, instance, trusted, propertyCheck, unprobedKey, unprobedLabel, allowRetry = true)
        return primary
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun probe(
        target: Target.Type,
        instance: Any,
        trusted: Boolean,
        propertyCheck: PropertyCheck?,
        unprobedKey: String,
        unprobedLabel: String,
        allowRetry: Boolean,
    ): Outcome {
        val reader = if (target.command) WowJson.mapper else StateJson.mapper
        val boxed = target.wireType != target.instanceType
        val probeType = if (boxed) {
            reader.typeFactory.constructParametricType(UnionBox::class.java, target.wireType)
        } else {
            target.wireType
        }
        val probeValue = if (boxed) UnionBox(instance) else instance
        fun fail(failure: Throwable, writing: Boolean) = handleFailure(
            failure,
            trusted,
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
        val back = DeclaredTypeFidelity.readValue(probeType, json, reader)
            .getOrElse { return fail(it, writing = false) }
        val actual = if (boxed) (back as? UnionBox<*>)?.value else back
        if (actual == null) {
            return nullOutcome(json, instance, trusted, unprobedKey, unprobedLabel)
        }
        return verifyFidelity(
            target,
            probeType,
            probeValue,
            instance,
            actual,
            json,
            boxed,
            reader,
            propertyCheck,
            trusted,
            unprobedKey,
            unprobedLabel,
        )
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

    private fun isAbsentWrapper(value: Any): Boolean =
        (value is Optional<*> && value.isEmpty) || (value is AtomicReference<*> && value.get() == null)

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
            val actualProp = attempt { propertyCheck.readProperty(actual) }
            if (StateSnapshotProbe.valuesEqual(actualProp, propertyCheck.expectedValue)) return Outcome.Passed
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
        trusted: Boolean,
        writing: Boolean,
        target: Target.Type,
        reader: JsonMapper,
        propertyCheck: PropertyCheck?,
        unprobedKey: String,
        unprobedLabel: String,
        allowRetry: Boolean,
    ): Outcome {
        if (failure is StackOverflowError) {
            val phase = if (writing) "writing" else "reading back what it wrote of"
            return Outcome.Refused("Wow's JSON overflowed the stack while $phase an instance of it")
        }
        val missingReader = !writing && isMissingReaderFailure(failure, target.wireType, reader, propertyCheck)
        val formatError = !missingReader && isFormatValidationFailure(failure)
        if (allowRetry && formatError) {
            retryWithAltStrings(target, propertyCheck, unprobedKey, unprobedLabel)?.let { return it }
        }
        val reason = if (writing) {
            "Wow's JSON could not write an instance of it (${UnprobedClasses.summary(failure)})"
        } else {
            "Wow's JSON could not read back what it wrote of it (${UnprobedClasses.summary(failure)})"
        }
        return when {
            missingReader -> Outcome.Refused(reason)
            formatError -> Outcome.Unprobed(unprobedKey, unprobedLabel, "$reason on synthetic probe sample")
            trusted -> Outcome.Refused(reason)
            else -> Outcome.Unprobed(unprobedKey, unprobedLabel, reason)
        }
    }

    private fun retryWithAltStrings(
        target: Target.Type,
        propertyCheck: PropertyCheck?,
        unprobedKey: String,
        unprobedLabel: String,
    ): Outcome? {
        if (propertyCheck != null) {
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
                )
                val outcome = probe(target, altOwner, true, altCheck, unprobedKey, unprobedLabel, allowRetry = false)
                if (outcome is Outcome.Passed) return outcome
            }
            return null
        }
        for (alt in DeclaredTypeVariants.altStringTypeSamples(target.instanceType)) {
            val outcome = probe(target, alt.value, alt.trusted, null, unprobedKey, unprobedLabel, allowRetry = false)
            if (outcome is Outcome.Passed) return outcome
        }
        return null
    }

    private fun isFormatValidationFailure(failure: Throwable): Boolean {
        var current: Throwable? = failure
        var depth = 0
        while (current != null && depth < 16) {
            if (current is NotImplementedError || current is InvalidDefinitionException) return false
            if (current is IllegalArgumentException ||
                current is DateTimeException ||
                current is InvalidFormatException
            ) {
                return true
            }
            if (current is ValueInstantiationException && current.cause == null) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun isMissingReaderFailure(
        failure: Throwable,
        wireType: JavaType,
        reader: JsonMapper,
        propertyCheck: PropertyCheck?,
    ): Boolean {
        if (failure is NotImplementedError) return true
        if (failure is InvalidFormatException || failure is ValueInstantiationException) return false
        if (failure is InvalidDefinitionException) return true
        if (failure !is MismatchedInputException) return false
        val rootDeserializer = attempt { reader._deserializationContext().findRootValueDeserializer(wireType) }
        val propDeserializer = if (propertyCheck != null && rootDeserializer is BeanDeserializerBase) {
            rootDeserializer.properties().asSequence()
                .firstOrNull { it.name == propertyCheck.wireName }
                ?.valueDeserializer
        } else {
            null
        }
        val deserializer = propDeserializer ?: rootDeserializer
        return deserializer == null || deserializer is AbstractDeserializer || deserializer is BeanDeserializerBase
    }

    private fun warning(label: String, reason: String): String =
        "The build could not probe $label by a JSON round trip: $reason. " +
            "Verify that Wow's JSON can read back what its serializer writes."

    private fun problem(problems: List<String>): String =
        "Declared types whose JSON Wow's JSON cannot write and read back: ${problems.joinToString("; ")}. " +
            "A declared schema says how a value is written, not that Wow's JSON can read it back: give each " +
            "declared type or property a matching reader (@JsonDeserialize using or converter)."
}
