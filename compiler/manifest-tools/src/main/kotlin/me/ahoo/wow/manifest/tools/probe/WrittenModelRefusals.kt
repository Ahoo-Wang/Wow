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

import me.ahoo.wow.manifest.ContractShapes.Shape
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.probe.WrittenNode as Node

/**
 * The build's closed-world and round-trip refusals over [WrittenModel] (#7850 item 3, #7959):
 *
 * - **Unsupported contract shapes (escape hatch `wow { schemaOverrides }`):** `@JsonView`, `@JsonFilter`,
 *   `@JsonManagedReference`/`@JsonBackReference`, `@JsonIdentityInfo`/`@JsonIdentityReference`, bean-level
 *   `@JsonFormat(shape = ARRAY)`, `java.lang.Void` / Kotlin `Nothing?`, and any serializer or shape [WrittenModel]
 *   marks [Node.Unknown] (outside the free-shape platform types `Any`, `CharSequence`).
 * - **Round-trip mismatches (#7959, #7840, on states, events, and commands; regardless of `schemaOverrides`, exempting
 *   write-only service route responses and custom deserializers):**
 *   1. a bean written as an object whose reader uses a delegating/scalar creator (`DELEGATING`), an inner class among
 *      them, which Jackson builds only inside an instance of its outer class (#10018);
 *   2. an enum written as a JSON object (`@JsonFormat(shape = OBJECT)`), which `StrictReads` cannot read back;
 *   3. a bean with `@JsonAnyGetter` and no `@JsonAnySetter` (unless read by a custom deserializer);
 *   4. a readable map whose key class has no Jackson `KeyDeserializer` (e.g., `@JsonKey` or `keyUsing` without a
 *      matching `@JsonDeserialize(keyUsing = …)` or single-String creator); also checked on read-only service route
 *      requests (#9321), which skip the write-side round-trip rules (1–3);
 *   5. an unwrapped member that may be null and that Jackson's own readers read back ([UnwrappedWalk], #10409);
 *   6. a member marked unwrapped that is written in one place and read in another ([UnwrappedPlaces], #10530);
 *   7. a property that passes over what the class it holds does not know, by a list of what is read of it
 *      (`@JsonIncludeProperties`) or, in a command, by `@JsonIgnoreProperties(ignoreUnknown = true)`: a node of this
 *      release leaves out a field a later one adds to the class without a word (#10399). The class's own mark is said in
 *      its schema, so the compatibility check refuses such a field there.
 */
internal object WrittenModelRefusals {
    private val FREE_SHAPE_TYPES: Set<Class<*>> = setOf(
        Any::class.java,
        CharSequence::class.java,
    )

    private val UNWALKED: List<String> = WrittenShapes.UNWALKED_PACKAGES

    /**
     * Refusals run before format-visitor checks (`StoredQueryTypes`, `NestedUnwrapping`): Q2 shapes that crash or
     * bypass the visitor (`@JsonFilter`, `@JsonView`, `@JsonManagedReference`), `java.lang.Void` / Kotlin `Nothing?`,
     * and unwalkable `Unknown` shapes (growing types, recursive unwrapping, order-dependent static references,
     * serializer refusals).
     */
    fun requireEarly(
        all: Collection<Class<*>>,
        declared: Set<String>,
        models: WrittenModels,
    ) {
        val shapeProblems = all.distinct().flatMap { root ->
            ShapeWalk(declared, earlyOnly = true).also {
                it.walk(models.of(root, StateJson.mapper, StateJson.mapper), root.name)
            }.found
        }.distinct()
        check(shapeProblems.isEmpty()) { shapeProblem(shapeProblems) }
    }

