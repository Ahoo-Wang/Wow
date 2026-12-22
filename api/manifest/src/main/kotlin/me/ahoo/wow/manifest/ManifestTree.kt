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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.wire.WireNames
import java.math.BigDecimal

/**
 * The JSON shape of a [Manifest], as a tree of plain values: a JSON object is a `Map<String, Any?>` (insertion
 * ordered when written), an array a `List<Any?>`, and a scalar a `String`, `Number`, `Boolean` or null. Any JSON
 * library writes and reads such a tree, so the Manifest's field names are defined here once and `wow-manifest` needs
 * none.
 *
 * Absent optional values (a null description, unknown `produces`, `derives`, `schedules` or `transformsTo`, a
 * fragment's service, a subscription's `retry` or `job`) are left out, not written as null, and so are a subscription
 * source's `nullableState` and a command's `mounted`, `system` and `internal` when false, an aggregate's `ownership`
 * when it is `OWNER`, the default, its `idSource` when it is `ASSIGNED`, the default, its `retired` events and its
 * `access` attributes when it has none, an access attribute's `multiple` when false, and the `requires` of the
 * Manifest, a context or an aggregate when it has none (written sorted and distinct, so the Manifest is byte-stable).
 * Names and error codes follow one grammar each (the schema's `pattern`s), a `$defs` key is a neutral model name that
 * says what the definition is and never who uses it (`shop.cart`, `shop.cart.AddItem`, `shop.Page(shop.Item?)`,
 * `wow.result.CommandResult`), with the JVM binary class name in `x-wow-class` alone, and a nullable reference is
 * `anyOf` of `{"type": "null"}` and its `$ref`: Guide › The Manifest and Compatibility gives each.
 */
object ManifestTree {
    private const val DEFS = "\$defs"

    /**
     * The `warn` of [read] for a Manifest never newer than its reader, as a node's own or a build's output is: it
     * refuses, an [IllegalArgumentException], what [read] would leave out.
     */
    val REFUSE: (String) -> Unit = {
        throw IllegalArgumentException("$it This Manifest is never newer than its reader, so it is refused.")
    }

    fun write(manifest: Manifest): Map<String, Any?> = obj(
        "format" to manifest.format,
        "requires" to requiresOf(manifest.requires),
        "service" to manifest.service?.let { obj("name" to it.name, "version" to it.version) },
        "contexts" to manifest.contexts.map(::writeContext),
        "errors" to manifest.errors.map(::writeError),
        DEFS to manifest.defs,
    )

    private fun writeContext(context: ContextManifest): Map<String, Any?> = obj(
        "name" to context.name,
        "requires" to requiresOf(context.requires),
        "description" to context.description,
        "aggregates" to context.aggregates.map(::writeAggregate),
        "subscriptions" to context.subscriptions.map(::writeSubscription),
        "published" to context.published.map {
            obj(
                "aggregate" to it.aggregate,
                "topic" to it.topic,
                "includeState" to it.includeState,
                "revealsDisplay" to it.revealsDisplay.takeIf { reveals -> reveals },
            )
        },
        "errors" to context.errors.map(::writeError),
        "commands" to context.commands.map(::writeCommand).ifEmpty { null },
        "routes" to context.routes.map(::writeServiceRoute).ifEmpty { null },
    )

    private fun writeServiceRoute(route: ServiceRouteManifest): Map<String, Any?> = obj(
        "name" to route.name,
        "route" to writeRoute(route.route),
        "parameters" to route.parameters.map {
            obj(
                "name" to it.name,
                "in" to WireNames.of(it.location),
                "schema" to it.schema,
                "required" to it.required,
            )
        }.ifEmpty { null },
        "request" to route.request,
        "response" to route.response,
        "responseOptional" to route.responseOptional.takeIf { it },
        "errors" to route.errors.ifEmpty { null },
        "description" to route.description,
        "deprecated" to route.deprecated.takeIf { it },
    )

