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

package me.ahoo.wow.manifest.tools.compat

import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.Additional
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.JsonType
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.Schema
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.Changes

/**
 * The notice an event carries the first time its revision rises past 1 (#10390): [BaselineGate] prints it in the
 * report and on the console without failing an otherwise additive change.
 */
internal const val EVENTS_QUERY_CONDITIONS_LOST =
    "In the events query, body fields lose filtering, sorting, grouping and metrics once an event is past revision 1"

/**
 * What raising [current] from revision 1 past 1 takes away from the aggregate's `events` query (#10390): every body
 * path that had events-query capabilities in [baselineAggregate] and loses them in [currentAggregate] because
 * [current] is now past revision 1, together with every other event in [currentAggregate] that shares those paths, and
 * the way out (a projection or a dataset).
 *
 * Written alongside `query/query`'s `EventsQuerySchemas` / `ManifestSchemaReader` / `QueryValueLookup` /
 * `QueryFieldProtection` / `QueryStorageAdapter.isElementScope` because `:manifest-tools` is a build-time tool that
 * cannot depend on `:query` (`06-modules.md`), and held to the real query compiler by `EventRevisionQueryParityTest`
 * in `:http`.
 */
internal fun Changes.eventsQueryLostText(
    baselineAggregate: AggregateManifest,
    currentAggregate: AggregateManifest,
    baseline: EventManifest,
    current: EventManifest,
): String {
    if (!shouldWarnEventsQuery(baselineAggregate, currentAggregate, baseline)) return ""
    val currentSchemas = Schemas(schemas.currentDefs)
    val currentNodes = currentAggregate.events.associate { it.name to EventBodyShape.of(it, currentSchemas) }
    val raisedNode = currentNodes.getValue(current.name)
    val raisedUnstable = raisedNode.unstableNames()
    val baselineSchemas = Schemas(schemas.baselineDefs)
    val baselineNodes = baselineAggregate.events.associate { it.name to EventBodyShape.of(it, baselineSchemas) }
    val baselineUpgraded = baselineAggregate.events
        .filter { it.revision > 1 }
        .map { baselineNodes.getValue(it.name).let { node -> node to node.unstableNames() } }
    val baselineQuery = BaselineEventsQuery(baselineNodes.values.toList(), baselineUpgraded)

    val lostPaths = currentNodes.values
        .flatMapTo(linkedSetOf()) { it.declaredPaths() }
        .filterTo(linkedSetOf()) { path ->
            if (currentNodes.values.any { it.removes(path) }) return@filterTo false
            val ancestors = baselineQuery.queryableAncestors(path) ?: return@filterTo false
            raisedNode.strips(path, raisedUnstable) || ancestors.any { raisedNode.strips(it, raisedUnstable) }
        }
    if (lostPaths.isEmpty()) return ""
    val lost = lostPaths.map { it.joinToString(".") }.sorted()
    val sharedByEvent = sharedEvents(current.name, currentNodes, lostPaths)
    return formatEventsQueryLost(lost, sharedByEvent)
}

/** Evaluates whether a body path had usable events-query capabilities in the baseline aggregate. */
private class BaselineEventsQuery(
    private val nodes: List<EventBodyShape>,
    private val upgraded: List<Pair<EventBodyShape, Set<List<String>>>>,
) {
    /**
     * Returns the single enclosing element-ancestor list of [path] when [path] was queryable in the baseline, or
     * `null` when it had no usable capability (not declared, suppressed, left open, stripped, disagreed on element
     * scopes, or purely `CONFIDENTIAL`).
     */
    fun queryableAncestors(path: List<String>): List<List<String>>? {
        if (!hasBindings(path)) return null
        val ancestors = singleElementAncestors(path) ?: return null
        if (ancestors.any { !isUsableScope(it) }) return null
        val confidential = nodes.any { it.isConfidential(path) }
        if (confidential && !(isElementScope(path) && hasUnprotectedLeaf(path))) return null
        return ancestors
    }

    private fun hasBindings(path: List<String>): Boolean =
        path.bodyNames().isNotEmpty() &&
            nodes.any { it.declares(path) } &&
            nodes.none { it.removes(path) } &&
            nodes.none { it.leavesOpen(path) } &&
            upgraded.none { (node, unstable) -> node.strips(path, unstable) }

    private fun singleElementAncestors(path: List<String>): List<List<String>>? {
        val scopes = linkedSetOf<List<List<String>>>()
        nodes.forEach { it.elementAncestorsOf(path, into = scopes) }
        return scopes.singleOrNull()
    }

    private fun isUsableScope(path: List<String>): Boolean = hasBindings(path) && isElementScope(path)

    private fun isElementScope(path: List<String>): Boolean {
        val targets = nodes.flatMap { it.nodesAt(path) }
        return targets.isNotEmpty() && targets.all { it.isElementScopeNode() }
    }

    private fun hasUnprotectedLeaf(path: List<String>): Boolean =
        nodes.flatMap { it.nodesAt(path) }.any { it.hasUnprotectedLeaf() }
}

