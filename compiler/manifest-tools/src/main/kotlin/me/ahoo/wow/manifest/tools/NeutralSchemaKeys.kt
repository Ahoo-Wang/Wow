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

import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaWalk
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.spi.SystemCommandGroups

/**
 * Rewrites the JVM-binary-name keys produced by [SchemaIntrospector] into neutral, stable model keys,
 * keeping the JVM binary class name solely inside each definition's `x-wow-class` keyword:
 *
 * - An aggregate's state is keyed by its aggregate type: `<context>.<aggregate>`.
 * - A domain or mounted command is keyed by its model name: `<context>.<aggregate>.<Command>`, or hoisted to
 *   `<context>.<Command>` when 2+ aggregates in the same context share the same class with matching model name and
 *   effective description.
 * - A domain event is keyed by its model name: `<context>.<aggregate>.<Event>`, or hoisted to `<context>.<Event>`
 *   under the same rule when shared across 2+ aggregates in the same context.
 * - A system command is keyed by its system name (`wow.<group>.<Command>`), collapsing any binary-name reference to
 *   the same system command class onto that key.
 * - Any other type (nested/value objects, enums, polymorphic bases and subtypes, service route payloads, unresolved
 *   peer command/event references, and types referenced by `schemaOverrides`) is keyed by `<owner>.<name>`, where
 *   `<owner>` is the longest common dot-prefix of the scopes that reach it (`<context>.<aggregate>`, `<context>`, or
 *   `wow.<group>` for a type reached only from system commands) and `<name>` is the class's `@Name` if present, else
 *   its simple name (`Outer$Inner` -> `Inner`). Collisions within one owner qualify by the unique reaching root (or
 *   enclosing simple name for nested classes) before falling back to a numeric `_2`, `_3`, ... suffix.
 * - Types reachable from own-context public roots (aggregate states, commands, events, system commands, and service
 *   routes) are keyed before types reachable only from unresolved subscription, schedule, or `transformsTo` references,
 *   so a peer type that is pruned during manifest assembly can never displace or disambiguate an own-context key.
 * - A parameterized type `raw(arg1,arg2?)` neutralizes both its raw class and each type argument recursively, keeping
 *   the `(arg1,arg2?)` form that OpenAPI and `wow-generator` read.
 *
 * Pre-existing definitions already present in the input fragment's `$defs` keep their keys untouched.
 */
internal object NeutralSchemaKeys {
    private const val REF = "\$ref"
    private val SYSTEM_BY_CLASS: Map<String, String> = SystemCommandGroups.ALL.namesByClass

    /** Rewritten [manifest] (contexts + `$defs`) and [keyMap] (`oldBinaryKey -> neutralKey`) for diagnostics/parity. */
    data class Rewritten(
        val manifest: Manifest,
        val keyMap: Map<String, String>,
    )

    private data class ModelRootEntry(
        val aggregateId: String,
        val entryId: String,
        val name: String,
        val oldKey: String,
        val description: String?,
        val isEvent: Boolean,
    )

    private data class Reachability(
        val owners: Map<String, Set<String>>,
        val specifics: Map<String, Set<String>>,
    )

    private class RewriteState(
        val preExisting: Set<String>,
        val allDefs: Map<String, Any?>,
        val used: MutableSet<String> = LinkedHashSet(preExisting),
        val canonical: MutableMap<String, String> = LinkedHashMap(),
        val targetDefs: MutableMap<String, Any?> = LinkedHashMap(),
        val stateKeys: MutableMap<String, String> = LinkedHashMap(),
        val commandKeys: MutableMap<String, String> = LinkedHashMap(),
        val eventKeys: MutableMap<String, String> = LinkedHashMap(),
    )

    fun rewrite(
        fragment: Manifest,
        generatedDefs: Map<String, Map<String, Any?>>,
        loadOrNull: (String) -> Class<*>?,
    ): Rewritten {
        val collapsed = collapseSystemAliases(generatedDefs)
        val state = RewriteState(fragment.defs.keys, fragment.defs + collapsed)
        assignPreExistingAndSystem(fragment, collapsed, state)
        assignModelRoots(fragment, state)
        assignRemainingKeys(fragment, state, loadOrNull)
        val rewrittenDefs = state.targetDefs.mapValues { (_, schema) -> rewriteNode(schema, state.canonical) }
            .toSortedMap()
        val rewrittenContexts = rewriteContexts(fragment, state)
        return Rewritten(
            manifest = fragment.copyWith(contexts = rewrittenContexts, defs = rewrittenDefs),
            keyMap = state.canonical,
        )
    }

