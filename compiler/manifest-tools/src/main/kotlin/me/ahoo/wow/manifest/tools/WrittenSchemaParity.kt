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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.github.victools.jsonschema.generator.FieldScope
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.StateJson
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.WrittenNode as Node

/**
 * Independent consistency check between [WrittenModel] (what Jackson's serializers actually write) and the generated
 * JSON Schemas in `$defs` (#7812, #7850 item 5):
 *
 * - Every `@Sensitive` leaf written by Jackson must carry `x-wow-sensitive` at that exact path in the schema.
 * - Every property Jackson writes must be declared by the schema (or covered by `additionalProperties` for dynamic
 *   `@JsonAppend` / `@JsonAnyGetter` entries) and must not be marked `writeOnly: true`.
 * - Every `writeOnly` property present in the schema must carry `writeOnly: true`, and every non-`writeOnly` property
 *   declared in the schema (excluding union discriminators) must actually be written by Jackson (catching class-level
 *   `@JsonSerialize(as = View::class)` omitting a state property, #7850 item 5).
 * - Open objects (`@JsonAnyGetter`), arrays, maps, references, unions, scalars, and enums must agree in kind.
 *
 * Classes and properties explicitly declared in `wow { schemaOverrides }` are skipped (their authors own those schemas).
 */
internal object WrittenSchemaParity {
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    private const val ADDITIONAL_PROPERTIES = "additionalProperties"
    private const val SENSITIVE = "x-wow-sensitive"
    private const val WRITE_ONLY = "writeOnly"
    private const val WOW_CLASS = "x-wow-class"

    private val UNWALKED = WrittenShapes.UNWALKED_PACKAGES

    /**
     * Whether [field] is neither written nor read by Jackson on its schema target class (e.g., excluded by
     * `@JsonIncludeProperties`, #7939, or conflicting `WRITE_ONLY`/`READ_ONLY` access marks), which victools' Jackson
     * module does not drop.
     */
    fun excludedByJackson(field: FieldScope): Boolean {
        val target = field.declarationDetails.schemaTargetType.erasedType
        val name = field.declaredName
        return !JacksonReads.writes(JacksonReads.writing(target), name) &&
            !JacksonReads.reads(JacksonReads.reading(target), name)
    }

    /** Fails if any root in [roots] diverges from its schema in [defs], skipping [declared] overrides. */
    fun require(
        roots: Map<String, Class<*>>,
        defs: Map<String, Any?>,
        declared: Set<String>,
        models: WrittenModels,
    ) {
        val found = problems(roots, defs, declared, models)
        check(found.isEmpty()) { problem(found) }
    }

    /** Divergences between [WrittenModel] and [defs] for each root in [roots], skipping [declared] overrides. */
    fun problems(
        roots: Map<String, Class<*>>,
        defs: Map<String, Any?>,
        declared: Set<String>,
        models: WrittenModels,
    ): List<String> = buildList {
        roots.forEach { (key, root) ->
            if (root.name in declared) return@forEach
            val schema = defs[key].asSchema() ?: return@forEach
            val model = models.of(root, StateJson.mapper, StateJson.mapper)
            Walk(defs, declared).also { it.check(model, model.root, schema, root.name, discriminator = null) }
                .found.let(::addAll)
        }
    }.distinct()

    fun problem(problems: List<String>): String =
        "Generated schemas disagree with what Wow's JSON writes (#7812): ${problems.joinToString("; ")}. " +
            "Fix the type's Jackson annotations so its written JSON and schema agree, or declare the schema explicitly " +
            "in wow { schemaOverrides.put(\"<class or class#property>\", \"<JSON Schema>\") }."