    private fun writeCommand(command: CommandManifest): Map<String, Any?> = obj(
        "name" to command.name,
        "aliases" to command.aliases,
        "schema" to command.schema,
        "creation" to WireNames.of(command.creation),
        "produces" to command.produces,
        "routes" to command.routes.map(::writeRoute),
        "mounted" to command.mounted.takeIf { it },
        "system" to command.system.takeIf { it },
        "internal" to command.internal.takeIf { it },
        "transformsTo" to command.transformsTo,
        "idProperty" to command.idProperty,
        "occurredAtProperty" to command.occurredAtProperty,
        "description" to command.description,
    )

    private fun writeError(error: ErrorManifest): Map<String, Any?> =
        obj(
            "code" to error.code,
            "status" to error.status,
            "description" to error.description,
            "retry" to error.retry.takeUnless { it == RetryAdvice.NONE }?.let(WireNames::of),
            "retryAfter" to error.retryAfter,
        )

    private fun writeAggregate(aggregate: AggregateManifest): Map<String, Any?> = obj(
        "name" to aggregate.name,
        "requires" to requiresOf(aggregate.requires),
        "description" to aggregate.description,
        "state" to obj(
            "schema" to aggregate.state.schema,
            "fingerprint" to aggregate.state.fingerprint,
        ),
        "snapshot" to obj(
            "enabled" to aggregate.snapshot.enabled,
            // Written only when raised, so a Manifest of an aggregate that never raised it reads as before.
            "stateRevision" to aggregate.snapshot.stateRevision.takeIf { it != 1 },
        ),
        "commands" to aggregate.commands.map(::writeCommand),
        "events" to aggregate.events.map {
            obj(
                "name" to it.name,
                "aliases" to it.aliases,
                "revision" to it.revision,
                "schema" to it.schema,
                "description" to it.description,
            )
        },
        "queries" to aggregate.queries.map {
            obj("model" to it.model, "routes" to it.routes.map(::writeRoute))
        },
        "schedules" to aggregate.schedules,
        "ownership" to aggregate.ownership.takeIf { it != Ownership.OWNER }?.let(WireNames::of),
        "retired" to aggregate.retired.ifEmpty { null },
        "idSource" to aggregate.idSource.takeIf { it != AggregateIdSource.ASSIGNED }?.let(WireNames::of),
        "access" to aggregate.access.ifEmpty { null }?.map {
            obj("name" to it.name, "type" to WireNames.of(it.type), "multiple" to it.multiple.takeIf { multiple -> multiple })
        },
    )

    private fun writeRoute(route: RouteManifest): Map<String, Any?> =
        obj("method" to route.method, "path" to route.path)

    private fun writeSubscription(subscription: SubscriptionManifest): Map<String, Any?> = obj(
        "name" to subscription.name,
        "kind" to WireNames.of(subscription.kind),
        "source" to obj(
            "context" to subscription.source.context,
            "aggregates" to subscription.source.aggregates,
            "events" to subscription.source.events,
            "eventSchemas" to subscription.source.eventSchemas.ifEmpty { null },
            "nullableState" to subscription.source.nullableState.takeIf { it },
        ),
        "function" to obj(
            "kind" to WireNames.of(subscription.function.kind),
            "context" to subscription.function.context,
            "processor" to subscription.function.processor,
            "name" to subscription.function.name,
        ),
        "derives" to subscription.derives,
        "rejected" to subscription.rejected,
        "committed" to subscription.committed,
        "calls" to subscription.calls,
        "start" to subscription.start?.let(WireNames::of),
        "schedules" to subscription.schedules,
        "retry" to subscription.retry?.let {
            obj(
                "maxAttempts" to it.maxAttempts,
                "initialBackoff" to it.initialBackoff,
                "maxBackoff" to it.maxBackoff,
                "timeout" to it.timeout,
                "recoverable" to it.recoverable,
                "unrecoverable" to it.unrecoverable,
                "systemic" to it.systemic,
                "multiplier" to it.multiplier,
            )
        },
        "job" to subscription.job?.let {
            obj(
                "name" to it.name,
                "cron" to it.cron,
                "timeZone" to it.timeZone,
                "scope" to WireNames.of(it.scope),
                "misfire" to WireNames.of(it.misfire),
            )
        },
        "handlers" to subscription.handlers.ifEmpty { null }?.map(::writeSubscriptionHandler),
    )