    private fun assignPreExistingAndSystem(
        fragment: Manifest,
        collapsed: Map<String, Map<String, Any?>>,
        state: RewriteState,
    ) {
        fragment.defs.forEach { (key, schema) ->
            state.canonical[key] = key
            state.targetDefs[key] = schema
        }
        collapsed.keys.filter { it.startsWith(CommandRoutes.SYSTEM_SEGMENT_PREFIX) }.sorted().forEach { sysKey ->
            state.used += sysKey
            state.canonical[sysKey] = sysKey
            state.targetDefs[sysKey] = collapsed.getValue(sysKey)
        }
        collapsed.keys.filter { it in SYSTEM_BY_CLASS && it !in state.preExisting }.sorted().forEach { binaryKey ->
            val sysKey = SYSTEM_BY_CLASS.getValue(binaryKey)
            state.canonical[binaryKey] = sysKey
            if (state.used.add(sysKey)) {
                state.targetDefs[sysKey] = collapsed.getValue(binaryKey)
            }
        }
    }

    private fun assignModelRoots(fragment: Manifest, state: RewriteState) {
        val contexts = fragment.contexts.sortedBy { it.name }
        contexts.forEach { context ->
            context.aggregates.sortedBy { it.name }.forEach { aggregate ->
                val aggregateId = "${context.name}.${aggregate.name}"
                val stateOld = Manifest.schemaKey(aggregate.state.schema)
                state.stateKeys[aggregateId] = assignModelRoot(stateOld, aggregateId, state)
            }
        }
        contexts.forEach { context ->
            assignContextCommandAndEventRoots(context, state)
        }
    }

    private fun assignContextCommandAndEventRoots(context: ContextManifest, state: RewriteState) {
        val entries = buildList {
            context.aggregates.sortedBy { it.name }.forEach { aggregate ->
                val aggregateId = "${context.name}.${aggregate.name}"
                aggregate.commands.filterNot { it.system }.sortedBy { it.name }.forEach { command ->
                    add(
                        ModelRootEntry(
                            aggregateId = aggregateId,
                            entryId = "$aggregateId.${command.name}",
                            name = command.name,
                            oldKey = Manifest.schemaKey(command.schema),
                            description = command.description,
                            isEvent = false,
                        ),
                    )
                }
                aggregate.events.sortedBy { it.name }.forEach { event ->
                    add(
                        ModelRootEntry(
                            aggregateId = aggregateId,
                            entryId = "$aggregateId.${event.name}",
                            name = event.name,
                            oldKey = Manifest.schemaKey(event.schema),
                            description = event.description,
                            isEvent = true,
                        ),
                    )
                }
            }
        }
        val hoisted = hoistSharedEntries(context.name, entries, state)
        entries.filterNot { it.oldKey in hoisted }.forEach { entry ->
            val assigned = assignModelRoot(
                oldKey = entry.oldKey,
                candidate = entry.entryId,
                state = state,
                description = entry.description,
                shareSameOldKey = entry.oldKey.takeIf { entry.isEvent },
            )
            recordEntryKey(entry, assigned, state)
        }
    }

    private fun hoistSharedEntries(
        contextName: String,
        entries: List<ModelRootEntry>,
        state: RewriteState,
    ): Set<String> {
        val sharedGroups = entries
            .filter { it.oldKey !in state.preExisting && it.oldKey !in SYSTEM_BY_CLASS }
            .groupBy { it.oldKey }
            .filterValues { group -> canHoist(group, state.allDefs[group.first().oldKey]) }
        val hoisted = HashSet<String>(sharedGroups.size)
        sharedGroups.entries
            .sortedWith(
                compareBy(
                    { it.value.first().name },
                    { it.value.first().aggregateId },
                    { it.key },
                ),
            )
            .forEach { (oldKey, group) ->
                val representative = group.first()
                val assigned = assignModelRoot(
                    oldKey = oldKey,
                    candidate = "$contextName.${representative.name}",
                    state = state,
                    description = representative.description,
                )
                group.forEach { entry -> recordEntryKey(entry, assigned, state) }
                hoisted += oldKey
            }
        return hoisted
    }

    private fun canHoist(group: List<ModelRootEntry>, raw: Any?): Boolean {
        if (group.mapTo(HashSet()) { it.aggregateId }.size < 2) return false
        if (group.mapTo(HashSet()) { it.name }.size != 1) return false
        val descriptions = if (raw is Map<*, *>) {
            group.mapTo(HashSet()) { describedSchema(raw, it.description) }
        } else {
            group.mapTo(HashSet()) { it.description }
        }
        return descriptions.size == 1
    }

