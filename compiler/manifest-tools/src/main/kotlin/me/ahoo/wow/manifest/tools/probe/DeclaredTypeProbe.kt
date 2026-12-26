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

import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples.PropertySample
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.exc.ValueInstantiationException
import tools.jackson.databind.introspect.AnnotatedMember
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Verifies that every class or readable property declared in `wow { schemaOverrides }` and reached in a readable
 * position of a state, event, or command actually round-trips through Wow's JSON (#10389): writes a populated sample
 * instance, reads it back with the matching mapper (`StateJson.mapper` for states/events, `CommandBodyJson` +
 * `WowJson.mapper` for commands), and compares the value read back against what was written. Refuses when writing,
 * reading back, or fidelity fails; tells [warn] once per class/property when no trustworthy sample can be constructed.
 * Service route payloads remain exempt.
 */
internal object DeclaredTypeProbe {
    private sealed interface Target {
        val command: Boolean
        val stored: Boolean

        data class Type(
            val instanceType: JavaType,
            val wireType: JavaType,
            override val command: Boolean,
            override val stored: Boolean,
            val customSerialized: Boolean,
        ) : Target

        data class Property(
            val ownerType: JavaType,
            val internalName: String,
            val propType: JavaType,
            val propMember: AnnotatedMember?,
            override val command: Boolean,
            override val stored: Boolean,
        ) : Target
    }

    private class UnionBox<T>(val value: T)