    private class Walk(
        private val defs: Map<String, Any?>,
        private val declared: Set<String>,
    ) {
        val found = mutableListOf<String>()
        private val visited = IdentityHashMap<Node.Object, MutableSet<Map<String, Any?>>>()

        fun check(
            model: WrittenModel,
            node: Node,
            rawSchema: Map<String, Any?>,
            path: String,
            discriminator: String?,
        ) {
            val rawClass = node.type.rawClass
            if (rawClass.name in declared || StoredQueryTypes.isQueryType(rawClass)) return
            val schema = unwrapNullable(resolve(rawSchema))
            if (isSensitiveClass(rawClass) && !isSensitiveSchema(rawSchema) && !isSensitiveSchema(schema)) {
                found += "$path (${rawClass.name}): @Sensitive type is written without $SENSITIVE in its schema"
            }
            checkNode(model, node, rawSchema, schema, path, discriminator)
        }

        private fun checkNode(
            model: WrittenModel,
            node: Node,
            rawSchema: Map<String, Any?>,
            schema: Map<String, Any?>,
            path: String,
            discriminator: String?,
        ) = when (node) {
            is Node.Bean -> checkObject(model, model.objectOf(node), schema, path, discriminator)
            is Node.Object -> checkObject(model, node, schema, path, discriminator)
            is Node.Array -> checkArray(model, node, schema, path)
            is Node.Map -> checkMap(model, node, schema, path)
            is Node.Reference -> check(model, node.content, rawSchema, path, discriminator = null)
            is Node.Union -> checkUnion(model, node, schema, path)
            is Node.Scalar, is Node.Enum -> checkValueShape(node, schema, path)
            is Node.Tree -> checkTree(node, schema, path)
            is Node.Declared, is Node.Unknown -> Unit
        }

        private fun checkObject(
            model: WrittenModel,
            owner: Node.Object,
            rawSchema: Map<String, Any?>,
            path: String,
            discriminator: String?,
        ) {
            val rawClass = owner.type.rawClass
            if (UNWALKED.any { rawClass.name.startsWith(it) }) return
            val effective = effectiveObject(rawSchema)
            if (!visited.computeIfAbsent(owner) { mutableSetOf() }.add(effective)) return

            if (!isObjectSchema(effective)) {
                found += "$path (${rawClass.name}): written as a JSON object, but schema describes ${describeType(effective)}"
                return
            }

            val described = effective[PROPERTIES].asSchemaMap()
            val openSchema = effective[ADDITIONAL_PROPERTIES] == true || effective[ADDITIONAL_PROPERTIES] is Map<*, *>
            if (owner.open?.anyGetter != null && !openSchema) {
                found += "$path (${rawClass.name}): @JsonAnyGetter writes dynamic properties, but schema is closed"
            }

            val writtenNames = HashSet<String>()
            for (placed in model.writtenOf(owner)) {
                checkPlaced(model, owner, placed, described, openSchema, writtenNames, path)
            }
            checkUnwrittenAndExtraProperties(model, owner, described, writtenNames, discriminator, path)
        }

        private fun checkPlaced(
            model: WrittenModel,
            owner: Node.Object,
            placed: Node.Placed,
            described: Map<String, Map<String, Any?>>,
            openSchema: Boolean,
            writtenNames: MutableSet<String>,
            path: String,
        ) {
            val rawClass = owner.type.rawClass
            when (placed.kind) {
                Node.Placed.Kind.ANY_GETTER -> Unit
                Node.Placed.Kind.APPENDED -> {
                    writtenNames += placed.name
                    if (placed.name !in described && !openSchema) {
                        found += "$path.${placed.name} (${rawClass.name}): @JsonAppend writes '${placed.name}', " +
                            "which schema does not declare"
                    }
                }
                Node.Placed.Kind.TYPE_ID -> {
                    writtenNames += placed.name
                    if (placed.name !in described && !openSchema) {
                        found += "$path.${placed.name} (${rawClass.name}): external type id '${placed.name}' is " +
                            "not declared in schema"
                    }
                }
                Node.Placed.Kind.PROPERTY -> checkPlacedProperty(
                    model,
                    owner,
                    placed,
                    described,
                    openSchema,
                    writtenNames,
                    path,
                )
            }
        }

        private fun checkPlacedProperty(
            model: WrittenModel,
            owner: Node.Object,
            placed: Node.Placed,
            described: Map<String, Map<String, Any?>>,
            openSchema: Boolean,
            writtenNames: MutableSet<String>,
            path: String,
        ) {
            val prop = checkNotNull(placed.property)
            val rawClass = owner.type.rawClass
            val name = placed.name
            val childPath = "$path.$name"
            writtenNames += name
            val propKey = prop.declaring?.let { "${it.name}#${prop.internalName}" }
            val propSchema = described[name]
            val sensitive = prop.sensitive || placed.through.any { it.sensitive }
            if (propSchema == null) {
                if (propKey != null && propKey in declared && !sensitive) return
                if (sensitive) {
                    found += "$childPath (${rawClass.name}): @Sensitive property '$name' is written by Jackson " +
                        "but missing from schema"
                } else if (!openSchema) {
                    found += "$childPath (${rawClass.name}): Jackson writes '$name', which schema does not declare"
                }
                return
            }
            if (propSchema[WRITE_ONLY] == true) {
                found += "$childPath (${rawClass.name}): Jackson writes '$name', but schema marks it writeOnly"
            }
            if (sensitive && !isSensitiveSchema(propSchema)) {
                found += "$childPath (${rawClass.name}): @Sensitive property '$name' is written without $SENSITIVE in schema"
            }
            if (propKey != null && propKey in declared) return
            check(model, prop.node, propSchema, childPath, discriminator = null)
        }

        private fun checkUnwrittenAndExtraProperties(
            model: WrittenModel,
            owner: Node.Object,
            described: Map<String, Map<String, Any?>>,
            writtenNames: Set<String>,
            discriminator: String?,
            path: String,
        ) {
            val rawClass = owner.type.rawClass
            val writeOnlyNames = writeOnlyNamesOf(model, owner, "", "")
            for (name in writeOnlyNames) {
                val propSchema = described[name] ?: continue
                if (propSchema[WRITE_ONLY] != true) {
                    found += "$path.$name (${rawClass.name}): write-only property '$name' lacks writeOnly: true in schema"
                }
            }
            for ((schemaName, propSchema) in described) {
                if (schemaName in writtenNames) continue
                if (propSchema[WRITE_ONLY] == true && schemaName in writeOnlyNames) continue
                if (schemaName == discriminator && isDiscriminatorSchema(propSchema)) continue
                found += "$path.$schemaName (${rawClass.name}): schema declares '$schemaName', which Wow's JSON does not write"
            }
        }

        private fun writeOnlyNamesOf(
            model: WrittenModel,
            owner: Node.Object,
            prefix: String,
            suffix: String,
            seen: MutableSet<Node.Object> = java.util.Collections.newSetFromMap(IdentityHashMap()),
        ): Set<String> {
            if (!seen.add(owner)) return emptySet()
            return buildSet {
                for (prop in owner.properties) {
                    val unwrapped = prop.unwrapped
                    if (unwrapped != null) {
                        model.objectOf(prop.node)?.let { inner ->
                            addAll(
                                writeOnlyNamesOf(
                                    model,
                                    inner,
                                    prefix + unwrapped.prefix,
                                    unwrapped.suffix + suffix,
                                    seen,
                                ),
                            )
                        }
                    } else if (prop.writeOnly) {
                        add("$prefix${prop.name}$suffix")
                    }
                }
            }
        }

        private fun checkArray(model: WrittenModel, node: Node.Array, schema: Map<String, Any?>, path: String) {
            if (!isArraySchema(schema)) {
                found += "$path (${node.type.rawClass.name}): written as a JSON array, but schema describes ${describeType(schema)}"
                return
            }
            val items = schema["items"].asSchema() ?: return
            check(model, node.element, items, "$path[]", discriminator = null)
        }

        private fun isArraySchema(schema: Map<String, Any?>): Boolean =
            schema.isEmpty() || "array" in typesOf(schema) || "items" in schema || "prefixItems" in schema

        private fun checkMap(model: WrittenModel, node: Node.Map, schema: Map<String, Any?>, path: String) {
            val types = typesOf(schema)
            if (schema.isNotEmpty() && "object" !in types && ADDITIONAL_PROPERTIES !in schema) {
                found += "$path (${node.type.rawClass.name}): written as a JSON object map, but schema describes ${describeType(schema)}"
                return
            }
            val values = schema[ADDITIONAL_PROPERTIES].asSchema() ?: return
            check(model, node.value, values, "$path{}", discriminator = null)
        }

        private fun checkUnion(model: WrittenModel, node: Node.Union, schema: Map<String, Any?>, path: String) {
            val branches = expectedBranchesOf(node)
            val alternatives = alternativesOf(schema)
            if (alternatives.isEmpty()) {
                checkSingleOrMissingUnion(model, node, branches, schema, path)
                return
            }
            val inclusion = node.typeId?.inclusion
            for (branch in branches) {
                val leaf = branch.node.type.rawClass
                if (leaf.name in declared) continue
                val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
                val matched = matchBranch(branch, inclusion, node.typeId?.property, alternatives)
                if (matched == null) {
                    found += "$branchPath (${leaf.name}): union subtype is written by Jackson " +
                        "but missing from schema alternatives"
                    continue
                }
                check(model, branch.node, matched.first, branchPath, discriminator = matched.second)
            }
        }

        private fun expectedBranchesOf(node: Node.Union): List<Node.Branch> {
            val base = node.type.rawClass
            val listed = base.getAnnotation(JsonSubTypes::class.java)?.value ?: return node.branches
            val listsSelf = listed.any { it.value.java == base }
            return if (listsSelf) node.branches else node.branches.filterNot { it.node.type.rawClass == base }
        }

        private fun checkSingleOrMissingUnion(
            model: WrittenModel,
            node: Node.Union,
            branches: List<Node.Branch>,
            schema: Map<String, Any?>,
            path: String,
        ) {
            if (branches.size == 1) {
                val only = branches.single()
                val effective = effectiveObject(schema)
                val matched = matchBranch(only, node.typeId?.inclusion, node.typeId?.property, listOf(effective))
                if (matched != null) {
                    check(model, only.node, matched.first, path, discriminator = matched.second)
                } else {
                    check(model, only.node, schema, path, discriminator = node.typeId?.property)
                }
            } else if (branches.size > 1 && !node.readAs) {
                found += "$path (${node.type.rawClass.name}): polymorphic union has ${branches.size} subtypes, " +
                    "but schema has no anyOf/oneOf alternatives"
            }
        }

        private fun matchBranch(
            branch: Node.Branch,
            inclusion: Node.TypeIdInclusion?,
            typeIdProp: String?,
            alternatives: List<Map<String, Any?>>,
        ): Pair<Map<String, Any?>, String?>? {
            val leafName = branch.node.type.rawClass.name
            if (inclusion == Node.TypeIdInclusion.WRAPPER_OBJECT && branch.name != null) {
                val wrapper = alternatives.firstOrNull { branch.name in it[PROPERTIES].asSchemaMap() } ?: return null
                val inner = wrapper[PROPERTIES].asSchemaMap()[branch.name] ?: return null
                return inner to null
            }
            if (inclusion == Node.TypeIdInclusion.WRAPPER_ARRAY) {
                val tuple = alternatives.firstOrNull { alt ->
                    val prefix = alt["prefixItems"] as? List<*> ?: return@firstOrNull false
                    val first = prefix.firstOrNull().asSchema()
                    first?.get("const") == branch.name ||
                        (first?.get("enum") as? List<*>)?.singleOrNull() == branch.name
                } ?: return null
                val inner = (tuple["prefixItems"] as? List<*>)?.getOrNull(1).asSchema() ?: return null
                return inner to null
            }
            val direct = alternatives.firstOrNull { effectiveObject(it)[WOW_CLASS] == leafName }
                ?: if (typeIdProp != null && branch.name != null) {
                    alternatives.firstOrNull { alt ->
                        effectiveObject(alt)[PROPERTIES].asSchemaMap()[typeIdProp]?.get("const") == branch.name
                    }
                } else {
                    null
                }
            return direct?.let { it to typeIdProp }
        }

        private fun checkValueShape(node: Node, schema: Map<String, Any?>, path: String) {
            if (schema.isEmpty()) return
            if (PROPERTIES in schema) {
                found += "$path (${node.type.rawClass.name}): written as a scalar/enum, but schema describes an object"
            }
        }

        private fun checkTree(node: Node.Tree, schema: Map<String, Any?>, path: String) {
            if (PROPERTIES in schema) {
                found += "$path (${node.type.rawClass.name}): Jackson tree is described with bean properties"
            }
        }

        private fun resolve(schema: Map<String, Any?>, seen: Set<String> = emptySet()): Map<String, Any?> {
            val ref = schema[REF] as? String ?: return schema
            if (ref in seen || !Manifest.isSchemaRef(ref)) return schema
            val target = defs[Manifest.schemaKey(ref)].asSchema() ?: return schema
            val merged = resolve(target, seen + ref)
            val siblings = schema - REF
            if (siblings.isEmpty()) return merged
            val result = LinkedHashMap<String, Any?>(merged)
            result.putAll(siblings)
            val mergedProps = merged[PROPERTIES].asSchemaMap()
            val siblingProps = siblings[PROPERTIES].asSchemaMap()
            if (mergedProps.isNotEmpty() && siblingProps.isNotEmpty()) {
                result[PROPERTIES] = mergedProps + siblingProps
            }
            return result
        }

        private fun unwrapNullable(schema: Map<String, Any?>): Map<String, Any?> {
            val branches = ((schema["anyOf"] ?: schema["oneOf"]) as? List<*>)?.mapNotNull { it.asSchema() }
                ?: return schema
            val nonNull = branches.filterNot { isNullSchema(it) }
            return if (nonNull.size == 1 && nonNull.size < branches.size) {
                val inner = resolve(nonNull.single())
                val siblings = schema - "anyOf" - "oneOf"
                if (siblings.isEmpty()) inner else inner + siblings
            } else {
                schema
            }
        }

        private fun alternativesOf(schema: Map<String, Any?>): List<Map<String, Any?>> {
            val branches = ((schema["anyOf"] ?: schema["oneOf"]) as? List<*>)?.mapNotNull { it.asSchema() }
                ?: return emptyList()
            return branches.filterNot { isNullSchema(it) }.map { resolve(it) }
        }

        private fun effectiveObject(
            schema: Map<String, Any?>,
            seenRefs: Set<String> = emptySet(),
        ): Map<String, Any?> {
            val ref = schema[REF] as? String
            if (ref != null && ref in seenRefs) return schema
            val nextSeen = if (ref != null) seenRefs + ref else seenRefs
            val resolved = unwrapNullable(resolve(schema, seenRefs))
            val allOf = (resolved["allOf"] as? List<*>)?.mapNotNull { it.asSchema() } ?: return resolved
            val parts = allOf.map { effectiveObject(it, nextSeen) } + (resolved - "allOf")
            val mergedProps = LinkedHashMap<String, Any?>()
            parts.forEach { mergedProps.putAll(it[PROPERTIES].asSchemaMap()) }
            val merged = parts.fold(LinkedHashMap<String, Any?>()) { acc, part -> acc.apply { putAll(part) } }
            if (mergedProps.isNotEmpty()) merged[PROPERTIES] = mergedProps
            return merged
        }

        private fun isSensitiveSchema(schema: Map<String, Any?>): Boolean {
            if (schema[SENSITIVE] != null) return true
            val resolved = resolve(schema)
            if (resolved[SENSITIVE] != null) return true
            val unwrapped = unwrapNullable(resolved)
            if (unwrapped[SENSITIVE] != null) return true
            val allOf = (unwrapped["allOf"] as? List<*>)?.mapNotNull { it.asSchema() }.orEmpty()
            return allOf.any { isSensitiveSchema(it) }
        }

        private fun isObjectSchema(schema: Map<String, Any?>): Boolean {
            if (schema.isEmpty()) return false
            val types = typesOf(schema)
            return "object" in types || PROPERTIES in schema || ADDITIONAL_PROPERTIES in schema
        }

        private fun isNullSchema(schema: Map<String, Any?>): Boolean =
            schema["type"] == "null" && schema.size == 1

        private fun isDiscriminatorSchema(schema: Map<String, Any?>): Boolean =
            "const" in schema || (schema["enum"] as? List<*>)?.size == 1

        private fun typesOf(schema: Map<String, Any?>): Set<String> = when (val type = schema["type"]) {
            is String -> setOf(type)
            is List<*> -> type.filterIsInstance<String>().toSet()
            else -> emptySet()
        }

        private fun describeType(schema: Map<String, Any?>): String =
            schema["type"]?.toString() ?: if (schema.isEmpty()) "any value ({})" else schema.keys.joinToString()
    }

    @Suppress("UNCHECKED_CAST")
    private fun Any?.asSchema(): Map<String, Any?>? = this as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun Any?.asSchemaMap(): Map<String, Map<String, Any?>> =
        (this as? Map<String, Map<String, Any?>>).orEmpty()
}