    private fun recordEntryKey(entry: ModelRootEntry, assigned: String, state: RewriteState) {
        if (entry.isEvent) {
            state.eventKeys[entry.entryId] = assigned
        } else {
            state.commandKeys[entry.entryId] = assigned
        }
    }

    private fun assignRemainingKeys(
        fragment: Manifest,
        state: RewriteState,
        loadOrNull: (String) -> Class<*>?,
    ) {
        val primary = collectReachability(fragment, state, ::markPrimaryReachability)
        val reference = collectReachability(fragment, state, ::markReferenceReachability)
        val fallbackOwner = fragment.contexts.singleOrNull()?.name ?: "wow"
        val primaryRemaining = state.allDefs.keys.filter { it !in state.canonical && it in primary.owners }
        assignTierKeys(primaryRemaining, primary, fallbackOwner, state, loadOrNull)
        val secondaryRemaining = state.allDefs.keys.filter { it !in state.canonical }
        assignTierKeys(secondaryRemaining, reference, fallbackOwner, state, loadOrNull)
    }

    private fun assignTierKeys(
        keys: List<String>,
        reachability: Reachability,
        fallbackOwner: String,
        state: RewriteState,
        loadOrNull: (String) -> Class<*>?,
    ) {
        val plain = keys.filter { '(' !in it }.sorted()
        val parameterized = keys.filter { '(' in it }.sortedWith(
            compareBy({ it.count { ch -> ch == '(' } }, { it }),
        )

        val proposed = plain.associateWith { oldKey ->
            val owner = ownerPrefix(reachability.owners[oldKey].orEmpty(), fallbackOwner)
            "$owner.${localName(oldKey, loadOrNull)}"
        }
        val counts = proposed.values.groupingBy { it }.eachCount()
        plain.forEach { oldKey ->
            val base = proposed.getValue(oldKey)
            val candidate = if (counts.getValue(base) == 1 && base !in state.used) {
                base
            } else {
                disambiguatedCandidate(oldKey, base, reachability.specifics[oldKey].orEmpty(), loadOrNull)
            }
            val assigned = free(candidate, state.used)
            state.canonical[oldKey] = assigned
            state.targetDefs[assigned] = state.allDefs[oldKey]
        }

        parameterized.forEach { oldKey ->
            val candidate = neutralizeParameterized(
                oldKey,
                reachability.owners[oldKey].orEmpty(),
                fallbackOwner,
                state.canonical,
                loadOrNull,
            )
            val assigned = free(candidate, state.used)
            state.canonical[oldKey] = assigned
            state.targetDefs[assigned] = state.allDefs[oldKey]
        }
    }

    private fun rewriteContexts(fragment: Manifest, state: RewriteState) = fragment.contexts.map { context ->
        context.copyWith(
            aggregates = context.aggregates.map { aggregate -> rewriteAggregate(context.name, aggregate, state) },
            commands = context.commands.map { command ->
                command.copyWith(transformsTo = rewriteRefs(command.transformsTo, state.canonical))
            },
            subscriptions = context.subscriptions.map { subscription -> rewriteSubscription(subscription, state) },
            routes = context.routes.map { route -> rewriteRoute(route, state) },
        )
    }

    private fun rewriteAggregate(
        contextName: String,
        aggregate: AggregateManifest,
        state: RewriteState,
    ): AggregateManifest {
        val aggregateId = "$contextName.${aggregate.name}"
        return aggregate.copyWith(
            state = aggregate.state.copyWith(schema = Manifest.schemaRef(state.stateKeys.getValue(aggregateId))),
            commands = aggregate.commands.map { command ->
                val schema = if (command.system) {
                    command.schema
                } else {
                    Manifest.schemaRef(state.commandKeys.getValue("$aggregateId.${command.name}"))
                }
                command.copyWith(schema = schema, transformsTo = rewriteRefs(command.transformsTo, state.canonical))
            },
            events = aggregate.events.map { event ->
                event.copyWith(schema = Manifest.schemaRef(state.eventKeys.getValue("$aggregateId.${event.name}")))
            },
            schedules = rewriteRefs(aggregate.schedules, state.canonical),
        )
    }