    private sealed interface Outcome {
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
            Collector(model, command = false, stored = true, declared, targets)
                .walk(model.root, root.name, readable = true)
        }
        commands.distinct().forEach { root ->
            val model = models.of(root, StateJson.mapper, WowJson.mapper)
            Collector(model, command = true, stored = false, declared, targets)
                .walk(model.root, root.name, readable = true)
        }
        val problems = mutableListOf<String>()
        val warned = HashSet<String>()
        for ((target, paths) in targets) {
            when (val outcome = runTarget(target)) {
                is Outcome.Passed -> Unit
                is Outcome.Refused -> problems += "${paths.joinToString(", ")} (${targetLabel(target)}): ${outcome.reason}"
                is Outcome.Unprobed -> if (warned.add(outcome.key)) {
                    warn(warning(outcome.label, outcome.reason))
                }
            }
        }
        check(problems.isEmpty()) { problem(problems) }
    }

    private fun targetLabel(target: Target): String = when (target) {
        is Target.Type -> target.instanceType.rawClass.name
        is Target.Property -> "${target.ownerType.rawClass.name}#${target.internalName}"
    }

    private fun runTarget(target: Target): Outcome = when (target) {
        is Target.Type -> runTypeTarget(target)
        is Target.Property -> runPropertyTarget(target)
    }

    private fun runTypeTarget(target: Target.Type): Outcome {
        val sample = DeclaredTypeSamples.sample(target.instanceType)
            ?: return Outcome.Unprobed(
                target.instanceType.rawClass.name,
                "declared type ${target.instanceType.rawClass.name}",
                UnprobedClasses.unbuiltReason(target.instanceType),
            )
        val roundTrip = probe(target, sample.value, sample.trusted, propertyCheck = null)
        if (roundTrip !is Outcome.Passed) return roundTrip
        if (target.stored && target.customSerialized && !UnheldStateMembers.isPlatform(target.instanceType.rawClass)) {
            checkCustomMembers(target.instanceType)?.let { return Outcome.Refused(it) }
        }
        return Outcome.Passed
    }

    private fun runPropertyTarget(target: Target.Property): Outcome {
        val label = "declared property ${target.ownerType.rawClass.name}#${target.internalName}"
        val key = "${target.ownerType.rawClass.name}#${target.internalName}"
        return when (
            val populated = DeclaredTypeSamples.populateProperty(
                target.ownerType,
                target.internalName,
                target.propType,
                target.propMember,
            )
        ) {
            is PropertySample.Unbuilt -> Outcome.Unprobed(key, label, populated.reason)
            is PropertySample.Ready -> probe(
                target = Target.Type(
                    target.ownerType,
                    target.ownerType,
                    target.command,
                    target.stored,
                    customSerialized = false,
                ),
                instance = populated.owner,
                trusted = populated.trusted,
                propertyCheck = populated.expectedValue to populated.readProperty,
                unprobedKey = key,
                unprobedLabel = label,
            )
        }
    }

    @Suppress("TooGenericExceptionCaught", "LongParameterList", "ReturnCount")
    private fun probe(
        target: Target.Type,
        instance: Any,
        trusted: Boolean,
        propertyCheck: Pair<Any?, (Any) -> Any?>?,
        unprobedKey: String = target.instanceType.rawClass.name,
        unprobedLabel: String = "declared type ${target.instanceType.rawClass.name}",
    ): Outcome {
        val reader = if (target.command) WowJson.mapper else StateJson.mapper
        val boxed = target.wireType != target.instanceType
        val probeType = if (boxed) {
            reader.typeFactory.constructParametricType(UnionBox::class.java, target.wireType)
        } else {
            target.wireType
        }
        val probeValue = if (boxed) UnionBox(instance) else instance
        val json = writeValue(target.command, probeType, probeValue, reader)
            .getOrElse { failure ->
                return classifyFailure(failure, trusted, writing = true, unprobedKey, unprobedLabel)
            }
        val back = readValue(probeType, json, reader)
            .getOrElse { failure ->
                return classifyFailure(failure, trusted, writing = false, unprobedKey, unprobedLabel)
            }
        val actual = if (boxed) (back as? UnionBox<*>)?.value else back
        if (actual == null) {
            return if (json == "null") {
                Outcome.Passed
            } else {
                Outcome.Refused("Wow's JSON read back null for what it wrote of it")
            }
        }
        return verifyFidelity(
            target = target,
            probeType = probeType,
            expected = instance,
            actual = actual,
            writtenJson = json,
            boxed = boxed,
            reader = reader,
            propertyCheck = propertyCheck,
            trusted = trusted,
            unprobedKey = unprobedKey,
            unprobedLabel = unprobedLabel,
        )
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun verifyFidelity(
        target: Target.Type,
        probeType: JavaType,
        expected: Any,
        actual: Any,
        writtenJson: String,
        boxed: Boolean,
        reader: tools.jackson.databind.json.JsonMapper,
        propertyCheck: Pair<Any?, (Any) -> Any?>?,
        trusted: Boolean,
        unprobedKey: String,
        unprobedLabel: String,
    ): Outcome {
        if (propertyCheck != null) {
            val (expectedProp, readProp) = propertyCheck
            val actualProp = attempt { readProp(actual) }
            if (!StateSnapshotProbe.valuesEqual(actualProp, expectedProp)) {
                return mismatchOutcome(trusted, unprobedKey, unprobedLabel)
            }
            return Outcome.Passed
        }
        if (expected == actual) return Outcome.Passed
        val rewritten = writeValue(target.command, probeType, if (boxed) UnionBox(actual) else actual, reader)
            .getOrNull()
        val sameTree = rewritten != null && attempt {
            reader.readTree(rewritten) == reader.readTree(writtenJson)
        } == true
        if (sameTree) return Outcome.Passed
        return mismatchOutcome(trusted, unprobedKey, unprobedLabel)
    }

    private fun mismatchOutcome(trusted: Boolean, key: String, label: String): Outcome = if (trusted) {
        Outcome.Refused("Wow's JSON read back a different value than it wrote of it")
    } else {
        Outcome.Unprobed(key, label, "Wow's JSON read back a different value for the synthetic sample the build made")
    }

    private fun checkCustomMembers(type: JavaType): String? {
        for (member in AssignableMembers.of(type)) {
            val slot = member.snapshotSlot ?: continue
            if (StateSnapshotProbe.roundTrips(slot) == false) {
                return "its custom serializer/reader does not preserve mutable member ${member.name} across a JSON round trip"
            }
        }
        return null
    }

    private fun writeValue(
        command: Boolean,
        probeType: JavaType,
        value: Any,
        reader: tools.jackson.databind.json.JsonMapper,
    ): Result<String> = UnprobedClasses.runProbe(reader::clearCaches) {
        if (command) {
            CommandBodyJson.text(value, probeType)
        } else {
            reader.writerFor(probeType).writeValueAsString(value)
        }
    }

    private fun readValue(
        probeType: JavaType,
        json: String,
        reader: tools.jackson.databind.json.JsonMapper,
    ): Result<Any?> = UnprobedClasses.runProbe(reader::clearCaches) {
        reader.readerFor(probeType).readValue<Any?>(json)
    }

    private fun classifyFailure(
        failure: Throwable,
        trusted: Boolean,
        writing: Boolean,
        unprobedKey: String,
        unprobedLabel: String,
    ): Outcome {
        if (failure is StackOverflowError) {
            val phase = if (writing) "writing" else "reading back what it wrote of"
            return Outcome.Refused("Wow's JSON overflowed the stack while $phase an instance of it")
        }
        val reason = if (writing) {
            "Wow's JSON could not write an instance of it (${UnprobedClasses.summary(failure)})"
        } else {
            "Wow's JSON could not read back what it wrote of it (${UnprobedClasses.summary(failure)})"
        }
        return if (trusted || isMissingReaderFailure(failure)) {
            Outcome.Refused(reason)
        } else {
            Outcome.Unprobed(unprobedKey, unprobedLabel, reason)
        }
    }

    private fun isMissingReaderFailure(failure: Throwable): Boolean =
        failure is NotImplementedError ||
            (failure !is ValueInstantiationException && (failure is InvalidDefinitionException || failure is MismatchedInputException))

    private fun warning(label: String, reason: String): String =
        "The build could not probe $label by a JSON round trip: $reason. " +
            "Verify that Wow's JSON can read back what its serializer writes."

    private fun problem(problems: List<String>): String =
        "Declared types whose JSON Wow's JSON cannot write and read back: ${problems.joinToString("; ")}. " +
            "A declared schema says how a value is written, not that Wow's JSON can read it back: give each " +
            "declared type or property a matching reader (@JsonDeserialize using or converter)."

    private class Collector(
        private val model: WrittenModel,
        private val command: Boolean,
        private val stored: Boolean,
        private val declared: Set<String>,
        private val targets: MutableMap<Target, MutableSet<String>>,
    ) {
        private val seenObjects = IdentityHashMap<Node.Object, MutableSet<Boolean>>()
        private val wrapped = EnteredValues()

        @Suppress("LongParameterList")
        fun walk(
            node: Node,
            path: String,
            readable: Boolean,
            property: Node.Property? = null,
            unionType: JavaType? = null,
            enclosingOwner: JavaType? = null,
            propertyTypedOwner: JavaType? = null,
        ) {
            if (node is Node.Union) {
                walkUnion(node, path, readable, property, enclosingOwner)
                return
            }
            val customSerialized = node is Node.Declared && node.by == Node.DeclaredBy.OWN
            recordIfDeclared(node.type, path, readable, unionType, propertyTypedOwner, customSerialized)
            when (node) {
                is Node.Bean -> walkObject(model.objectOf(node), path, readable, unionType, propertyTypedOwner)
                is Node.Object -> walkObject(node, path, readable, unionType, propertyTypedOwner)
                is Node.Array -> walk(node.element, "$path[]", readable, property, enclosingOwner = enclosingOwner)
                is Node.Map -> walk(node.value, "$path{}", readable, property, enclosingOwner = enclosingOwner)
                is Node.Reference -> walk(node.content, path, readable, property, enclosingOwner = enclosingOwner)
                is Node.Declared -> walkDeclared(
                    node,
                    path,
                    readable,
                    property,
                    unionType,
                    enclosingOwner,
                    propertyTypedOwner,
                )
                is Node.Unknown, is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
            }
        }

        private fun walkUnion(
            node: Node.Union,
            path: String,
            readable: Boolean,
            property: Node.Property?,
            enclosingOwner: JavaType?,
        ) {
            val hasClassTypeId = node.typeId != null &&
                attempt { StateJson.mapper._serializationContext().findTypeSerializer(node.type) } != null
            val propTyped = node.typeId != null && !hasClassTypeId
            if (readable && node.type.rawClass.name in declared) {
                if (propTyped && enclosingOwner != null && property != null) {
                    recordProperty(enclosingOwner, property, path)
                } else {
                    recordType(node.type, node.type, path, customSerialized = false)
                }
            }
            val branchWire = node.type.takeIf { hasClassTypeId }
            val branchOwner = enclosingOwner.takeIf { propTyped }
            node.branches.forEach { branch ->
                val leaf = branch.node.type.rawClass
                val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
                walk(
                    branch.node,
                    branchPath,
                    readable,
                    property,
                    unionType = branchWire,
                    enclosingOwner = enclosingOwner,
                    propertyTypedOwner = branchOwner,
                )
            }
        }

        private fun walkObject(
            owner: Node.Object,
            path: String,
            readable: Boolean,
            unionType: JavaType?,
            propertyTypedOwner: JavaType?,
        ) {
            if (!seenObjects.getOrPut(owner) { HashSet() }.add(readable)) return
            recordIfDeclared(owner.type, path, readable, unionType, propertyTypedOwner, customSerialized = false)
            if (owner.readerKind != Node.ReaderKind.PROPERTIES) return
            owner.properties.forEach { property -> walkProperty(owner, property, path, readable) }
            if (readable) {
                WrappedValues.readBackEntryOf(model, owner)?.let { entry ->
                    walk(entry, "$path{}", readable = true, property = null, enclosingOwner = owner.type)
                }
            }
        }

        @Suppress("LongParameterList")
        private fun recordIfDeclared(
            type: JavaType,
            path: String,
            readable: Boolean,
            unionType: JavaType?,
            propertyTypedOwner: JavaType?,
            customSerialized: Boolean,
        ) {
            if (!readable || type.rawClass.name !in declared) return
            if (propertyTypedOwner != null) {
                recordType(propertyTypedOwner, propertyTypedOwner, path, customSerialized = false)
            } else {
                recordType(type, unionType ?: type, path, customSerialized)
            }
        }

        private fun walkProperty(owner: Node.Object, property: Node.Property, path: String, readable: Boolean) {
            val childPath = "$path.${property.name}"
            val propReadable = readable && property.read != null
            if (propReadable && isPropertyTarget(property)) {
                recordProperty(owner.type, property, childPath)
            }
            walk(
                property.node,
                childPath,
                propReadable && !property.readWhole,
                property,
                enclosingOwner = owner.type,
            )
        }

        private fun isPropertyTarget(property: Node.Property): Boolean {
            val propKey = property.declaring?.let { "${it.name}#${property.internalName}" }
            if (propKey != null && propKey in declared) return true
            return property.readWhole && property.node.type.rawClass.name in declared
        }

        @Suppress("LongParameterList")
        private fun walkDeclared(
            node: Node.Declared,
            path: String,
            readable: Boolean,
            property: Node.Property?,
            unionType: JavaType?,
            enclosingOwner: JavaType?,
            propertyTypedOwner: JavaType?,
        ) {
            if (!wrapped.enter(node, readable)) return
            if (node.held == null && !WrappedValues.isReadBack(node, property)) return
            WrappedValues.writtenIn(model, node)?.let { inner ->
                val innerUnion = unionType?.takeIf { it.rawClass.isAssignableFrom(inner.type.rawClass) }
                walk(
                    inner,
                    path,
                    readable,
                    null,
                    unionType = innerUnion,
                    enclosingOwner = enclosingOwner,
                    propertyTypedOwner = propertyTypedOwner.takeIf { node.held != null },
                )
            }
        }

        private fun recordType(instanceType: JavaType, wireType: JavaType, path: String, customSerialized: Boolean) {
            val target = Target.Type(instanceType, wireType, command, stored, customSerialized)
            targets.getOrPut(target) { LinkedHashSet() } += path
        }

        private fun recordProperty(ownerType: JavaType, property: Node.Property, path: String) {
            val target = Target.Property(
                ownerType = ownerType,
                internalName = property.internalName,
                propType = property.node.type,
                propMember = property.accessor,
                command = command,
                stored = stored,
            )
            targets.getOrPut(target) { LinkedHashSet() } += path
        }
    }
}
