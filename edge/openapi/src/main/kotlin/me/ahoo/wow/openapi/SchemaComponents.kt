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

package me.ahoo.wow.openapi

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.Schema
import me.ahoo.wow.manifest.SchemaWalk
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.SensitiveSchemas

/**
 * The Manifest's JSON Schemas (`$defs`) as the document's `components.schemas`: OpenAPI 3.1's schemas
 * are JSON Schema 2020-12, so each is the Manifest's own, with its references (`#/$defs/<key>`) pointing to the
 * component instead (`#/components/schemas/<name>`).
 *
 * A component's name is its neutral key in `$defs` (such as `shop.cart.AddItem` or `shop.cart`), with nullable type
 * argument markers (`?`) written `_Nullable` (so `a.Box(java.lang.String)` and `a.Box(java.lang.String?)` become
 * `a.Box_java.lang.String_` and `a.Box_java.lang.String_Nullable_` instead of differing by one underscore, #8911) and
 * every other character OpenAPI does not allow in a name (`[A-Za-z0-9._-]`) written `_`. Should two keys come out the
 * same, or as a [reserved] name (the framework's own, [WowSchemas]), the later key in order gets the first free `_<n>`
 * suffix.
 *
 * A type a caller sends ([inputRoots], at any depth) that holds a read-only property, a computed one the service
 * writes and never reads, has a second component, its input, named `<name>Input` once every key has its name, the
 * first free `_<n>` suffix on a clash, in key order. The input is the type's schema with each read-only property left
 * out of `required`, its schema and `readOnly` kept, and every reference to a type that has an input pointing to that
 * input: a request may leave the property out, or hand back a value read from the service, which holds it. A request's
 * schema refers to the inputs ([input], [inlineInput]); a response, an event and a state to the types themselves.
 *
 * A type returned under a snapshot query's `state` ([projectionRoots], at any depth) that carries a constraint a
 * partial projection can drop (`required`, `minProperties`, `dependentRequired`, `minItems`, `uniqueItems`, or `oneOf`)
 * has a projection component, named `<name>Projection` (first free `_<n>` on a clash), which removes those
 * presence/cardinality constraints and relaxes `oneOf` to `anyOf` while preserving every declared property's type and
 * validation rules. Snapshot queries refer to [projection], while state reads and traces keep the full type ([ref]).
 * Read-only is resolved through `$ref`, `allOf`, and nullable `anyOf`/`oneOf` (matching [SchemaProperties]): a name an
 * object requires without declaring it in its own `properties` (or its own `$ref`/`allOf` parts — an `allOf` sibling
 * that is only `{"required": ["a"]}`, which only a hand-written schema has) stays required, whatever a sibling member
 * says of it.
 */