    private fun rewriteSubscription(
        subscription: SubscriptionManifest,
        state: RewriteState,
    ) = subscription.copyWith(
        source = subscription.source.copyWith(
            eventSchemas = rewriteRefs(subscription.source.eventSchemas, state.canonical).orEmpty(),
        ),
        derives = rewriteRefs(subscription.derives, state.canonical),
        calls = rewriteRefs(subscription.calls, state.canonical),
        rejected = rewriteRefs(subscription.rejected, state.canonical),
        committed = rewriteRefs(subscription.committed, state.canonical),
        schedules = rewriteRefs(subscription.schedules, state.canonical),
    )

    private fun rewriteRoute(route: ServiceRouteManifest, state: RewriteState) = route.copyWith(
        parameters = route.parameters.map { parameter ->
            @Suppress("UNCHECKED_CAST")
            parameter.copyWith(schema = rewriteNode(parameter.schema, state.canonical) as Map<String, Any?>)
        },
        request = route.request?.let {
            @Suppress("UNCHECKED_CAST")
            rewriteNode(it, state.canonical) as Map<String, Any?>
        },
        response = route.response?.let {
            @Suppress("UNCHECKED_CAST")
            rewriteNode(it, state.canonical) as Map<String, Any?>
        },
    )

    /**
     * When a system command class was referenced both by its system name (`wow.lifecycle.TransferOwner`) and by its
     * binary class name (`me.ahoo.wow.api.lifecycle.TransferOwner`), victools emits the definition under the binary
     * name and leaves `wow.lifecycle.TransferOwner` as `{"$ref": "#/$defs/<binary>"}`. Unwrap that alias so the
     * system key holds the schema directly.
     */
    private fun collapseSystemAliases(
        generatedDefs: Map<String, Map<String, Any?>>,
    ): Map<String, Map<String, Any?>> {
        val result = LinkedHashMap(generatedDefs)
        generatedDefs.forEach { (key, schema) ->
            if (!key.startsWith(CommandRoutes.SYSTEM_SEGMENT_PREFIX) || schema.size != 1) return@forEach
            val ref = schema[REF] as? String ?: return@forEach
            if (!Manifest.isSchemaRef(ref)) return@forEach
            val targetKey = Manifest.schemaKey(ref)
            if (SYSTEM_BY_CLASS[targetKey] == key) {
                generatedDefs[targetKey]?.let { result[key] = it }
            }
        }
        return result
    }

    private fun assignModelRoot(
        oldKey: String,
        candidate: String,
        state: RewriteState,
        description: String? = null,
        shareSameOldKey: String? = null,
    ): String {
        if (oldKey in state.preExisting) return oldKey
        SYSTEM_BY_CLASS[oldKey]?.let { return it }
        if (shareSameOldKey != null && state.canonical[shareSameOldKey] == candidate) {
            return candidate
        }
        val assigned = free(candidate, state.used)
        state.canonical.putIfAbsent(oldKey, assigned)
        val described = describedSchema(state.allDefs[oldKey], description)
        if (described != null) {
            state.targetDefs[assigned] = described
        }
        return assigned
    }

    @Suppress("UNCHECKED_CAST")
    private fun describedSchema(raw: Any?, description: String?): Any? =
        if (description != null && raw is Map<*, *>) {
            SchemaWords.entryDescription(raw as Map<String, Any?>, description)
        } else {
            raw
        }

    private fun collectReachability(
        fragment: Manifest,
        state: RewriteState,
        collector: (ContextManifest, RewriteState, (Iterable<String>, String, String) -> Unit) -> Unit,
    ): Reachability {
        val owners = HashMap<String, LinkedHashSet<String>>()
        val specifics = HashMap<String, LinkedHashSet<String>>()
        val mark = { startKeys: Iterable<String>, owner: String, specific: String ->
            markReachable(startKeys, owner, specific, state.allDefs, owners, specifics)
        }
        fragment.contexts.sortedBy { it.name }.forEach { context ->
            collector(context, state, mark)
        }
        return Reachability(owners, specifics)
    }

    @Suppress("LongParameterList")
    private fun markReachable(
        startKeys: Iterable<String>,
        owner: String,
        specific: String,
        allDefs: Map<String, Any?>,
        owners: MutableMap<String, LinkedHashSet<String>>,
        specifics: MutableMap<String, LinkedHashSet<String>>,
    ) {
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        startKeys.forEach { key ->
            if (key in allDefs && visited.add(key)) queue.addLast(key)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            owners.getOrPut(current, ::LinkedHashSet) += owner
            specifics.getOrPut(current, ::LinkedHashSet) += specific
            SchemaWalk.refKeys(allDefs[current]).forEach { next ->
                if (next in allDefs && visited.add(next)) queue.addLast(next)
            }
        }
    }