    private fun writeSubscriptionHandler(handler: SubscriptionHandlerManifest): Map<String, Any?> = obj(
        "name" to handler.name,
        "events" to handler.events,
        "derives" to handler.derives,
        "schedules" to handler.schedules,
        "calls" to handler.calls,
    )

    /** The markers of a `requires`, sorted and distinct, so the written Manifest is byte-stable; null for none. */
    private fun requiresOf(requires: List<String>): List<String>? = requires.distinct().sorted().ifEmpty { null }

    /** A JSON object of the non-null [entries], in their order. */
    private fun obj(vararg entries: Pair<String, Any?>): Map<String, Any?> =
        entries.filter { it.second != null }.toMap(LinkedHashMap())

    /**
     * Reads [tree], the JSON object of a Manifest; fails on a missing field, another [Manifest.FORMAT], a marker of
     * `requires` this reader does not understand ([ManifestFeatures]) on the Manifest, a context or an aggregate (the
     * whole read is refused, naming where the marker stands), a context whose name breaks [ContextName], a context name
     * listed twice, an aggregate whose name breaks [NameRules.isAggregateName] or clashes in storage
     * ([NameRules.storagePart]), an aggregate name listed twice in one context, an access attribute whose name breaks
     * [AccessAttributeName], or a state's, a command's or an event's `schema` that is not `#/$defs/<key>`
     * ([Manifest.isSchemaRef]). A name is an entry's identity (its routes, its topics, its generated code), so a reader
     * never takes one of two entries of a name for the other; and a schema is found by its key alone, so every check
     * of a Manifest's references ([Manifest.danglingSchemaRefs]) and every read of a payload's schema holds one.
     *
     * A value it does not know of an enumeration, which a newer writer may have added, leaves out what it belongs to,
     * told to [warn]: a command of an unknown `creation`, an aggregate of an unknown `ownership`, `idSource` or access
     * attribute `type`, a subscription of an unknown `kind`, function `kind` (a built-in one too), `start`, or job
     * `scope` or `misfire`, an error entry of an unknown `retry`. Each of them decides behaviour (how a command routes,
     * whom an aggregate is scoped to and who may see it, how a subscription runs, whether a caller sends again), so a
     * reader never guesses it: it reads what it understands and leaves out what it does not. A reader has then no entry
     * of that error code, as of a code no Manifest declares: what a retry may do it takes from the problem itself,
     * which carries its own `retry`. No enumeration of the format is merely descriptive. Each caller says what is done
     * with what is left out: a peer's Manifest logs it, and one never newer than its reader passes [REFUSE].
     */
    fun read(tree: Map<*, *>, warn: (String) -> Unit): Manifest {
        val root = Node(tree, "manifest", warn)
        val format = root.int("format")
        require(format == Manifest.FORMAT) {
            "Manifest format $format is not supported; this reader reads format ${Manifest.FORMAT}."
        }
        val requires = requiresOf(root, "the Manifest")
        val defs = root.objOrNull(DEFS)?.map.orEmpty().entries.associate { (key, value) -> key.toString() to value }
        return Manifest(
            format = format,
            requires = requires,
            service = root.objOrNull("service")?.let { ServiceInfo(it.string("name"), it.stringOrNull("version")) },
            contexts = root.objects("contexts").also { refuseRepeated(it) { name -> "the context $name" } }
                .map { readContext(it, defs) },
            errors = root.objects("errors").mapNotNull(::readError),
            defs = defs,
        )
    }

    /** The markers of [node]'s `requires`, refused when this reader does not understand one ([ManifestFeatures]). */
    private fun requiresOf(node: Node, where: String): List<String> =
        node.stringsOrNull("requires").orEmpty().also { ManifestFeatures.check(where, it) }