private fun Changes.shouldWarnEventsQuery(
    baselineAggregate: AggregateManifest,
    currentAggregate: AggregateManifest,
    baseline: EventManifest,
): Boolean = compareSchemas &&
    baseline.revision == 1 &&
    baselineAggregate.hasEventsQuery() &&
    currentAggregate.hasEventsQuery()

private fun sharedEvents(
    raisedName: String,
    currentNodes: Map<String, EventBodyShape>,
    lostPaths: Set<List<String>>,
): List<Pair<String, List<String>>> = currentNodes.entries
    .filter { (name, _) -> name != raisedName }
    .sortedBy { (name, _) -> name }
    .mapNotNull { (name, otherNode) ->
        val own = otherNode.declaredPaths().toSet()
        val shared = lostPaths
            .filter { path -> path in own || otherNode.declares(path) }
            .map { it.joinToString(".") }
            .sorted()
        shared.takeIf { it.isNotEmpty() }?.let { name to it }
    }

private fun formatEventsQueryLost(
    lost: List<String>,
    sharedByEvent: List<Pair<String, List<String>>>,
): String {
    val fields = lost.joinToString(", ") { "body.$it" }
    val shared = sharedByEvent.takeIf { it.isNotEmpty() }?.let { entries ->
        "; also shared with " + entries.joinToString(", ") { (event, paths) ->
            "$event (${paths.joinToString(", ") { "body.$it" }})"
        }
    }.orEmpty()
    return ". $EVENTS_QUERY_CONDITIONS_LOST (the store compares stored bodies): $fields$shared. " +
        "Query these fields through a projection or a dataset instead"
}

private fun AggregateManifest.hasEventsQuery(): Boolean = queries.any { it.model == QueryRoutes.EVENTS }

private const val WILDCARD = "*"

/** Property names of [this] path, dropping map key wildcards as `EventsQuerySchemas.RevisionStableAdapter` does. */
private fun List<String>.bodyNames(): List<String> = filter { it != WILDCARD }

/**
 * Lightweight projection of an event body's JSON Schema matching `ManifestSchemaReader`, `QueryValueLookup`,
 * `QueryFieldProtection`, `QueryStorageAdapter.isElementScope`, and `EventsQuerySchemas.RevisionStableAdapter` in
 * `query/query`: tracks queryable properties, `writeOnly` removals, non-segment names, map values, array items,
 * union alternatives, free objects, open/recursive values, and `CONFIDENTIAL` sensitivity.
 */