    private fun markPrimaryReachability(
        context: ContextManifest,
        state: RewriteState,
        mark: (Iterable<String>, String, String) -> Unit,
    ) {
        context.aggregates.sortedBy { it.name }.forEach { aggregate ->
            val aggOwner = "${context.name}.${aggregate.name}"
            mark(listOf(Manifest.schemaKey(aggregate.state.schema)), aggOwner, aggOwner)
            aggregate.commands.sortedBy { it.name }.forEach { command ->
                val cmdKey = Manifest.schemaKey(command.schema)
                if (command.system) {
                    mark(listOf(cmdKey), systemOwnerOf(cmdKey), cmdKey)
                } else {
                    val cmdRoot = state.commandKeys.getValue("$aggOwner.${command.name}")
                    mark(listOf(cmdKey), aggOwner, cmdRoot)
                }
            }
            aggregate.events.sortedBy { it.name }.forEach { event ->
                val eventRoot = state.eventKeys.getValue("$aggOwner.${event.name}")
                mark(listOf(Manifest.schemaKey(event.schema)), aggOwner, eventRoot)
            }
        }
        context.commands.sortedBy { it.name }.forEach { command ->
            val cmdKey = Manifest.schemaKey(command.schema)
            mark(listOf(cmdKey), systemOwnerOf(cmdKey), cmdKey)
        }
        context.routes.sortedBy { it.name }.forEach { route ->
            val refs = (listOfNotNull(route.request, route.response) + route.parameters.map { it.schema })
                .flatMap(SchemaWalk::refKeys)
            mark(refs, context.name, "${context.name}.${route.name}")
        }
    }

    private fun markReferenceReachability(
        context: ContextManifest,
        state: RewriteState,
        mark: (Iterable<String>, String, String) -> Unit,
    ) {
        context.aggregates.sortedBy { it.name }.forEach { aggregate ->
            val aggOwner = "${context.name}.${aggregate.name}"
            aggregate.commands.sortedBy { it.name }.forEach { command ->
                val specific = if (command.system) {
                    "$aggOwner.${command.name}"
                } else {
                    state.commandKeys.getValue("$aggOwner.${command.name}")
                }
                mark(refKeysOf(command.transformsTo), aggOwner, specific)
            }
            mark(refKeysOf(aggregate.schedules), aggOwner, aggOwner)
        }
        context.commands.sortedBy { it.name }.forEach { command ->
            mark(refKeysOf(command.transformsTo), context.name, context.name)
        }
        context.subscriptions.sortedBy { it.name }.forEach { subscription ->
            val refs = refKeysOf(
                subscription.source.eventSchemas +
                    subscription.derives.orEmpty() +
                    subscription.calls.orEmpty() +
                    subscription.rejected.orEmpty() +
                    subscription.committed.orEmpty() +
                    subscription.schedules.orEmpty(),
            )
            mark(refs, context.name, context.name)
        }
    }

    private fun refKeysOf(refs: List<String>?): List<String> =
        refs.orEmpty().filter(Manifest::isSchemaRef).map(Manifest::schemaKey)

    /** `wow.schedule.EnableJob` -> `wow.schedule`; any other `wow.*` -> `wow`. */
    private fun systemOwnerOf(sysKey: String): String {
        val lastDot = sysKey.lastIndexOf('.')
        return if (lastDot > 0) sysKey.substring(0, lastDot) else sysKey
    }

    private fun ownerPrefix(owners: Set<String>, fallback: String): String {
        if (owners.isEmpty()) return fallback
        if (owners.size == 1) return owners.single()
        val split = owners.map { it.split('.') }
        val common = split.reduce { acc, next -> acc.zip(next).takeWhile { it.first == it.second }.map { it.first } }
        return if (common.isNotEmpty()) common.joinToString(".") else owners.sorted().first().substringBefore('.')
    }

    private fun disambiguatedCandidate(
        oldKey: String,
        base: String,
        specifics: Set<String>,
        loadOrNull: (String) -> Class<*>?,
    ): String {
        val simple = localName(oldKey, loadOrNull)
        val owner = base.substringBeforeLast('.')
        val uniqueRoot = specifics.singleOrNull()
        if (uniqueRoot != null && uniqueRoot != owner) {
            return "$uniqueRoot.$simple"
        }
        val nestedPart = oldKey.substringAfterLast('.')
        if ('$' in nestedPart) {
            val enclosing = nestedPart.substringBeforeLast('$').substringAfterLast('$')
            if (enclosing.isNotEmpty()) return "$owner.$enclosing.$simple"
        }
        return base
    }