    /**
     * Closed-world refusal of any remaining [Node.Unknown] (unclassed serializer or unsupported shape), defense-in-depth
     * Q2 checks (`OBJECT_IDENTITY`, `SHAPE_FORMAT`) skipping [declared], plus `#7959` round-trip refusals on states,
     * events, and commands (regardless of [declared], exempting write-only service route responses), and read-side
     * refusals (unreadable values and map keys without a `KeyDeserializer`) on service route [requests] (#9321).
     */
    fun requireSupported(
        all: Collection<Class<*>>,
        statesAndEvents: Collection<Class<*>>,
        commands: Collection<Class<*>>,
        declared: Set<String>,
        models: WrittenModels,
        responses: Collection<Class<*>> = emptyList(),
        requests: Collection<Class<*>> = emptyList(),
    ) {
        val problems = all.distinct().flatMap { root ->
            ShapeWalk(declared, earlyOnly = false).also {
                it.walk(models.of(root, StateJson.mapper, StateJson.mapper), root.name)
            }.found
        }.distinct()
        check(problems.isEmpty()) { shapeProblem(problems) }

        val unreadableProblems = buildList {
            (statesAndEvents + responses).distinct().forEach { root ->
                addAll(unreadableOf(root, StateJson.mapper, declared, models))
            }
            (commands + requests).distinct().forEach { root ->
                addAll(unreadableOf(root, WowJson.mapper, declared, models))
            }
        }.distinct()
        check(unreadableProblems.isEmpty()) { unreadableProblem(unreadableProblems) }

        val roundTripProblems = buildList {
            statesAndEvents.distinct().forEach { root ->
                addAll(roundTripOf(root, StateJson.mapper, models))
            }
            commands.distinct().forEach { root ->
                addAll(roundTripOf(root, WowJson.mapper, models))
            }
            requests.distinct().forEach { root ->
                addAll(readableMapKeysOf(root, WowJson.mapper, models))
            }
        }.distinct()
        check(roundTripProblems.isEmpty()) { roundTripProblem(roundTripProblems) }

        val stored = UnwrappedPlaces(StateJson.mapper, command = false)
        val sent by lazy { UnwrappedPlaces(WowJson.mapper, command = true) }
        val unwrapped = statesAndEvents.distinct().map { unwrappedOf(it, stored, models) } +
            commands.distinct().map { unwrappedOf(it, sent, models) }
        val unwrappedNulls = unwrapped.flatMap { it.nulls }
        check(unwrappedNulls.isEmpty()) { unwrappedNullProblem(unwrappedNulls) }
        val apart = unwrapped.flatMap { it.apart }
        check(apart.isEmpty()) { UnwrappedPlaces.problem(apart) }
        val passedOver = unwrapped.flatMap { it.passedOver }
        check(passedOver.isEmpty()) { passedOverProblem(passedOver) }

        val unreadableRequestRoots = requests.distinct().mapNotNull { root ->
            unreadableRootOf(root, WowJson.mapper, declared, models)
        }
        check(unreadableRequestRoots.isEmpty()) { unreadableProblem(unreadableRequestRoots) }
    }

    private fun unreadableRootOf(
        root: Class<*>,
        reader: JsonMapper,
        declared: Set<String>,
        models: WrittenModels,
    ): String? {
        if (root.name in declared) return null
        val model = models.of(root, StateJson.mapper, reader)
        val owner = model.objectOf(model.root) ?: return null
        return if (owner.readerKind == Node.ReaderKind.UNREADABLE) {
            "${root.name} (${root.name}): Wow's JSON has no reader for ${root.name}"
        } else {
            null
        }
    }

    private fun unreadableOf(
        root: Class<*>,
        reader: JsonMapper,
        declared: Set<String>,
        models: WrittenModels,
    ): List<String> = UnreadableWalk(declared)
        .also { it.walk(models.of(root, StateJson.mapper, reader), root.name) }
        .found

    private fun roundTripOf(root: Class<*>, reader: JsonMapper, models: WrittenModels): List<String> =
        RoundTripWalk().also { it.walk(models.of(root, StateJson.mapper, reader), root.name) }.found

    private fun unwrappedOf(root: Class<*>, places: UnwrappedPlaces, models: WrittenModels): UnwrappedWalk {
        val model = models.of(root, StateJson.mapper, places.reader)
        return UnwrappedWalk(model, places) { models.of(it, StateJson.mapper, places.reader) }
            .also { it.walk(model, root.name) }
    }