    private fun readContext(node: Node, defs: Map<String, Any?>): ContextManifest {
        val name = node.string("name").also { name ->
            ContextName.problem(name)?.let { throw IllegalArgumentException("${node.path}.name: $it") }
        }
        return ContextManifest(
            name = name,
            requires = requiresOf(node, "the context $name"),
            description = node.stringOrNull("description"),
            // Before any is left out, so a repeated name is refused whatever this reader understands of the two.
            aggregates = node.objects("aggregates")
                .also {
                    refuseRepeated(it, sourceOf = { aggregate -> aggregateSource(aggregate, defs) }) { aggregate ->
                        "the aggregate $name.$aggregate"
                    }
                }
                .also { refuseStorageClashes(name, it) }
                .mapNotNull { readAggregate(name, it) },
            subscriptions = node.objects("subscriptions").mapNotNull(::readSubscription),
            published = node.objects("published").map {
                PublishedManifest(
                    aggregate = it.string("aggregate"),
                    topic = it.string("topic"),
                    includeState = it.booleanOrNull("includeState") ?: true,
                    revealsDisplay = it.booleanOrNull("revealsDisplay") ?: false,
                )
            },
            errors = node.objects("errors").mapNotNull(::readError),
            commands = if (node.has("commands")) node.objects("commands").mapNotNull(::readCommand) else emptyList(),
            routes = node.objects("routes").mapNotNull(::readServiceRoute),
        )
    }

    /**
     * Refuses an aggregate of [context] whose name ([nodes]) breaks [NameRules.isAggregateName] (starts with a
     * non-letter, holds an invalid character, or has two separators in a row), or whose storage part
     * ([NameRules.storagePart]) is another's: the stores name its tables, collections and indices by that part, so
     * the two would share them. Before any is left out, as a repeated name.
     */
    private fun refuseStorageClashes(context: String, nodes: List<Node>) {
        nodes.forEach { node ->
            val name = node.string("name")
            if (!NameRules.isAggregateName(name)) {
                val problem = NameRules.nameProblem(name) ?: NameRules.aggregateNameProblem(name)
                throw IllegalArgumentException("${node.path}.name: the aggregate $context.$name $problem.")
            }
        }
        val names = nodes.map { it.string("name") }
        NameRules.storageClashes(names).firstOrNull()?.let { (name, other) ->
            val node = nodes[names.indexOf(name)]
            val problem = NameRules.storageClashProblem(name, "$context.$other")
            throw IllegalArgumentException("${node.path}.name: the aggregate $context.$name $problem.")
        }
    }

    /**
     * Refuses a `name` that two of [nodes] hold, naming the second, the first, the entry ([what] of the name), and
     * each conflicting source ([sourceOf], e.g. an aggregate's state class or schema key) when available.
     */
    private fun refuseRepeated(
        nodes: List<Node>,
        sourceOf: (Node) -> String? = { null },
        what: (String) -> String,
    ) {
        val first = mutableMapOf<String, Node>()
        nodes.forEach { node ->
            val name = node.string("name")
            first.putIfAbsent(name, node)?.let { earlier ->
                val secondSource = sourceOf(node)?.let { " ($it)" }.orEmpty()
                val firstSource = sourceOf(earlier)?.let { " ($it)" }.orEmpty()
                throw IllegalArgumentException(
                    "${node.path}.name: ${what(name)} is listed twice$secondSource, " +
                        "first at ${earlier.path}$firstSource.",
                )
            }
        }
    }

    /**
     * The state class (`x-wow-class` in [defs]) or schema key of an aggregate [node], so duplicate-aggregate failures
     * name both conflicting classes or schema definitions rather than JSON paths alone.
     */
    private fun aggregateSource(node: Node, defs: Map<String, Any?>): String? {
        val state = node.map["state"] as? Map<*, *> ?: return null
        val ref = state["schema"] as? String ?: return null
        val key = if (Manifest.isSchemaRef(ref)) Manifest.schemaKey(ref) else return ref
        val schema = defs[key] as? Map<*, *>
        return (schema?.get("x-wow-class") as? String) ?: key
    }