private data class EventBodyShape(
    val isObject: Boolean = false,
    val closed: Boolean = false,
    val properties: Map<String, EventBodyShape> = emptyMap(),
    val unqueried: Set<String> = emptySet(),
    val removedNames: Set<String> = emptySet(),
    val additional: EventBodyShape? = null,
    val items: EventBodyShape? = null,
    val alternatives: List<EventBodyShape> = emptyList(),
    val isOpen: Boolean = false,
    val confidential: Boolean = false,
    val isNullOnly: Boolean = false,
) {
    val isFreeObject: Boolean
        get() = isObject && !closed && !isOpen &&
            properties.isEmpty() && unqueried.isEmpty() && additional == null && alternatives.isEmpty()

    /**
     * All queryable paths declared by this body, excluding the body root itself (which keeps `PRESENCE`), root-map
     * keys (`body.*`, always stripped by system events in `RevisionStableAdapter`), and paths strictly below a free
     * object or open/unknown value (which yield incomplete matches and zero capabilities at revision 1).
     */
    fun declaredPaths(): List<List<String>> {
        val result = linkedSetOf<List<String>>()
        collect(emptyList(), ignoreFree = true, into = result)
        return result.toList()
    }

    private fun collect(prefix: List<String>, ignoreFree: Boolean, into: MutableSet<List<String>>) {
        if (isOpen || (isFreeObject && !ignoreFree)) return
        alternatives.forEach { it.collect(prefix, ignoreFree = false, into = into) }
        items?.collect(prefix, ignoreFree = false, into = into)
        properties.forEach { (name, child) ->
            val next = prefix + name
            into += next
            child.collect(next, ignoreFree = false, into = into)
        }
        additional?.let { value ->
            val next = prefix + WILDCARD
            if (prefix.isNotEmpty()) into += next
            value.collect(next, ignoreFree = false, into = into)
        }
    }

    /**
     * Property-name paths collected by `EventsQuerySchemas.RevisionStableAdapter.collect`: named properties append
     * their name while arrays, maps (`additionalProperties`), and union alternatives keep the current name list.
     */
    fun unstableNames(): Set<List<String>> = buildSet {
        fun walk(node: EventBodyShape, names: List<String>) {
            add(names)
            node.properties.forEach { (name, child) -> walk(child, names + name) }
            node.items?.let { walk(it, names) }
            node.additional?.let { walk(it, names) }
            node.alternatives.forEach { walk(it, names) }
        }
        walk(this@EventBodyShape, emptyList())
    }

    /** Whether this event (past revision 1) strips [segments] via `RevisionStableAdapter` or `EventBodyDeclarations`. */
    fun strips(segments: List<String>, unstable: Set<List<String>>): Boolean =
        segments.bodyNames() in unstable || declares(segments)

    /** Whether this body declares [segments], matching `QueryValueLookup.lookup(ignoreFreeRoot = true)`. */
    fun declares(segments: List<String>, offset: Int = 0, ignoreFree: Boolean = true): Boolean {
        if (offset == segments.size || isOpen) return true
        if (transparentChildren().any { it.declares(segments, offset, ignoreFree = false) }) return true
        val child = childOf(segments[offset])
        return when {
            child != null -> child.declares(segments, offset + 1, ignoreFree = false)
            isFreeObject && !ignoreFree -> true
            else -> false
        }
    }

    /**
     * Whether `QueryValueLookup` produces an incomplete `UNKNOWN` match on this body for [segments] (descending past
     * an unknown/recursive node or a non-root free object), which leaves the path with zero capabilities at revision 1.
     */
    fun leavesOpen(segments: List<String>, offset: Int = 0, ignoreFree: Boolean = true): Boolean {
        if (offset == segments.size) return false
        if (isOpen) return true
        if (transparentChildren().any { it.leavesOpen(segments, offset, ignoreFree = false) }) return true
        val segment = segments[offset]
        if (segment != WILDCARD && segment in removedNames) return false
        val child = childOf(segment)
        return when {
            child != null -> child.leavesOpen(segments, offset + 1, ignoreFree = false)
            isFreeObject && !ignoreFree -> true
            else -> false
        }
    }

    /**
     * Collects all enclosing array-ancestor lists (`elementAncestors` in `QueryValueLookup`) for complete matches of
     * [segments] in this body.
     */
    fun elementAncestorsOf(
        segments: List<String>,
        offset: Int = 0,
        prefix: List<String> = emptyList(),
        ancestors: List<List<String>> = emptyList(),
        into: MutableSet<List<List<String>>>,
    ) {
        if (offset == segments.size) {
            into += ancestors
            return
        }
        if (isOpen) return
        alternatives.forEach { it.elementAncestorsOf(segments, offset, prefix, ancestors, into) }
        items?.elementAncestorsOf(segments, offset, prefix, ancestors + listOf(prefix), into)
        val segment = segments[offset]
        childOf(segment)?.elementAncestorsOf(segments, offset + 1, prefix + segment, ancestors, into)
    }

    /** Collects the schema nodes reached by complete matches of [segments] in this body. */
    fun nodesAt(
        segments: List<String>,
        offset: Int = 0,
        into: MutableList<EventBodyShape> = mutableListOf(),
    ): List<EventBodyShape> {
        if (offset == segments.size) {
            into += this
            return into
        }
        if (isOpen) return into
        transparentChildren().forEach { it.nodesAt(segments, offset, into) }
        childOf(segments[offset])?.nodesAt(segments, offset + 1, into)
        return into
    }

    /** Whether this value can serve as an element scope (every non-null branch is an array of objects). */
    fun isElementScopeNode(): Boolean {
        val branches = nonNullBranches()
        return branches.isNotEmpty() && branches.all { branch ->
            val elem = branch.items ?: return@all false
            !branch.isObject && !branch.isOpen && elem.nonNullBranches().let { it.isNotEmpty() && it.all(EventBodyShape::isObject) }
        }
    }

    private fun nonNullBranches(): List<EventBodyShape> =
        (if (alternatives.isNotEmpty()) alternatives else listOf(this)).filterNot { it.isNullOnly }

    /** Whether this value holds any non-confidential leaf (inverse of `QueryFieldSchema.purelyProtected`). */
    fun hasUnprotectedLeaf(): Boolean = when {
        confidential -> false
        isOpen -> true
        alternatives.isNotEmpty() -> alternatives.any { it.hasUnprotectedLeaf() }
        items != null -> items.hasUnprotectedLeaf()
        isObject -> properties.values.any { it.hasUnprotectedLeaf() } || additional?.hasUnprotectedLeaf() == true
        else -> !isNullOnly
    }

    /** Whether `QueryFieldProtection` marks [segments] `CONFIDENTIAL` (on itself, any ancestor, or any descendant). */
    fun isConfidential(segments: List<String>, offset: Int = 0): Boolean {
        if (confidential) return true
        if (offset == segments.size) return hasConfidentialDescendant()
        if (transparentChildren().any { it.isConfidential(segments, offset) }) return true
        return childOf(segments[offset])?.isConfidential(segments, offset + 1) == true
    }

    private fun hasConfidentialDescendant(): Boolean = confidential ||
        properties.values.any { it.hasConfidentialDescendant() } ||
        additional?.hasConfidentialDescendant() == true ||
        transparentChildren().any { it.hasConfidentialDescendant() }

    private fun transparentChildren(): List<EventBodyShape> = alternatives + listOfNotNull(items)

    private fun childOf(segment: String): EventBodyShape? = when {
        segment == WILDCARD -> additional
        segment in removedNames -> null
        else -> properties[segment] ?: additional
    }

    /** Whether this body suppresses [segments] via a `writeOnly` property along the path. */
    fun removes(segments: List<String>, offset: Int = 0): Boolean {
        if (offset == segments.size) return false
        if (transparentChildren().any { it.removes(segments, offset) }) return true
        val segment = segments[offset]
        if (segment != WILDCARD && segment in removedNames) return true
        return childOf(segment)?.removes(segments, offset + 1) == true
    }

    private fun merge(other: EventBodyShape): EventBodyShape {
        val mergedProps = LinkedHashMap(properties)
        other.properties.forEach { (name, shape) ->
            mergedProps[name] = mergedProps[name]?.merge(shape) ?: shape
        }
        return EventBodyShape(
            isObject = isObject || other.isObject,
            closed = closed || other.closed,
            properties = mergedProps,
            unqueried = unqueried + other.unqueried,
            removedNames = removedNames + other.removedNames,
            additional = mergeOptional(additional, other.additional),
            items = mergeOptional(items, other.items),
            alternatives = alternatives + other.alternatives,
            isOpen = isOpen || other.isOpen,
            confidential = confidential || other.confidential,
            isNullOnly = isNullOnly && other.isNullOnly,
        )
    }

    companion object {
        private val LEAF = EventBodyShape()
        private val NULL_LEAF = EventBodyShape(isNullOnly = true)
        private val OPEN = EventBodyShape(isOpen = true)
        private val UNDESCRIBED = EventBodyShape(isObject = true)

        private fun mergeOptional(left: EventBodyShape?, right: EventBodyShape?): EventBodyShape? = when {
            left != null && right != null -> left.merge(right)
            else -> left ?: right
        }

        fun of(event: EventManifest, schemas: Schemas): EventBodyShape {
            val root = schemas.at(event.schema) ?: return UNDESCRIBED
            // Seed with the event's own definition key so a self-referencing event body stops at the same depth as
            // ManifestSchemaReader (which resolves the body through {"$ref": event.schema}).
            return parse(root, schemas, setOf(Manifest.schemaKey(event.schema)))
        }

        private fun parse(schema: Schema, schemas: Schemas, resolving: Set<String>): EventBodyShape {
            val parts = buildList {
                ownStructure(schema, schemas, resolving)?.let(::add)
                parseRef(schema, schemas, resolving)?.let(::add)
                schema.parts.forEach { part -> add(parse(part, schemas, resolving)) }
                listOf(schema.anyOf, schema.oneOf).forEach { branches ->
                    parseAlternatives(branches, schemas, resolving)?.let(::add)
                }
            }
            val combined = parts.reduceOrNull { left, right -> left.merge(right) } ?: OPEN
            val isConfidential = schema.wow.sensitive?.level?.equals("confidential", ignoreCase = true) == true
            return if (isConfidential) combined.copy(confidential = true) else combined
        }

        private fun parseRef(schema: Schema, schemas: Schemas, resolving: Set<String>): EventBodyShape? {
            val key = schema.refKey ?: return null
            if (key in resolving) return OPEN
            return schemas[key]?.let { parse(it, schemas, resolving + key) }
        }

        private fun parseAlternatives(
            branches: List<Schema>,
            schemas: Schemas,
            resolving: Set<String>,
        ): EventBodyShape? {
            if (branches.isEmpty()) return null
            val nonNull = branches.filterNot { it.isNullAlternative }
            return when (nonNull.size) {
                0 -> NULL_LEAF
                1 -> parse(nonNull.single(), schemas, resolving)
                else -> EventBodyShape(alternatives = nonNull.map { parse(it, schemas, resolving) })
            }
        }

        private fun ownStructure(schema: Schema, schemas: Schemas, resolving: Set<String>): EventBodyShape? {
            val structures = schema.structures
            val objectPart = if (JsonType.OBJECT in structures) parseObject(schema, schemas, resolving) else null
            val arrayPart = if (JsonType.ARRAY in structures) parseArray(schema, schemas, resolving) else null
            return when {
                objectPart != null && arrayPart != null -> EventBodyShape(alternatives = listOf(objectPart, arrayPart))
                objectPart != null -> objectPart
                arrayPart != null -> arrayPart
                schema.isNullAlternative -> NULL_LEAF
                schema.hasType || schema.values != null -> LEAF
                else -> null
            }
        }

        private fun parseObject(schema: Schema, schemas: Schemas, resolving: Set<String>): EventBodyShape {
            val props = linkedMapOf<String, EventBodyShape>()
            val unqueried = linkedSetOf<String>()
            val removed = linkedSetOf<String>()
            schema.properties.forEach { (name, property) ->
                when {
                    SensitiveSchemas.writeOnly(property) -> {
                        unqueried += name
                        removed += name
                    }

                    !QueryField.isSegment(name) -> unqueried += name
                    else -> props[name] = parse(property, schemas, resolving)
                }
            }
            val additional = when (val extra = schema.additional) {
                is Additional.Of -> parse(extra.schema, schemas, resolving)
                Additional.Open -> OPEN
                Additional.Closed, Additional.Unsaid -> null
            }
            return EventBodyShape(
                isObject = true,
                closed = schema.closes,
                properties = props,
                unqueried = unqueried,
                removedNames = removed,
                additional = additional,
            )
        }

        private fun parseArray(schema: Schema, schemas: Schemas, resolving: Set<String>): EventBodyShape {
            val positions = schema.prefixItems.map { parse(it, schemas, resolving) } +
                listOfNotNull(schema.items?.let { parse(it, schemas, resolving) })
            val items = when (positions.size) {
                0 -> OPEN
                1 -> positions.single()
                else -> EventBodyShape(alternatives = positions)
            }
            return EventBodyShape(items = items)
        }
    }
}