    private fun neutralizeParameterized(
        oldKey: String,
        owners: Set<String>,
        fallbackOwner: String,
        canonical: Map<String, String>,
        loadOrNull: (String) -> Class<*>?,
    ): String {
        val open = oldKey.indexOf('(')
        val rawClass = oldKey.substring(0, open)
        val argsText = oldKey.substring(open + 1, oldKey.length - 1)
        val base = canonical[rawClass] ?: "${ownerPrefix(owners, fallbackOwner)}.${localName(rawClass, loadOrNull)}"
        val args = splitTypeArguments(argsText).map { arg ->
            neutralizeTypeArgument(arg, owners, fallbackOwner, canonical, loadOrNull)
        }
        return "$base(${args.joinToString(",")})"
    }

    private fun neutralizeTypeArgument(
        arg: String,
        owners: Set<String>,
        fallbackOwner: String,
        canonical: Map<String, String>,
        loadOrNull: (String) -> Class<*>?,
    ): String {
        val nullable = arg.endsWith('?')
        val bare = if (nullable) arg.dropLast(1) else arg
        val neutral = when {
            '(' in bare -> neutralizeParameterized(bare, owners, fallbackOwner, canonical, loadOrNull)
            bare in canonical -> canonical.getValue(bare)
            bare in SYSTEM_BY_CLASS -> SYSTEM_BY_CLASS.getValue(bare)
            else -> localName(bare, loadOrNull)
        }
        return if (nullable) "$neutral?" else neutral
    }

    private fun splitTypeArguments(argsText: String): List<String> {
        val result = mutableListOf<String>()
        var depth = 0
        var start = 0
        argsText.forEachIndexed { index, ch ->
            when (ch) {
                '(' -> depth++
                ')' -> depth--
                ',' -> if (depth == 0) {
                    result += argsText.substring(start, index).trim()
                    start = index + 1
                }
            }
        }
        if (start < argsText.length) {
            result += argsText.substring(start).trim()
        }
        return result
    }

    private fun localName(binary: String, loadOrNull: (String) -> Class<*>?): String {
        val annotated = loadOrNull(binary)?.getAnnotation(Name::class.java)?.value?.trim()?.takeIf { it.isNotEmpty() }
        return annotated ?: binary.substringAfterLast('.').substringAfterLast('$')
    }

    private fun free(candidate: String, used: MutableSet<String>): String {
        if (used.add(candidate)) return candidate
        val open = candidate.indexOf('(')
        val prefix = if (open >= 0) candidate.substring(0, open) else candidate
        val tail = if (open >= 0) candidate.substring(open) else ""
        var suffix = 2
        while (!used.add("${prefix}_$suffix$tail")) {
            suffix++
        }
        return "${prefix}_$suffix$tail"
    }

    private fun rewriteRefs(refs: List<String>?, keyMap: Map<String, String>): List<String>? = refs?.map { ref ->
        if (Manifest.isSchemaRef(ref)) {
            val oldKey = Manifest.schemaKey(ref)
            Manifest.schemaRef(keyMap[oldKey] ?: oldKey)
        } else {
            ref
        }
    }

    private fun rewriteNode(node: Any?, keyMap: Map<String, String>): Any? = when (node) {
        is Map<*, *> -> rewriteMap(node, keyMap)
        is List<*> -> node.map { rewriteNode(it, keyMap) }
        else -> node
    }

    private fun rewriteMap(node: Map<*, *>, keyMap: Map<String, String>): Map<String, Any?> =
        LinkedHashMap<String, Any?>().also { out ->
            node.forEach { (rawKey, value) ->
                val keyword = rawKey.toString()
                out[keyword] = when {
                    keyword == REF && value is String && Manifest.isSchemaRef(value) -> {
                        val oldKey = Manifest.schemaKey(value)
                        Manifest.schemaRef(keyMap[oldKey] ?: oldKey)
                    }
                    SensitiveSchemas.holdsValues(keyword) -> value
                    keyword in SensitiveSchemas.NAMED && value is Map<*, *> ->
                        LinkedHashMap<String, Any?>().also { named ->
                            value.forEach { (member, schema) -> named[member.toString()] = rewriteNode(schema, keyMap) }
                        }
                    else -> rewriteNode(value, keyMap)
                }
            }
        }
}