    /** The service route of [node], or null, told, when a parameter's location is unknown to this reader. */
    private fun readServiceRoute(node: Node): ServiceRouteManifest? {
        val parameters = node.objects("parameters").map { parameter ->
            val location = parameter.enum("in", RouteParameterManifest.Location.entries) ?: return node.leftOut()
            ManifestTreeChecks.routeParameter(
                path = parameter.path,
                name = parameter.string("name"),
                location = location,
                schema = parameter.obj("schema").map.entries.associate { (key, value) -> key.toString() to value },
                required = parameter.booleanOrNull("required") ?: (location == RouteParameterManifest.Location.PATH),
            )
        }
        return ServiceRouteManifest(
            name = node.string("name"),
            route = readRoute(node.obj("route")),
            parameters = parameters,
            request = node.objOrNull("request")?.map?.entries?.associate { (key, value) -> key.toString() to value },
            response = node.objOrNull("response")?.map?.entries?.associate { (key, value) -> key.toString() to value },
            responseOptional = node.booleanOrNull("responseOptional") ?: false,
            errors = node.strings("errors"),
            description = node.stringOrNull("description"),
            deprecated = node.booleanOrNull("deprecated") ?: false,
        )
    }

    /** The command of [node], or null, told, when its creation is unknown to this reader. */
    private fun readCommand(node: Node): CommandManifest? = CommandManifest(
        name = node.string("name"),
        aliases = node.strings("aliases"),
        schema = node.schemaRef("schema"),
        creation = node.enum("creation", Creation.entries) ?: return node.leftOut(),
        produces = if (node.has("produces")) node.strings("produces") else null,
        routes = node.objects("routes").map(::readRoute),
        mounted = node.booleanOrNull("mounted") ?: false,
        transformsTo = if (node.has("transformsTo")) node.strings("transformsTo") else null,
        description = node.stringOrNull("description"),
        system = node.booleanOrNull("system") ?: false,
        idProperty = node.stringOrNull("idProperty"),
        internal = node.booleanOrNull("internal") ?: false,
        occurredAtProperty = node.stringOrNull("occurredAtProperty"),
    )

    private fun readRoute(node: Node): RouteManifest = RouteManifest(node.string("method"), node.string("path"))

    /**
     * The error entry of [node], or null, told, when its `retry` is unknown to this reader: "never retry" would be a
     * guess with a meaning, so the reader has no entry of that code. A `retry` left out is none.
     */
    private fun readError(node: Node): ErrorManifest? {
        val written = node.has("retry")
        val retry = if (written) {
            node.enum("retry", RetryAdvice.entries) ?: return node.leftOut("code")
        } else {
            RetryAdvice.NONE
        }
        return ManifestTreeChecks.error(
            node.path,
            node.string("code"),
            node.int("status"),
            node.stringOrNull("description"),
            retry,
            // As before: a Retry-After beside no retry is not read.
            node.intOrNull("retryAfter").takeIf { written },
        )
    }

    /**
     * The aggregate of [node], or null, told, when its ownership, its id source or the type of one of its access
     * attributes is unknown to this reader.
     */
    private fun readAggregate(context: String, node: Node): AggregateManifest? {
        // Before anything is left out: a marker this reader does not know refuses the whole read.
        val requires = requiresOf(node, "the aggregate $context.${node.string("name")}")
        val state = node.obj("state")
        val ownership = if (node.has("ownership")) {
            node.enumOrNull("ownership", Ownership.entries) ?: return node.leftOut()
        } else {
            Ownership.OWNER
        }
        val idSource = if (node.has("idSource")) {
            node.enumOrNull("idSource", AggregateIdSource.entries) ?: return node.leftOut()
        } else {
            AggregateIdSource.ASSIGNED
        }
        val access = readAccess(node) ?: return node.leftOut()
        return AggregateManifest(
            name = node.string("name"),
            requires = requires,
            description = node.stringOrNull("description"),
            state = StateManifest(
                state.schemaRef("schema"),
                state.stringOrNull("fingerprint"),
            ),
            snapshot = node.objOrNull("snapshot").let { snapshot ->
                ManifestTreeChecks.snapshot(
                    snapshot?.path,
                    snapshot?.booleanOrNull("enabled") ?: true,
                    snapshot?.intOrNull("stateRevision") ?: 1,
                )
            },
            commands = node.objects("commands").mapNotNull(::readCommand),
            events = node.objects("events").map {
                EventManifest(
                    name = it.string("name"),
                    aliases = it.strings("aliases"),
                    revision = it.int("revision"),
                    schema = it.schemaRef("schema"),
                    description = it.stringOrNull("description"),
                )
            },
            queries = node.objects("queries").map {
                QueryManifest(it.string("model"), it.objects("routes").map(::readRoute))
            },
            schedules = node.stringsOrNull("schedules"),
            ownership = ownership,
            retired = if (node.has("retired")) node.strings("retired") else emptyList(),
            idSource = idSource,
            access = access,
        )
    }