    private fun readableMapKeysOf(root: Class<*>, reader: JsonMapper, models: WrittenModels): List<String> =
        RoundTripWalk(checkWriteRoundTrip = false)
            .also { it.walk(models.of(root, StateJson.mapper, reader), root.name) }
            .found

    private fun unreadableProblem(problems: List<String>): String =
        "Payloads whose classes read a value Wow's JSON has no reader for: ${problems.joinToString("; ")}. " +
            "Wow's JSON writes such a value as an empty object or cannot reconstruct it when reading back (for " +
            "example a Kotlin function type). Keep the value out of a stored class, or @JsonIgnore it with a " +
            "default where the class is not stored."

    private fun shapeProblem(problems: List<String>): String =
        "Contract types use shapes Wow's schema generation refuses: ${problems.joinToString("; ")}. " +
            "Use a supported contract shape, or declare the schema explicitly in " +
            "wow { schemaOverrides.put(\"<class or class#property>\", \"<JSON Schema>\") }."

    private fun roundTripProblem(problems: List<String>): String =
        "Payloads whose JSON Wow's state/command mappers write cannot be read back: " +
            "${problems.joinToString("; ")}. Change the type so its written JSON and reader agree (add @JsonValue " +
            "or a property-based creator, remove @JsonFormat(shape = OBJECT) from enums, pair @JsonAnyGetter with " +
            "@JsonAnySetter, add a KeyDeserializer via @JsonDeserialize(keyUsing = …) or a single-String creator " +
            "for map keys, or make an inner class a nested one: Kotlin's without inner, Java's static)."

    private fun passedOverProblem(problems: List<String>): String =
        "Properties that pass over what the class they hold does not know: ${problems.joinToString("; ")}. During a " +
            "rolling upgrade a node of this release would leave out a field a later one adds to that class, without a " +
            "word. Take the property's @JsonIncludeProperties or @JsonIgnoreProperties(ignoreUnknown = true) to the " +
            "class, whose schema says so, so that checkWowManifest tells of such a field."

    private fun unwrappedNullProblem(problems: List<String>): String =
        "Unwrapped members that may be null: ${problems.joinToString("; ")}. Jackson writes no name of a null one, " +
            "and reads an object without those names as a value, never as null, whatever schema is declared: it fails " +
            "to read, or reads back as a value of nulls. Give the member a type that is never null (not X?, nor any " +
            "type of a Java class's member), or the class that holds it a reader of its own " +
            "(@JsonDeserialize(using = …)) that tells a missing name from a value. As a property of its own, without " +
            "@JsonUnwrapped, the value moves in the JSON, and what is stored reads back as null: an event already " +
            "stored then needs a new @Revision with an @Upgrade, a state a rebuild of its snapshots."

    private class ShapeWalk(
        private val declared: Set<String>,
        private val earlyOnly: Boolean,
    ) {
        val found = mutableListOf<String>()
        private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())

        fun walk(model: WrittenModel, path: String) = walkNode(model, model.root, path)

        private fun walkNode(model: WrittenModel, node: Node, path: String) {
            if (node.type.rawClass.name in declared) return
            when (node) {
                is Node.Bean -> walkObject(model, model.objectOf(node), path)
                is Node.Object -> walkObject(model, node, path)
                is Node.Array -> walkNode(model, node.element, "$path[]")
                is Node.Map -> {
                    walkNode(model, node.key, "$path{key}")
                    walkNode(model, node.value, "$path{}")
                }
                is Node.Reference -> walkNode(model, node.content, path)
                is Node.Union -> node.branches.forEach { branch ->
                    val leaf = branch.node.type.rawClass
                    val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
                    walkNode(model, branch.node, branchPath)
                }
                is Node.Unknown -> checkUnknown(node, path)
                is Node.Declared, is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
            }
        }

        private fun walkObject(model: WrittenModel, owner: Node.Object, path: String) {
            if (!seenObjects.add(owner)) return
            val raw = owner.type.rawClass
            if (raw.name in declared) return
            checkObjectShapes(owner, raw, path)
            for (property in owner.properties) {
                val propKey = property.declaring?.let { "${it.name}#${property.internalName}" }
                if (propKey != null && propKey in declared) continue
                val childPath = "$path.${property.name}"
                checkPropertyShapes(property, raw, childPath)
                if (property.written) {
                    walkNode(model, property.node, childPath)
                }
            }
        }

