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
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.json.JsonMapper
import java.util.Collections
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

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
 *      matching `@JsonDeserialize(keyUsing = …)` or single-String creator), or whose `@JsonKey` output disagrees with
 *      its `KeyDeserializer` / single-String creator ([JsonKeyProbe], #11159); also checked on read-only service route
 *      requests (#9321), which skip the write-side round-trip rules (1–3);
 *   5. an unwrapped member that may be null, by its own type or by the type argument given to its class (#10549), and
 *      that Jackson's own readers read back ([UnwrappedWalk], #10409);
 *   6. a member marked unwrapped that is written in one place and read in another ([UnwrappedPlaces], #10530);
 *   7. two distinct polymorphic subtypes sharing one `NAME` or `SIMPLE_NAME` type id, unless read by a custom reader
 *      (#10531).
 *
 * Each goes on to what is written in the place of a value ([WrappedValues]): what a value class, a `@JsonValue` class or
 * a converted value is written as; the round-trip ones ([RoundTripWalk], [UnwrappedWalk]) to an any-getter's entries as
 * well (#11158, #10531). The unsupported shapes stop at a wrapper whose schema is declared (#10389), the round-trip
 * mismatches at none.
 */
internal object WrittenModelRefusals {
    private val FREE_SHAPE_TYPES: Set<Class<*>> = setOf(
        Any::class.java,
        CharSequence::class.java,
    )

    /**
     * Refusals run before `WrittenPlaces` checks (`StoredQueryTypes`, `NestedUnwrapping`): Q2 shapes that bypass or
     * distort those walks (`@JsonFilter`, `@JsonView`, `@JsonManagedReference`), `java.lang.Void` / Kotlin `Nothing?`,
     * and unwalkable `Unknown` shapes (growing types, recursive unwrapping, order-dependent static references,
     * serializer refusals). A growing type is refused though a schema is declared of it, or of what holds it, and
     * through a value class: the walk follows types, whatever is declared, and would never end (#11049).
     */
    fun requireEarly(
        all: Collection<Class<*>>,
        declared: Set<String>,
        models: WrittenModels,
    ) {
        val growing = all.distinct().flatMap { root ->
            GrowingWalk(models).also { it.walk(StateJson.mapper.constructType(root), root.name) }.found
        }
        check(growing.isEmpty()) {
            "Contract types hold a type that Jackson would build ever deeper types of: ${growing.joinToString("; ")}. " +
                "Give it type arguments that stay the same, or hold what it holds; no schema override lets it through."
        }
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
    @Suppress("LongParameterList")
    fun requireSupported(
        all: Collection<Class<*>>,
        statesAndEvents: Collection<Class<*>>,
        commands: Collection<Class<*>>,
        declared: Set<String>,
        models: WrittenModels,
        responses: Collection<Class<*>> = emptyList(),
        requests: Collection<Class<*>> = emptyList(),
        warn: (String) -> Unit = {},
    ) {
        val problems = all.distinct().flatMap { root ->
            ShapeWalk(declared, earlyOnly = false).also {
                it.walk(models.of(root, StateJson.mapper, StateJson.mapper), root.name)
            }.found
        }.distinct()
        check(problems.isEmpty()) { shapeProblem(problems) }

        val roundTripProblems = buildList {
            statesAndEvents.distinct().forEach { root ->
                addAll(roundTripOf(root, StateJson.mapper, models, warn))
            }
            commands.distinct().forEach { root ->
                addAll(roundTripOf(root, WowJson.mapper, models, warn))
            }
            requests.distinct().forEach { root ->
                addAll(readableMapKeysOf(root, WowJson.mapper, models, warn))
            }
        }.distinct()
        check(roundTripProblems.isEmpty()) { roundTripProblem(roundTripProblems) }

        val unreadableProblems = buildList {
            statesAndEvents.distinct().forEach { root ->
                addAll(unreadableOf(root, StateJson.mapper, emptySet(), models, checkRoot = true))
            }
            responses.distinct().forEach { root ->
                addAll(unreadableOf(root, StateJson.mapper, declared, models, checkRoot = false))
            }
            commands.distinct().forEach { root ->
                addAll(unreadableOf(root, WowJson.mapper, emptySet(), models, checkRoot = true))
            }
            requests.distinct().forEach { root ->
                addAll(unreadableOf(root, WowJson.mapper, declared, models, checkRoot = true))
            }
        }.distinct()
        check(unreadableProblems.isEmpty()) { unreadableProblem(unreadableProblems) }

        val stored = UnwrappedPlaces(StateJson.mapper, command = false)
        val sent by lazy { UnwrappedPlaces(WowJson.mapper, command = true) }
        val unwrapped = statesAndEvents.distinct().map { unwrappedOf(it, stored, models) } +
            commands.distinct().map { unwrappedOf(it, sent, models) }
        val unwrappedNulls = unwrapped.flatMap { it.nulls }.distinct()
        check(unwrappedNulls.isEmpty()) { unwrappedNullProblem(unwrappedNulls) }
        val apart = unwrapped.flatMap { it.apart }.distinct()
        check(apart.isEmpty()) { UnwrappedPlaces.problem(apart) }
    }

    private fun unreadableOf(
        root: Class<*>,
        reader: JsonMapper,
        declared: Set<String>,
        models: WrittenModels,
        checkRoot: Boolean,
    ): List<String> = UnreadableWalk(declared, checkRoot)
        .also { it.walk(models.of(root, StateJson.mapper, reader), root.name) }
        .found

    private fun roundTripOf(
        root: Class<*>,
        reader: JsonMapper,
        models: WrittenModels,
        warn: (String) -> Unit,
    ): List<String> =
        RoundTripWalk(reader = reader, warn = warn).also {
            it.walk(models.of(root, StateJson.mapper, reader), root.name)
        }.found

    private fun unwrappedOf(root: Class<*>, places: UnwrappedPlaces, models: WrittenModels): UnwrappedWalk {
        val model = models.of(root, StateJson.mapper, places.reader)
        return UnwrappedWalk(model, places) { models.of(it, StateJson.mapper, places.reader) }
            .also { it.walk(model, root.name) }
    }

    private fun readableMapKeysOf(
        root: Class<*>,
        reader: JsonMapper,
        models: WrittenModels,
        warn: (String) -> Unit,
    ): List<String> =
        RoundTripWalk(checkWriteRoundTrip = false, reader = reader, warn = warn)
            .also { it.walk(models.of(root, StateJson.mapper, reader), root.name) }
            .found

    private fun unreadableProblem(problems: List<String>): String =
        "Payloads whose classes read a value Wow's JSON has no reader for: ${problems.joinToString("; ")}. " +
            "Wow's JSON writes such a value as an empty object or cannot reconstruct it when reading back (for " +
            "example a Kotlin function type). Give the type a reader (@JsonDeserialize using or converter), keep the " +
            "value out of a stored class, or @JsonIgnore it with a default where the class is not stored."

    private fun shapeProblem(problems: List<String>): String =
        "Contract types use shapes Wow's schema generation refuses: ${problems.joinToString("; ")}. " +
            "Use a supported contract shape, or declare the schema explicitly in " +
            "wow { schemaOverrides.put(\"<class or class#property>\", \"<JSON Schema>\") } and give it a reader."

    private fun roundTripProblem(problems: List<String>): String =
        "Payloads whose JSON Wow's state/command mappers write cannot be read back: " +
            "${problems.joinToString("; ")}. Change the type so its written JSON and reader agree (add @JsonValue " +
            "or a property-based creator, remove @JsonFormat(shape = OBJECT) from enums, pair @JsonAnyGetter with " +
            "@JsonAnySetter, add a matching KeyDeserializer via @JsonDeserialize(keyUsing = …) or single-String " +
            "@JsonCreator for map keys (making the reader the exact inverse of @JsonKey, or normalizing/validating " +
            "in the key's constructor so unreadable values cannot exist), give each polymorphic " +
            "subtype a type id of its own, or make an inner class a nested one: " +
            "Kotlin's without inner, Java's static)."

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
        private val wrapped = EnteredValues()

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
                is Node.Union -> walkUnion(model, node, path)
                is Node.Unknown -> checkUnknown(node, path)
                is Node.Declared -> walkWrapped(model, node, path)
                is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
            }
        }

        private fun walkUnion(model: WrittenModel, node: Node.Union, path: String) {
            node.branches.forEach { branch ->
                val leaf = branch.node.type.rawClass
                val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
                walkNode(model, branch.node, branchPath)
            }
        }

        /** What [node] is written as, unless a schema is declared of the class it is of, which describes it (#10389). */
        private fun walkWrapped(model: WrittenModel, node: Node.Declared, path: String) {
            if (WrappedValues.isDeclared(model, node, declared) || !wrapped.enter(node)) return
            // Kotlin's Sequence is written via SequenceToIteratorConverter -> IteratorSerializer, which is not a
            // direct contract shape; leave Sequence accepted while still refusing a direct java.util.Iterator.
            if (node.by == Node.DeclaredBy.CONVERTER && Sequence::class.java.isAssignableFrom(node.type.rawClass)) return
            val inside = WrappedValues.writtenIn(model, node) ?: return
            walkNode(model, inside, path)
        }

        private fun walkObject(model: WrittenModel, owner: Node.Object, path: String) {
            if (!seenObjects.add(owner)) return
            val raw = owner.type.rawClass
            if (raw.name in declared) return
            checkObjectShapes(owner, raw, path)
            for (property in owner.properties) {
                val propKey = property.declaring
                    ?.takeIf { property.unwrapped == null && WrittenShapes.isOwn(it) }
                    ?.let { "${it.name}#${property.internalName}" }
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
            // Growing types are owned by GrowingWalk (already run in requireEarly) and UnreadValueClasses (non-overridable);
            // early ShapeWalk must not hijack them with an overridable schemaOverrides refusal.
            if (earlyOnly && node.isGrowing) return
            val isEarlyCrash = node.serializer.isEmpty() || node.reason.contains("serialization order")
            if (earlyOnly && !isEarlyCrash) return
            val serializerNote = if (node.serializer.isNotEmpty()) " (${node.serializer})" else ""
            found += "$path (${raw.name}): unsupported serializer/shape$serializerNote: ${node.reason}"
        }
    }

    /**
     * Walks a model to refuse any property a class reads whose value deserializer is Jackson's placeholder
     * `AbstractDeserializer` (for example a Kotlin function type, #9178), directly or inside a readable container, a
     * reference or a value written in the place of another ([WrappedValues]).
     */
    private class UnreadableWalk(
        private val declared: Set<String>,
        private val checkRoot: Boolean,
    ) {
        val found = mutableListOf<String>()
        private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val wrapped = EnteredValues()

        fun walk(model: WrittenModel, path: String) = walkNode(model, model.root, path, inReadable = checkRoot, null)

        private fun walkNode(
            model: WrittenModel,
            node: Node,
            path: String,
            inReadable: Boolean,
            property: Node.Property?,
        ) {
            if (node.type.rawClass.name in declared) return
            when (node) {
                is Node.Bean -> walkObject(model, model.objectOf(node), path, inReadable)
                is Node.Object -> walkObject(model, node, path, inReadable)
                is Node.Array -> walkContainer(
                    model,
                    node.unreadable,
                    node.type,
                    node.element,
                    "$path[]",
                    path,
                    inReadable,
                    property,
                )
                is Node.Map -> walkContainer(
                    model,
                    node.unreadable,
                    node.type,
                    node.value,
                    "$path{}",
                    path,
                    inReadable,
                    property,
                )
                is Node.Reference -> walkContainer(
                    model,
                    node.unreadable,
                    node.type,
                    node.content,
                    path,
                    path,
                    inReadable,
                    property,
                )
                is Node.Union -> walkUnion(model, node, path, inReadable, property)
                is Node.Declared -> walkWrapped(model, node, path, inReadable, property)
                is Node.Unknown -> recordIfUnreadable(node.unreadable, node.type, path, inReadable, property)
                is Node.Scalar -> recordIfUnreadable(node.unreadable, node.type, path, inReadable, property)
                is Node.Enum, is Node.Tree -> Unit
            }
        }

        @Suppress("LongParameterList")
        private fun walkContainer(
            model: WrittenModel,
            unreadable: Boolean,
            type: tools.jackson.databind.JavaType,
            child: Node,
            childPath: String,
            path: String,
            inReadable: Boolean,
            property: Node.Property?,
        ) {
            if (!recordIfUnreadable(unreadable, type, path, inReadable, property)) {
                walkNode(model, child, childPath, inReadable, property)
            }
        }

        private fun walkUnion(
            model: WrittenModel,
            node: Node.Union,
            path: String,
            inReadable: Boolean,
            property: Node.Property?,
        ) {
            if (node.typeId == null) {
                recordIfUnreadable(node.unreadable, node.type, path, inReadable, property)
            }
            node.branches.forEach { branch ->
                val leaf = branch.node.type.rawClass
                val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
                walkNode(model, branch.node, branchPath, inReadable = false, property)
            }
        }

        private fun recordIfUnreadable(
            unreadable: Boolean,
            type: tools.jackson.databind.JavaType,
            path: String,
            inReadable: Boolean,
            property: Node.Property?,
        ): Boolean {
            if (!inReadable || !unreadable || property?.readWhole == true) return false
            val raw = type.rawClass
            found += "$path (${raw.name}): Wow's JSON has no reader for ${raw.name}"
            return true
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
            if (!owner.anySetterReadWhole) {
                WrappedValues.readBackEntryOf(model, owner)?.let { entry ->
                    walkNode(model, entry, "$path{}", inReadable = true, property = null)
                }
            }
        }

        private fun walkProperty(model: WrittenModel, raw: Class<*>, property: Node.Property, path: String) {
            val propKey = property.declaring
                ?.takeIf { property.unwrapped == null && WrittenShapes.isOwn(it) }
                ?.let { "${it.name}#${property.internalName}" }
            if (propKey != null && propKey in declared) return
            val valueType = property.node.type.rawClass.name
            if (valueType in declared) return
            val childPath = "$path.${property.name}"
            if (property.unreadableValue) {
                found += "$childPath ($valueType): ${raw.name}#${property.name} reads $valueType, which Wow's " +
                    "JSON has no reader for"
                return
            }
            // A bean's own reader is the property's, asked above; what a container or a wrapper holds has one of its own.
            val holdsReadable = property.read != null && !property.readWhole && property.node !is Node.Bean
            walkNode(model, property.node, childPath, inReadable = holdsReadable, property)
        }

        private fun walkWrapped(
            model: WrittenModel,
            node: Node.Declared,
            path: String,
            inReadable: Boolean,
            property: Node.Property?,
        ) {
            if (WrappedValues.isDeclared(model, node, declared)) return
            if (inReadable && node.unreadable && property?.readWhole != true) {
                val raw = node.type.rawClass
                found += "$path (${raw.name}): Wow's JSON has no reader for ${raw.name}"
                return
            }
            if (!wrapped.enter(node, inReadable)) return
            if (!WrappedValues.isReadBack(node, property)) return
            WrappedValues.writtenIn(model, node)?.let { walkNode(model, it, path, inReadable, null) }
        }
    }
}