    /**
     * The access attributes of the aggregate [node], none when it lists none; null when the type of one is unknown to
     * this reader. A name that breaks [AccessAttributeName] or appears more than once (ignoring case) fails.
     */
    private fun readAccess(node: Node): List<AccessAttributeManifest>? {
        val raw = node.objects("access")
        val seen = HashSet<String>()
        val aggregate = node.string("name")
        raw.forEach { attribute ->
            ManifestTreeChecks.checkAccessName(attribute.path, aggregate, attribute.string("name"), seen)
        }
        return raw.map { attribute ->
            AccessAttributeManifest(
                attribute.string("name"),
                attribute.enum("type", AccessAttributeManifest.Type.entries) ?: return null,
                attribute.booleanOrNull("multiple") ?: false,
            )
        }
    }

    /** A subscription's `retry`, each list read only when it is written. */
    private fun readRetry(node: Node): RetryManifest = RetryManifest(
        maxAttempts = node.intOrNull("maxAttempts"),
        initialBackoff = node.stringOrNull("initialBackoff"),
        maxBackoff = node.stringOrNull("maxBackoff"),
        timeout = node.stringOrNull("timeout"),
        recoverable = if (node.has("recoverable")) node.strings("recoverable") else null,
        unrecoverable = if (node.has("unrecoverable")) node.strings("unrecoverable") else null,
        multiplier = node.doubleOrNull("multiplier"),
        systemic = if (node.has("systemic")) node.strings("systemic") else null,
    )

    /** The subscription of [node], or null, told, when one of its enumerations has a value this reader does not know. */
    private fun readSubscription(node: Node): SubscriptionManifest? {
        val source = node.obj("source")
        val function = node.obj("function")
        val kind = node.enum("kind", SubscriptionKind.entries)
        val functionKind = function.enum("kind", FunctionManifest.KINDS)
        val start = node.enumOrNull("start", SubscriptionStart.entries)
        val unknownStart = node.has("start") && start == null
        if (kind == null || functionKind == null || unknownStart) {
            return node.leftOut()
        }
        val job = node.objOrNull("job")?.let { readJob(it) ?: return node.leftOut() }
        return SubscriptionManifest(
            name = node.string("name"),
            kind = kind,
            source = SubscriptionSource(
                context = source.stringOrNull("context"),
                aggregates = source.strings("aggregates"),
                events = source.strings("events"),
                eventSchemas = source.stringsOrNull("eventSchemas").orEmpty(),
                nullableState = source.booleanOrNull("nullableState") ?: false,
            ),
            function = FunctionManifest(
                kind = functionKind,
                context = function.string("context"),
                processor = function.string("processor"),
                name = function.string("name"),
            ),
            derives = node.stringsOrNull("derives"),
            rejected = node.stringsOrNull("rejected"),
            committed = node.stringsOrNull("committed"),
            calls = node.stringsOrNull("calls"),
            start = start,
            schedules = node.stringsOrNull("schedules"),
            retry = node.objOrNull("retry")?.let(::readRetry),
            job = job,
            handlers = node.objects("handlers").map(::readSubscriptionHandler),
        )
    }

    private fun readSubscriptionHandler(node: Node): SubscriptionHandlerManifest = SubscriptionHandlerManifest(
        name = node.string("name"),
        events = node.strings("events"),
        derives = node.stringsOrNull("derives"),
        schedules = node.stringsOrNull("schedules"),
        calls = node.stringsOrNull("calls"),
    )