        private fun checkObjectShapes(owner: Node.Object, raw: Class<*>, path: String) {
            if (Shape.FILTER in owner.shapes) {
                found += "$path (${raw.name}): uses @JsonFilter, which is not supported"
            }
            if (Shape.MANAGED_REFERENCE in owner.shapes) {
                found += "$path (${raw.name}): uses @JsonManagedReference/@JsonBackReference, which is not supported"
            }
            if (earlyOnly) return
            if (Shape.OBJECT_IDENTITY in owner.shapes) {
                found += "$path (${raw.name}): uses object identity (@JsonIdentityInfo/@JsonIdentityReference)"
            }
            if (Shape.SHAPE_FORMAT in owner.shapes) {
                found += "$path (${raw.name}): writes bean with a shape-changing @JsonFormat"
            }
        }

        private fun checkPropertyShapes(property: Node.Property, raw: Class<*>, childPath: String) {
            if (Shape.VIEW in property.shapes) {
                found += "$childPath (${raw.name}): uses @JsonView, which is not supported"
            }
            if (Shape.MANAGED_REFERENCE in property.shapes) {
                found += "$childPath (${raw.name}): uses @JsonManagedReference/@JsonBackReference, which is not supported"
            }
        }

        private fun checkUnknown(node: Node.Unknown, path: String) {
            val raw = node.type.rawClass
            if (raw in FREE_SHAPE_TYPES && node.serializer.endsWith("UnknownSerializer")) return
            if (raw == Void::class.java) {
                found += "$path (${raw.name}): Kotlin Nothing? / java.lang.Void can only ever hold null and is not " +
                    "a supported contract type; declare the nullable supertype (for example Long? or String?) instead"
                return
            }
            val isEarlyCrash = node.serializer.isEmpty() || node.reason.contains("serialization order")
            if (earlyOnly && !isEarlyCrash) return
            val serializerNote = if (node.serializer.isNotEmpty()) " (${node.serializer})" else ""
            found += "$path (${raw.name}): unsupported serializer/shape$serializerNote: ${node.reason}"
        }
    }

    /**
     * Walks a model to refuse any property a class reads whose value deserializer is Jackson's placeholder
     * `AbstractDeserializer` (for example a Kotlin function type, #9178), directly or inside a readable container or
     * reference.
     */
    private class UnreadableWalk(private val declared: Set<String>) {
        val found = mutableListOf<String>()
        private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())

        fun walk(model: WrittenModel, path: String) = walkNode(model, model.root, path, inReadable = false)

        private fun walkNode(model: WrittenModel, node: Node, path: String, inReadable: Boolean) {
            if (node.type.rawClass.name in declared) return
            when (node) {
                is Node.Bean -> walkObject(model, model.objectOf(node), path, inReadable)
                is Node.Object -> walkObject(model, node, path, inReadable)
                is Node.Array -> walkNode(model, node.element, "$path[]", inReadable)
                is Node.Map -> walkNode(model, node.value, "$path{}", inReadable)
                is Node.Reference -> walkNode(model, node.content, path, inReadable)
                is Node.Union -> node.branches.forEach { branch ->
                    val leaf = branch.node.type.rawClass
                    val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
                    walkNode(model, branch.node, branchPath, inReadable = false)
                }
                is Node.Unknown, is Node.Declared, is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
            }
        }

        private fun walkObject(model: WrittenModel, owner: Node.Object, path: String, inReadable: Boolean) {
            val raw = owner.type.rawClass
            if (raw.name in declared) return
            if (inReadable && owner.readerKind == Node.ReaderKind.UNREADABLE) {
                found += "$path (${raw.name}): Wow's JSON has no reader for ${raw.name}"
                return
            }
            if (!seenObjects.add(owner)) return
            if (owner.readerKind != Node.ReaderKind.PROPERTIES) return
            owner.properties.forEach { property -> walkProperty(model, raw, property, path) }
        }

        private fun walkProperty(model: WrittenModel, raw: Class<*>, property: Node.Property, path: String) {
            val propKey = property.declaring?.let { "${it.name}#${property.internalName}" }
            if (propKey != null && propKey in declared) return
            val valueType = property.node.type.rawClass.name
            if (valueType in declared) return
            val childPath = "$path.${property.name}"
            if (property.unreadableValue) {
                found += "$childPath ($valueType): ${raw.name}#${property.name} reads $valueType, which Wow's " +
                    "JSON has no reader for"
                return
            }
            val readableContainer = property.read != null &&
                (property.node is Node.Array || property.node is Node.Map || property.node is Node.Reference)
            walkNode(model, property.node, childPath, inReadable = readableContainer)
        }
    }

    private class RoundTripWalk(private val checkWriteRoundTrip: Boolean = true) {
        val found = mutableListOf<String>()
        private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())

        fun walk(model: WrittenModel, path: String) = walkNode(model, model.root, path, checkMapKeys = true)

        private fun walkNode(model: WrittenModel, node: Node, path: String, checkMapKeys: Boolean) {
            when (node) {
                is Node.Bean -> walkObject(model, model.objectOf(node), path)
                is Node.Object -> walkObject(model, node, path)
                is Node.Array -> walkNode(model, node.element, "$path[]", checkMapKeys)
                is Node.Map -> {
                    if (checkMapKeys && !node.readableKey) {
                        found += "$path{key} (${node.key.type.rawClass.name}): map key has no KeyDeserializer " +
                            "and cannot be read back"
                    }
                    walkNode(model, node.key, "$path{key}", checkMapKeys)
                    walkNode(model, node.value, "$path{}", checkMapKeys)
                }
                is Node.Reference -> walkNode(model, node.content, path, checkMapKeys)
                is Node.Union -> node.branches.forEach { branch ->
                    val leaf = branch.node.type.rawClass
                    val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
                    walkNode(model, branch.node, branchPath, checkMapKeys)
                }
                is Node.Unknown, is Node.Declared, is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
            }
        }

        private fun walkObject(model: WrittenModel, owner: Node.Object, path: String) {
            if (!seenObjects.add(owner)) return
            val raw = owner.type.rawClass
            val unwalked = UNWALKED.any { raw.name.startsWith(it) }
            if (checkWriteRoundTrip && !unwalked) {
                checkRoundTrip(owner, raw, path)
            }
            val checkKeys = owner.readerKind != Node.ReaderKind.CUSTOM
            for (property in owner.properties) {
                walkNode(model, property.node, "$path.${property.name}", checkKeys)
            }
        }

        private fun checkRoundTrip(owner: Node.Object, raw: Class<*>, path: String) {
            if (raw.isEnum) {
                found += "$path (${raw.name}): enum written as JSON object (@JsonFormat(shape = OBJECT)) cannot be read back"
                return
            }
            if (owner.readerKind == Node.ReaderKind.DELEGATING && raw.isInner) {
                found += "$path (${raw.name}): is an inner class, which Jackson builds only inside an instance of " +
                    "${raw.enclosingClass.name} it is reading, and which the Manifest's checks do not take"
            } else if (owner.readerKind == Node.ReaderKind.DELEGATING) {
                found += "$path (${raw.name}): written as a JSON object but read by a " +
                    "delegating or scalar creator that cannot read an object back"
            }
            if (owner.open?.anyGetter != null && owner.anySetter == null && owner.readerKind != Node.ReaderKind.CUSTOM) {
                found += "$path (${raw.name}): declares @JsonAnyGetter without @JsonAnySetter, so flattened entries " +
                    "cannot be read back"
            }
        }
    }

    /**
     * Walks what Jackson's own readers read of a model, to refuse an unwrapped member that may be null and that one of
     * them reads by the properties of its class. What a deserializer of the application's own reads, a class's or a
     * property's, is not entered: it can tell a missing name from a value. A converter cannot, which is given what
     * Jackson has read of the class it converts from: that one is walked ([modelOf]). Nor is what nothing reads back, a
     * computed property's value. A marked member of another kind (a map, a list, a scalar) Jackson writes and reads
     * under its own name, and a null one reads back.
     *
     * Of each object [written] holds, it asks as well whether a marked member is read where it is written ([places]), and
     * of each it reads, whether the property that holds it passes over what its class does not know.
     */
    private class UnwrappedWalk(
        written: WrittenModel,
        private val places: UnwrappedPlaces,
        private val modelOf: (JavaType) -> WrittenModel,
    ) {
        /** The members that may be null, those written in one place and read in another, and the objects passed over. */
        val nulls = mutableListOf<String>()
        val apart = mutableListOf<String>()
        val passedOver = mutableListOf<String>()

        private val writtenTypes = written.objects.mapTo(HashSet()) { it.type }

        /** Without one, an unwrapped member's names are always written, whatever a converter reads. */
        private val leavesOut = written.objects.any { owner -> owner.properties.any { it.unwrapped?.takesNull == true } }
        private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())

        fun walk(model: WrittenModel, path: String) = walkNode(model, model.root, path)

        private fun walkNode(model: WrittenModel, node: Node, path: String) {
            when (node) {
                is Node.Array -> walkNode(model, node.element, "$path[]")
                is Node.Map -> walkNode(model, node.value, "$path{}")
                is Node.Reference -> walkNode(model, node.content, path)
                is Node.Union ->
                    node.branches.forEach { walkNode(model, it.node, "$path<${it.node.type.rawClass.simpleName}>") }
                else -> model.objectOf(node)?.let { walkObject(model, it, path) }
            }
        }

        private fun walkObject(model: WrittenModel, owner: Node.Object, path: String) {
            if (!seenObjects.add(owner)) return
            val from = owner.convertedFrom
            if (owner.passesOver && (from != null || owner.readerKind != Node.ReaderKind.CUSTOM)) {
                passedOver += "$path (${owner.type.rawClass.name})"
            }
            when {
                from != null -> walk(modelOf(from), path)
                owner.readerKind != Node.ReaderKind.CUSTOM -> {
                    // What only a converter reads is written as another class, which is the one to ask.
                    if (owner.type in writtenTypes) {
                        val placed = {
                            model.writtenOf(owner).filter { it.through.isNotEmpty() }.mapTo(HashSet()) { it.name }
                        }
                        places.apart(owner.type, placed).mapTo(apart) { (name, where) ->
                            "$path.$name (${owner.type.rawClass.name}#$name): $where"
                        }
                    }
                    owner.properties.filter { it.read != null }.forEach { walkProperty(model, owner, it, path) }
                }
            }
        }

        private fun walkProperty(model: WrittenModel, owner: Node.Object, property: Node.Property, path: String) {
            val converted = property.convertedFrom?.let(modelOf)
            if (property.readWhole && converted == null) return
            val read = converted ?: model
            val node = converted?.root ?: property.node
            // A container is not unwrapped, whatever its elements are converted from.
            val container = property.node is Node.Array || property.node is Node.Map
            val nullableUnwrapped = property.unwrapped?.takesNull == true && !container
            if (leavesOut && nullableUnwrapped && isReadInPlace(read, node)) {
                val declaring = property.declaring ?: owner.type.rawClass
                nulls += "$path.${property.name} (${declaring.name}#${property.internalName})"
            }
            walkNode(read, node, "$path.${property.name}")
        }

        /** Whether Jackson reads an unwrapped value, [node], from its owner's place, by the properties of its class. */
        private fun isReadInPlace(model: WrittenModel, node: Node): Boolean = when (node) {
            // An abstract type its reader reads as a class (`@JsonDeserialize(as = …)`).
            is Node.Union -> node.readType != null
            else -> model.objectOf(node)?.let {
                it.readerKind != Node.ReaderKind.CUSTOM || it.convertedFrom != null
            } == true
        }
    }
}

/** Whether this is an inner class: a Kotlin `inner class`, a Java nested class that is not `static`. */
private val Class<*>.isInner: Boolean get() = isMemberClass && !Modifier.isStatic(modifiers)
