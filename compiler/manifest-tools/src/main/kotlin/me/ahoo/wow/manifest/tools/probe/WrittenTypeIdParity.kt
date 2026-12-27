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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.tools.model.TypeIds
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.introspect.AnnotatedMember
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Type-id parity checks shared between [WrittenSchemaParity] (states, events, commands, responses) and the
 * type-id-only walk over route requests and write-only command properties (#11116).
 */
internal object WrittenTypeIdParity {
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    private const val ADDITIONAL_PROPERTIES = "additionalProperties"
    private const val WOW_CLASS = SchemaDialect.CLASS

    /** Fails if any written root in [manifest] diverges from [defs], or any command/request diverges in type id. */
    fun require(
        manifest: Manifest,
        defs: Map<String, Any?>,
        declared: Set<String>,
        models: WrittenModels,
        loadOrNull: (String) -> Class<*>?,
    ) {
        val written = buildList {
            manifest.contexts.forEach { context ->
                context.aggregates.forEach { aggregate ->
                    add(aggregate.state.schema)
                    aggregate.events.forEach { add(it.schema) }
                    aggregate.commands.forEach { add(it.schema) }
                }
                context.commands.forEach { add(it.schema) }
                context.routes.mapNotNull { it.response }.flatMapTo(this, Manifest::refsOf)
            }
        }
        val commands = manifest.contexts.flatMap { c -> c.commands + c.aggregates.flatMap { it.commands } }
            .map { it.schema }
        val requests = manifest.contexts.flatMap { it.routes }.mapNotNull { it.request }.flatMap(Manifest::refsOf)
        val writtenRoots = rootsOf(written, defs, loadOrNull)
        val typeIdRoots = rootsOf(requests + commands, defs, loadOrNull)
        val found = (
            WrittenSchemaParity.problems(writtenRoots, defs, declared, models) +
                typeIdProblems(typeIdRoots, defs, declared, models)
            ).distinct()
        check(found.isEmpty()) { WrittenSchemaParity.problem(found) }
    }

    private fun rootsOf(
        refs: Iterable<String>,
        defs: Map<String, Any?>,
        loadOrNull: (String) -> Class<*>?,
    ): Map<String, Class<*>> = buildMap {
        val schemas = Schemas(defs)
        for (ref in refs) {
            if (!Manifest.isSchemaRef(ref)) continue
            val key = Manifest.schemaKey(ref)
            if (key in this) continue
            val binary = schemas.classNameOf(key) ?: continue
            loadOrNull(binary)?.let { put(key, it) }
        }
    }

    /** Type-id divergences (and write-only multi-id subtypes) for [roots], skipping [declared] overrides. */
    fun typeIdProblems(
        roots: Map<String, Class<*>>,
        defs: Map<String, Any?>,
        declared: Set<String>,
        models: WrittenModels,
    ): List<String> = buildList {
        roots.forEach { (key, root) ->
            if (root.name in declared) return@forEach
            val schema = defs[key].asSchema() ?: return@forEach
            val model = models.of(root, StateJson.mapper, StateJson.mapper)
            TypeIdWalk(WrittenSchemaParity.Walk(defs, declared), declared)
                .also { it.check(model, model.root, schema, root.name, false, null, false, false) }
                .found.let(::addAll)
        }
    }.distinct()

    /** Flattens nested `anyOf`/`oneOf` and single-element `allOf` union wrappers without cycling. */
    fun flatAlternatives(
        walk: WrittenSchemaParity.Walk,
        schema: Map<String, Any?>,
        seen: MutableSet<Map<String, Any?>> = java.util.Collections.newSetFromMap(IdentityHashMap()),
        seenRefs: Set<String> = emptySet(),
    ): List<Map<String, Any?>> {
        val rawBranches = ((schema["anyOf"] ?: schema["oneOf"]) as? List<*>)?.mapNotNull { it.asSchema() }
            ?.filterNot { it["type"] == "null" && it.size == 1 }.orEmpty()
        if (rawBranches.isNotEmpty()) {
            return rawBranches.flatMap { rawAlt ->
                val ref = rawAlt[REF] as? String
                val resolved = walk.resolve(rawAlt, seenRefs)
                if ((ref != null && ref in seenRefs) || !seen.add(resolved)) {
                    listOf(resolved)
                } else {
                    unwrapAlternative(walk, resolved, seen, if (ref != null) seenRefs + ref else seenRefs)
                }
            }
        }
        val unwrapped = unwrapSingleAllOf(walk, schema, seenRefs) ?: return emptyList()
        return flatAlternatives(walk, unwrapped.first, seen, unwrapped.second)
    }

    private fun unwrapAlternative(
        walk: WrittenSchemaParity.Walk,
        alt: Map<String, Any?>,
        seen: MutableSet<Map<String, Any?>>,
        seenRefs: Set<String>,
    ): List<Map<String, Any?>> {
        val nested = flatAlternatives(walk, alt, seen, seenRefs)
        if (nested.isNotEmpty()) return nested
        val unwrapped = unwrapSingleAllOf(walk, alt, seenRefs) ?: return listOf(alt)
        return if (!seen.add(unwrapped.first)) {
            listOf(unwrapped.first)
        } else {
            unwrapAlternative(walk, unwrapped.first, seen, unwrapped.second)
        }
    }

    private fun unwrapSingleAllOf(
        walk: WrittenSchemaParity.Walk,
        schema: Map<String, Any?>,
        seenRefs: Set<String>,
    ): Pair<Map<String, Any?>, Set<String>>? {
        val ref = schema[REF] as? String
        if (ref != null && ref in seenRefs) return null
        val nextRefs = if (ref != null) seenRefs + ref else seenRefs
        val resolved = walk.unwrapNullable(walk.resolve(schema, seenRefs))
        if (PROPERTIES in resolved || "type" in resolved) return null
        val single = (resolved["allOf"] as? List<*>)?.singleOrNull().asSchema() ?: return null
        val singleRef = single[REF] as? String
        if (singleRef != null && singleRef in nextRefs) return null
        val finalRefs = if (singleRef != null) nextRefs + singleRef else nextRefs
        return walk.resolve(single, nextRefs) to finalRefs
    }

    /** Matches [branch] against [alternatives] and records a mismatch when its described type id disagrees. */
    fun matchBranch(
        walk: WrittenSchemaParity.Walk,
        branch: Node.Branch,
        inclusion: Node.TypeIdInclusion?,
        typeIdProp: String?,
        alternatives: List<Map<String, Any?>>,
        branchPath: String,
        found: MutableList<String>,
    ): Pair<Map<String, Any?>, String?>? {
        val leafName = branch.node.type.rawClass.name
        if (inclusion == Node.TypeIdInclusion.WRAPPER_OBJECT && branch.name != null) {
            return matchWrapperObject(walk, branch.name, leafName, alternatives, branchPath, found)
        }
        if (inclusion == Node.TypeIdInclusion.WRAPPER_ARRAY) {
            return matchWrapperArray(walk, branch.name, leafName, alternatives, branchPath, found)
        }
        val direct = alternatives.firstOrNull { rawClassOf(walk, it) == leafName }
            ?: if (typeIdProp != null && branch.name != null) {
                alternatives.firstOrNull { alt -> describedPropertyTypeId(walk, alt, typeIdProp, emptySet()) == branch.name }
            } else {
                null
            }
        if (direct != null) {
            checkPropertyTypeId(walk, branch, inclusion, typeIdProp, direct, branchPath, found)
        }
        return direct?.let { it to typeIdProp }
    }

    /** Checks that [schema]'s described discriminator property matches [branch]'s written type id. */
    fun checkPropertyTypeId(
        walk: WrittenSchemaParity.Walk,
        branch: Node.Branch,
        inclusion: Node.TypeIdInclusion?,
        typeIdProp: String?,
        schema: Map<String, Any?>,
        branchPath: String,
        found: MutableList<String>,
    ) {
        if (typeIdProp == null || branch.name == null) return
        if (inclusion != Node.TypeIdInclusion.PROPERTY && inclusion != Node.TypeIdInclusion.EXISTING_PROPERTY) return
        val described = describedPropertyTypeId(walk, schema, typeIdProp, emptySet())
        if (described != null && described != branch.name) {
            recordTypeIdMismatch(found, branchPath, branch.node.type.rawClass.name, branch.name, described)
        }
    }

    private fun matchWrapperObject(
        walk: WrittenSchemaParity.Walk,
        written: String,
        leafName: String,
        alternatives: List<Map<String, Any?>>,
        branchPath: String,
        found: MutableList<String>,
    ): Pair<Map<String, Any?>, String?>? {
        alternatives.firstOrNull { written in it[PROPERTIES].asSchemaMap() }?.let { wrapper ->
            return wrapper[PROPERTIES].asSchemaMap().getValue(written) to null
        }
        for (alt in alternatives) {
            val entry = alt[PROPERTIES].asSchemaMap().entries.singleOrNull() ?: continue
            if (rawClassOf(walk, entry.value) == leafName) {
                recordTypeIdMismatch(found, branchPath, leafName, written, entry.key)
                return entry.value to null
            }
        }
        return null
    }

    private fun matchWrapperArray(
        walk: WrittenSchemaParity.Walk,
        written: String?,
        leafName: String,
        alternatives: List<Map<String, Any?>>,
        branchPath: String,
        found: MutableList<String>,
    ): Pair<Map<String, Any?>, String?>? {
        alternatives.firstOrNull { alt ->
            prefixItem(alt, 0)?.let(::literalString) == written
        }?.let { tuple ->
            return prefixItem(tuple, 1)?.let { it to null }
        }
        if (written != null) {
            for (alt in alternatives) {
                val inner = prefixItem(alt, 1) ?: continue
                val described = prefixItem(alt, 0)?.let(::literalString) ?: continue
                if (rawClassOf(walk, inner) == leafName) {
                    recordTypeIdMismatch(found, branchPath, leafName, written, described)
                    return inner to null
                }
            }
        }
        return null
    }

    private fun prefixItem(schema: Map<String, Any?>, index: Int): Map<String, Any?>? =
        (schema["prefixItems"] as? List<*>)?.getOrNull(index).asSchema()

    private fun recordTypeIdMismatch(
        found: MutableList<String>,
        path: String,
        leafName: String,
        written: String,
        described: String,
    ) {
        found += "$path ($leafName): its type id is written as '$written', but the schema describes " +
            "'$described': name it with name in @JsonSubTypes.Type on the declaring type, or @JsonTypeName on the class"
    }

    private fun rawClassOf(walk: WrittenSchemaParity.Walk, schema: Map<String, Any?>): String? =
        (walk.effectiveObject(schema)[WOW_CLASS] as? String)?.substringBefore('(')

    private fun describedPropertyTypeId(
        walk: WrittenSchemaParity.Walk,
        schema: Map<String, Any?>,
        prop: String,
        seenRefs: Set<String>,
    ): String? {
        val ref = schema[REF] as? String
        if (ref != null && ref in seenRefs) return null
        val nextSeen = if (ref != null) seenRefs + ref else seenRefs
        val resolved = walk.unwrapNullable(walk.resolve(schema, seenRefs))
        resolved[PROPERTIES].asSchemaMap()[prop]?.let(::literalString)?.let { return it }
        val allOf = (resolved["allOf"] as? List<*>)?.mapNotNull { it.asSchema() } ?: return null
        return allOf.firstNotNullOfOrNull { describedPropertyTypeId(walk, it, prop, nextSeen) }
    }

    private fun literalString(schema: Map<String, Any?>): String? = schema["const"] as? String

    private class TypeIdWalk(
        private val walk: WrittenSchemaParity.Walk,
        private val declared: Set<String>,
    ) {
        val found = mutableListOf<String>()
        private val visited = IdentityHashMap<Node.Object, MutableSet<Pair<Map<String, Any?>, Boolean>>>()
        private val visitedHeld = HashSet<Triple<Int, Map<String, Any?>, Boolean>>()

        fun check(
            model: WrittenModel,
            written: Node,
            rawSchema: Map<String, Any?>,
            path: String,
            inWriteOnly: Boolean,
            member: AnnotatedMember?,
            subtype: Boolean,
            content: Boolean,
        ) {
            if (model.isDeclared(written, declared)) return
            val node = model.heldAt(written)
            val rawClass = node.type.rawClass
            val schema = walk.unwrapNullable(walk.resolve(rawSchema))
            if (written is Node.Declared && written.ref != null &&
                !visitedHeld.add(Triple(written.ref, schema, inWriteOnly))
            ) {
                return
            }
            if (inWriteOnly) {
                found += TypeIds.multiTypeIdProblemsFor(rawClass, member, path, subtype, content)
            }
            checkNode(model, node, rawSchema, schema, path, inWriteOnly, member != null && hasPolymorphicInfo(member))
        }

        private fun checkNode(
            model: WrittenModel,
            node: Node,
            rawSchema: Map<String, Any?>,
            schema: Map<String, Any?>,
            path: String,
            inWriteOnly: Boolean,
            contentTyped: Boolean,
        ) = when (node) {
            is Node.Bean -> checkObject(model, model.objectOf(node), schema, path, inWriteOnly)
            is Node.Array -> schema["items"].asSchema()?.let {
                check(model, node.element, it, "$path[]", inWriteOnly, null, false, contentTyped)
            }
            is Node.Map -> schema[ADDITIONAL_PROPERTIES].asSchema()?.let {
                check(model, node.value, it, "$path{}", inWriteOnly, null, false, contentTyped)
            }
            is Node.Reference -> check(model, node.content, rawSchema, path, inWriteOnly, null, false, contentTyped)
            is Node.Union -> checkUnion(model, node, schema, path, inWriteOnly)
            is Node.Object, is Node.Scalar, is Node.Enum, is Node.Tree, is Node.Declared, is Node.Unknown -> Unit
        }

        private fun checkObject(
            model: WrittenModel,
            owner: Node.Object,
            rawSchema: Map<String, Any?>,
            path: String,
            inWriteOnly: Boolean,
        ) {
            if (WrittenShapes.UNWALKED_PACKAGES.any { owner.type.rawClass.name.startsWith(it) }) return
            val effective = walk.effectiveObject(rawSchema)
            if (!visited.computeIfAbsent(owner) { mutableSetOf() }.add(effective to inWriteOnly)) return
            val described = effective[PROPERTIES].asSchemaMap()
            walkProperties(model, owner, described, path, inWriteOnly, "", "", HashSet())
        }

        private fun walkProperties(
            model: WrittenModel,
            owner: Node.Object,
            described: Map<String, Map<String, Any?>>,
            path: String,
            inWriteOnly: Boolean,
            prefix: String,
            suffix: String,
            seen: MutableSet<Node.Object>,
        ) {
            if (!seen.add(owner)) return
            val members = if (inWriteOnly || owner.properties.any { it.writeOnly }) {
                StateJson.mapper._deserializationContext().introspectBeanDescription(owner.type).findProperties()
                    .associate { it.internalName to it.primaryMember }
            } else {
                emptyMap()
            }
            for (prop in owner.properties) {
                val unwrapped = prop.unwrapped
                if (unwrapped != null) {
                    model.objectOf(prop.node)?.let { inner ->
                        walkProperties(
                            model,
                            inner,
                            described,
                            path,
                            inWriteOnly || prop.writeOnly,
                            prefix + unwrapped.prefix,
                            unwrapped.suffix + suffix,
                            seen,
                        )
                    }
                    continue
                }
                val name = "$prefix${prop.name}$suffix"
                val propKey = prop.declaring
                    ?.takeIf { WrittenShapes.isOwn(it) }
                    ?.let { "${it.name}#${prop.internalName}" }
                val propSchema = described[name]
                if (propSchema != null && propKey !in declared) {
                    val writeOnly = inWriteOnly || prop.writeOnly
                    check(
                        model,
                        prop.node,
                        propSchema,
                        "$path.$name",
                        writeOnly,
                        members[prop.internalName],
                        false,
                        false,
                    )
                }
            }
        }

        private fun checkUnion(
            model: WrittenModel,
            node: Node.Union,
            schema: Map<String, Any?>,
            path: String,
            inWriteOnly: Boolean,
        ) {
            val branches = WrittenSchemaParity.expectedBranchesOf(node)
            val alternatives = flatAlternatives(walk, schema)
            val inclusion = node.typeId?.inclusion
            val typeIdProp = node.typeId?.property
            if (alternatives.isEmpty()) {
                if (branches.size == 1) {
                    val only = branches.single()
                    val effective = walk.effectiveObject(schema)
                    val matched = matchBranch(walk, only, inclusion, typeIdProp, listOf(effective), path, found)
                    if (matched != null) {
                        check(model, only.node, matched.first, path, inWriteOnly, null, true, false)
                    } else {
                        checkPropertyTypeId(walk, only, inclusion, typeIdProp, schema, path, found)
                        check(model, only.node, schema, path, inWriteOnly, null, true, false)
                    }
                }
                return
            }
            for (branch in branches) {
                val leaf = branch.node.type.rawClass
                val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
                val matched = matchBranch(walk, branch, inclusion, typeIdProp, alternatives, branchPath, found)
                if (matched == null) {
                    if (leaf.name !in declared) {
                        found += "$branchPath (${leaf.name}): union subtype is written by Jackson " +
                            "but missing from schema alternatives"
                    }
                    continue
                }
                check(model, branch.node, matched.first, branchPath, inWriteOnly, null, true, false)
            }
        }

        private fun hasPolymorphicInfo(member: AnnotatedMember): Boolean {
            val config = StateJson.mapper.deserializationConfig()
            return config.annotationIntrospector.findPolymorphicTypeInfo(config, member) != null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun Any?.asSchema(): Map<String, Any?>? = this as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun Any?.asSchemaMap(): Map<String, Map<String, Any?>> =
        (this as? Map<String, Map<String, Any?>>).orEmpty()
}