internal class SchemaComponents(
    private val defs: Map<String, Any?>,
    reserved: Set<String>,
    inputRoots: Set<String> = emptySet(),
    projectionRoots: Set<String> = emptySet(),
) {
    private enum class Mode { FULL, INPUT, PROJECTION }

    private val typed = Schemas(defs)
    private val taken = reserved.toMutableSet()

    /** The component name of each key of `$defs`. */
    val names: Map<String, String> = LinkedHashMap<String, String>().also { names ->
        defs.keys.sorted().forEach { key -> names[key] = free(sanitize(key)) }
    }

    /** The input component's name of each key whose input differs from it, in key order. */
    val inputs: Map<String, String> = LinkedHashMap<String, String>().also { inputs ->
        val holding = holdingReadOnly()
        reached(inputRoots).filter { it in holding }.sorted().forEach { key ->
            inputs[key] = free("${names.getValue(key)}Input")
        }
    }

    /** The projection component's name of each key whose partial projection differs from it, in key order. */
    val projections: Map<String, String> = LinkedHashMap<String, String>().also { projections ->
        val constrained = holdingProjectionConstraints()
        reached(projectionRoots).filter { it in constrained }.sorted().forEach { key ->
            projections[key] = free("${names.getValue(key)}Projection")
        }
    }

    /** The schemas, by component name, their references rewritten; each variant right after its type. */
    val schemas: Map<String, Any?> = LinkedHashMap<String, Any?>().also { schemas ->
        defs.keys.sorted().forEach { key ->
            schemas[names.getValue(key)] = rewrite(defs[key], Mode.FULL)
            inputs[key]?.let { schemas[it] = rewrite(defs[key], Mode.INPUT) }
            projections[key]?.let { schemas[it] = rewrite(defs[key], Mode.PROJECTION) }
        }
    }

    /** The reference to the component of the Manifest's schema reference [ref] (`#/$defs/<key>`). */
    fun ref(ref: String): Map<String, Any?> = Json.schemaRef(nameOf(Manifest.schemaKey(ref)))

    /** The reference a request makes to the Manifest's schema reference [ref]: its input's, when it has one. */
    fun input(ref: String): Map<String, Any?> = Json.schemaRef(inputNameOf(Manifest.schemaKey(ref)))

    /** The reference a snapshot query makes to [ref]: its projection component when it has one, else the type. */
    fun projection(ref: String): Map<String, Any?> = Json.schemaRef(projectionNameOf(Manifest.schemaKey(ref)))

    /** An inline schema of the Manifest (a route's body or answer), its references pointing to their components. */
    @Suppress("UNCHECKED_CAST")
    fun inline(schema: Map<String, Any?>): Map<String, Any?> = rewrite(schema, Mode.FULL) as Map<String, Any?>

    /** An inline schema a request carries (a route's body or parameter), as an input ([inputs]). */
    @Suppress("UNCHECKED_CAST")
    fun inlineInput(schema: Map<String, Any?>): Map<String, Any?> = rewrite(schema, Mode.INPUT) as Map<String, Any?>

    /** [base], or the first of `<base>_2`, `<base>_3`, … no component has taken yet. */
    private fun free(base: String): String {
        var name = base
        var suffix = 1
        while (name in taken) {
            name = "${base}_${++suffix}"
        }
        taken += name
        return name
    }

    /** The name of the component of the key [key]: an unresolved one is named as it would be. */
    private fun nameOf(key: String): String = names[key] ?: sanitize(key)

    private fun inputNameOf(key: String): String = inputs[key] ?: nameOf(key)

    private fun projectionNameOf(key: String): String = projections[key] ?: nameOf(key)

    private fun componentOf(key: String, mode: Mode): String = when (mode) {
        Mode.FULL -> nameOf(key)
        Mode.INPUT -> inputNameOf(key)
        Mode.PROJECTION -> projectionNameOf(key)
    }

    /**
     * [node] with every `$ref` into `$defs` in a schema position pointing to its component; in [Mode.INPUT], omitting
     * read-only properties from `required`; in [Mode.PROJECTION], dropping presence/cardinality constraints a partial
     * projection can remove while keeping all property type schemas. Value-holding keywords are kept verbatim, while
     * named subschema maps (`properties`, `$defs`, ...) rewrite each member schema (#7798).
     */
    private fun rewrite(node: Any?, mode: Mode): Any? = when (node) {
        is Map<*, *> -> rewriteObject(node, mode)
        is List<*> -> node.map { rewrite(it, mode) }
        else -> node
    }

    private fun rewriteObject(node: Map<*, *>, mode: Mode): Map<String, Any?> =
        LinkedHashMap<String, Any?>().also { rewritten ->
            node.forEach { (key, value) -> rewriteEntry(node, rewritten, key.toString(), value, mode) }
        }

    private fun rewriteEntry(
        node: Map<*, *>,
        rewritten: LinkedHashMap<String, Any?>,
        name: String,
        value: Any?,
        mode: Mode,
    ) {
        when {
            name == Json.REF && value is String && Manifest.isSchemaRef(value) ->
                rewritten[name] = Json.schemaRef(componentOf(Manifest.schemaKey(value), mode)).getValue(Json.REF)

            // An object that requires nothing has no `required`, as every schema Wow writes.
            mode == Mode.INPUT && name == REQUIRED && value is List<*> ->
                value.filterNot { readOnly(node, it) }.takeIf { it.isNotEmpty() }?.let { rewritten[name] = it }

            mode == Mode.PROJECTION && rewriteProjectionEntry(node, rewritten, name, value) -> Unit
            SensitiveSchemas.holdsValues(name) -> rewritten[name] = value
            name in SensitiveSchemas.NAMED && value is Map<*, *> -> rewritten[name] = rewriteNamed(value, mode)
            else -> rewritten[name] = rewrite(value, mode)
        }
    }

    /**
     * Handles projection-only omissions and `oneOf` -> `anyOf` relaxation; when both `oneOf` and `anyOf` constrain the
     * same schema node, the relaxed `oneOf` is conjoined via `allOf` so both groups still apply simultaneously.
     */
    private fun rewriteProjectionEntry(
        node: Map<*, *>,
        rewritten: LinkedHashMap<String, Any?>,
        name: String,
        value: Any?,
    ): Boolean = when {
        name in PROJECTION_DROPPED -> true
        name == ONE_OF && value is List<*> -> {
            val branches = value.map { rewrite(it, Mode.PROJECTION) }
            if (ANY_OF in node) {
                @Suppress("UNCHECKED_CAST")
                val existing = rewritten[ALL_OF] as? List<Any?> ?: emptyList()
                rewritten[ALL_OF] = existing + listOf(mapOf(ANY_OF to branches))
            } else {
                rewritten[ANY_OF] = branches
            }
            true
        }
        name == ALL_OF && value is List<*> && ONE_OF in node && ANY_OF in node -> {
            @Suppress("UNCHECKED_CAST")
            val existing = rewritten[ALL_OF] as? List<Any?> ?: emptyList()
            rewritten[ALL_OF] = existing + value.map { rewrite(it, Mode.PROJECTION) }
            true
        }
        else -> false
    }

    private fun rewriteNamed(entries: Map<*, *>, mode: Mode): Map<String, Any?> =
        LinkedHashMap<String, Any?>().also { named ->
            entries.forEach { (member, schema) -> named[member.toString()] = rewrite(schema, mode) }
        }

    /** The keys [roots] are, or that their schemas refer to, transitively, among those of `$defs`. */
    private fun reached(roots: Set<String>): Set<String> {
        val reached = mutableSetOf<String>()
        val pending = ArrayDeque(roots)
        while (pending.isNotEmpty()) {
            val key = pending.removeFirst()
            if (key in defs && reached.add(key)) pending += references(defs[key])
        }
        return reached
    }

    /** The keys whose schema holds a read-only property, in itself or through the keys it refers to. */
    private fun holdingReadOnly(): Set<String> = closure(::readOnlyWithin)

    /** The keys whose schema holds a projection-incompatible constraint, directly or transitively. */
    private fun holdingProjectionConstraints(): Set<String> = closure(::projectionConstrainedWithin)

    /** Transitive closure of `$defs` keys whose own schema matches [direct] or references a matching key. */
    private fun closure(direct: (Any?) -> Boolean): Set<String> {
        val matched = defs.keys.filterTo(mutableSetOf()) { direct(defs[it]) }
        do {
            val grown = defs.keys.filter { it !in matched && references(defs[it]).any(matched::contains) }
            matched += grown
        } while (grown.isNotEmpty())
        return matched
    }

    /** Whether the property [name] of the object schema [node] is read-only, resolving `$ref` and `allOf`. */
    private fun readOnly(node: Map<*, *>, name: Any?): Boolean {
        val propertyName = name as? String ?: return false
        return typed.of(node).layers().any { layer ->
            layer.properties[propertyName]?.let(::isReadOnlyProperty) == true
        }
    }

    /** Whether a property schema is read-only directly or through `$ref`, `allOf`, or nullable `anyOf`/`oneOf`. */
    private fun isReadOnlyProperty(property: Schema): Boolean =
        property.layers().any { it.words.readOnly }

    /** Whether a schema holds a read-only property in any subschema, resolving property `$ref` and `allOf` (#7798). */
    private fun readOnlyWithin(node: Any?): Boolean = SchemaWalk.anySchema(node) { schema ->
        typed.of(schema).properties.values.any(::isReadOnlyProperty)
    }

    /** Whether a schema contains any keyword dropped or relaxed for partial snapshot projections. */
    private fun projectionConstrainedWithin(node: Any?): Boolean = SchemaWalk.anySchema(node) { schema ->
        schema.keys.any { it in PROJECTION_DROPPED || it == ONE_OF }
    }

    companion object {
        private val NOT_ALLOWED = Regex("[^A-Za-z0-9._-]")
        private const val NULLABLE_SUFFIX = "_Nullable"
        private const val REQUIRED = "required"
        private const val ONE_OF = "oneOf"
        private const val ANY_OF = "anyOf"
        private const val ALL_OF = "allOf"
        private val PROJECTION_DROPPED = setOf(
            REQUIRED,
            "minProperties",
            "dependentRequired",
            "minItems",
            "uniqueItems",
        )

        private fun sanitize(key: String): String = key.replace("?", NULLABLE_SUFFIX).replace(NOT_ALLOWED, "_")

        /**
         * The keys a caller of [manifest] sends: its domain commands' bodies, the lifecycle bodies it holds, its
         * service routes' requests and parameters.
         */
        fun inputRoots(manifest: Manifest): Set<String> = manifest.contexts.flatMapTo(mutableSetOf()) { context ->
            context.aggregates.flatMap { aggregate ->
                aggregate.commands
                    .map { Manifest.schemaKey(it.schema) }
                    .filter { key -> key !in WowSchemas.SYSTEM_COMMANDS || key in WowSchemas.LIFECYCLE }
            } + context.routes.flatMap { route ->
                references(route.request) + route.parameters.flatMap { references(it.schema) }
            }
        }

        /** The state schema keys of aggregates that expose a snapshot query model (which supports partial projection). */
        fun projectionRoots(manifest: Manifest): Set<String> = manifest.contexts.flatMapTo(mutableSetOf()) { context ->
            context.aggregates
                .filter { aggregate -> aggregate.queries.any { it.model == QueryRoutes.SNAPSHOT } }
                .map { Manifest.schemaKey(it.state.schema) }
        }

        /** The keys a schema refers to directly in subschema positions (#7798). */
        private fun references(node: Any?): Set<String> = SchemaWalk.refKeys(node)
    }
}