    /** The job of [node], or null, told, when its `scope` or `misfire` has a value this reader does not know. */
    private fun readJob(node: Node): JobManifest? {
        val scope = if (node.has("scope")) node.enum("scope", JobScope.entries) ?: return null else JobScope.SYSTEM
        val misfire =
            if (node.has("misfire")) node.enum("misfire", Misfire.entries) ?: return null else Misfire.COALESCE
        return JobManifest(
            name = node.string("name"),
            cron = node.string("cron"),
            timeZone = node.stringOrNull("timeZone") ?: "UTC",
            scope = scope,
            misfire = misfire,
        )
    }

    /** A JSON object at [path], read with messages that say where a field is missing or of the wrong type. */
    private class Node(val map: Map<*, *>, val path: String, val warn: (String) -> Unit) {
        fun has(field: String): Boolean = map[field] != null

        /** Null, telling [warn] that this object, named by its `name` (an error entry by its `code`), is left out. */
        fun <T> leftOut(named: String = "name"): T? {
            warn("$path (${stringOrNull(named)}) is left out: a value of it is unknown to this reader.")
            return null
        }

        /** The required enumeration [field] of [entries], or null, told to [warn], when its value is unknown. */
        fun <E : Enum<E>> enum(field: String, entries: List<E>): E? = string(field).let { known(field, it, entries) }

        /** The enumeration [field] of [entries]; null when it is absent, or, told to [warn], when it is unknown. */
        fun <E : Enum<E>> enumOrNull(field: String, entries: List<E>): E? =
            stringOrNull(field)?.let { known(field, it, entries) }

        private fun <E : Enum<E>> known(field: String, value: String, entries: List<E>): E? =
            entries.firstOrNull { WireNames.of(it) == value }
                ?: null.also { warn("$path.$field: $value is unknown to this reader.") }

        /** The string list [field], or null when it is absent. */
        fun stringsOrNull(field: String): List<String>? = if (has(field)) strings(field) else null

        private inline fun <reified T> typed(field: String, type: String): T? {
            val value = map[field] ?: return null
            require(value is T) { "$path.$field is not $type: $value" }
            return value
        }

        private fun <T> required(field: String, value: T?): T =
            requireNotNull(value) { "$path.$field is missing." }

        fun stringOrNull(field: String): String? = typed<String>(field, "a string")
        fun string(field: String): String = required(field, stringOrNull(field))

        /**
         * The schema reference [field], `#/$defs/<key>` as the format says of a state's, a command's and an event's
         * schema: another value (a name, another document's pointer, a URL) is no Manifest, which no check that reads
         * `$defs` by its key would see.
         */
        fun schemaRef(field: String): String = string(field).also {
            require(Manifest.isSchemaRef(it)) { "$path.$field is not a schema reference (#/\$defs/<key>): $it" }
        }

        /**
         * The number [field] as an Int, null when it is absent; refused when it is not a whole number an Int holds
         * (`1.5`, `2^32 + 1`, `1e10`), which a narrowing would read as another value.
         */
        fun intOrNull(field: String): Int? = typed<Number>(field, "a number")?.let { value ->
            val exact = runCatching { BigDecimal(value.toString()).intValueExact() }.getOrNull()
            requireNotNull(exact) { "$path.$field is not a whole number an Int holds: $value" }
        }

        fun doubleOrNull(field: String): Double? = typed<Number>(field, "a number")?.toDouble()
        fun int(field: String): Int = required(field, intOrNull(field))
        fun booleanOrNull(field: String): Boolean? = typed<Boolean>(field, "a boolean")
        fun objOrNull(field: String): Node? =
            typed<Map<*, *>>(field, "an object")?.let { Node(it, "$path.$field", warn) }
        fun obj(field: String): Node = required(field, objOrNull(field))

        private fun list(field: String): List<*> = typed<List<*>>(field, "an array").orEmpty()

        fun strings(field: String): List<String> = list(field).mapIndexed { index, value ->
            require(value is String) { "$path.$field[$index] is not a string: $value" }
            value
        }

        fun objects(field: String): List<Node> = list(field).mapIndexed { index, value ->
            require(value is Map<*, *>) { "$path.$field[$index] is not an object: $value" }
            Node(value, "$path.$field[$index]", warn)
        }
    }
}
