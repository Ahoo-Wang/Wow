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

import me.ahoo.wow.api.aggregate.AggregateIdLimits
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WireNames

/**
 * Assembles a service's Manifest from its modules' fragments. The build merges them into the
 * service's `manifest.json`; the runtime merges the same fragments when it starts. Both refuse a conflict, so a
 * name the runtime resolves is never ambiguous:
 *
 * - a bounded context is declared by one fragment only (and once in it, which reading the fragment holds,
 *   [ManifestTree.read]); another fragment may add service routes to it, with the error codes they refuse with, and
 *   nothing else ([ContextManifest.routes]: the server module that holds the handlers adds them to the context its
 *   domain module declares);
 * - an aggregate type `context.aggregate` is declared once (reading the fragment refuses one listed twice);
 * - a command type, and an event type, `context.aggregate.Name` is declared once, counting former names (`@Alias`)
 *   as names: an alias without a dot is within its aggregate, one with dots a full type name;
 * - a subscription name is declared once within its context;
 * - an aggregate's system commands are not names it declares: every aggregate may list the same ones (the lifecycle
 *   commands, the snapshot rebuild), and an aggregate keeps them as its one fragment declares them; a domain
 *   command never takes a system name, nor a system command a domain one;
 * - a schema key of `$defs` declared by two fragments holds the same schema in both (a type shared by two modules),
 *   compared after resolving `$ref`s into each fragment's own `$defs` so a nested type inlined in one fragment and
 *   referenced in another does not conflict (#8433); a key that is one class in one and another class in the other is
 *   two classes of one name in a context, told so. The class of a state, a command or an event that a fragment only
 *   adding routes describes is that entry's definition, under its key ([PayloadKeys]);
 * - a route, a method and a path, belongs to one command, one query model or one service route only, two paths whose
 *   variables alone are named apart (`{id}`, `{key}`) being one; an aggregate lists a query model once, a context
 *   names a service route once, and a service route lists a parameter once per name and location (a path variable
 *   and a query parameter may share a name), declares a path parameter for every variable of its path, and lists no
 *   path parameter its path does not name; a service
 *   route lies below its own context, takes no reserved segment, and in a context with aggregates or jobs begins,
 *   below the context, with a literal segment, whose routes the edge mounts first and may answer for a pattern there;
 * - a context publishes the state events of one of its own aggregates, each once, and a topic carries one aggregate's
 *   state events only, across all contexts;
 * - only a saga's subscription handles receipts, of rejections or of commits;
 * - no context takes the name of the framework's endpoints, and no command route ends in a segment the framework
 *   keeps for itself ([CommandRoutes]);
 * - a route by id, a command's or the state read's, leaves its id the share of a gateway's path an id may take: its
 *   other segments take at most [AggregateIdLimits.MAX_ROUTE_REST] characters percent-encoded, and each of them at
 *   most [AggregateIdLimits.MAX_LENGTH] characters, the longest segment a gateway takes;
 * - a context documents an error code once, and not a framework (`wow.*`) one; a fragment's top-level errors, if
 *   any, are the framework's as [FrameworkErrors] defines them.
 *
 * Every problem is reported, not just the first. The result lists contexts by name and `$defs` by key, so the same
 * fragments always give the same Manifest, and carries the framework's error table ([FrameworkErrors.ALL]).
 */
@InternalWowApi
object ManifestMerger {
    /** The characters the edge reads as a pattern in a path segment (`{kind}`, `{*rest}`, `*`, `?`). */
    private val PATTERN = setOf('{', '*', '?')

    fun merge(fragments: List<ManifestFragment>, service: ServiceInfo? = null): Manifest {
        val conflicts = fragments.filter { it.manifest.format != Manifest.FORMAT }.map {
            "${it.source} is of format ${it.manifest.format}, not ${Manifest.FORMAT}"
        }.toMutableList()
        val aligned = PayloadKeys.aligned(fragments)
        val declared = aligned.flatMap { fragment -> fragment.manifest.contexts.map { fragment.source to it } }
        declared.filterNot { it.second.routesOnly }.groupBy(
            { it.second.name },
            { it.first }
        ).filterValues { it.size > 1 }
            .forEach { (name, sources) -> conflicts += "context $name is declared by ${sources.joinToString(" and ")}" }
        // Each fragment's own routes, so a conflict names the fragment that lists the route, not every one merged.
        declared.forEach { (source, context) ->
            context.routes.forEach { conflicts += parameterConflicts(source, context, it) }
        }
        val contexts = withRoutesAdded(declared, conflicts)
        contexts.forEach { (source, context) -> conflicts += conflictsWithin(source, context) }
        contexts.forEach { (source, context) -> conflicts += undeclaredRefusals(source, context) }
        conflicts += typeNameConflicts(contexts, "command") { aggregate ->
            aggregate.domainCommands.map { it.name to it.aliases }
        }
        conflicts += typeNameConflicts(contexts, "event") { aggregate -> aggregate.events.map { it.name to it.aliases } }
        conflicts += routeConflicts(contexts)
        val byId = routesById(contexts)
        conflicts += routeLengthConflicts(byId)
        conflicts += segmentLengthConflicts(byId)
        conflicts += topicConflicts(contexts)
        conflicts += fragments.flatMap(::frameworkErrorConflicts)

        val defs = SchemaEquivalence.mergeDefs(aligned) { key, previous, current ->
            conflicts += SchemaEquivalence.conflictOf(key, previous, current)
        }
        if (conflicts.isNotEmpty()) {
            throw ManifestConflictException(conflicts)
        }
        return Manifest(
            service = service,
            contexts = contexts.map { it.second }.sortedBy { it.name },
            errors = FrameworkErrors.ALL,
            defs = defs,
            // A reader must understand what any fragment requires.
            requires = ManifestFeatures.union(fragments.map { it.manifest.requires }),
        )
    }

    /**
     * The contexts of [declared] with the service routes, and their error codes, that other fragments add to them: one
     * entry per context, from the fragment that declares it (or the first that adds routes to a context none
     * declares), its source naming every fragment that contributed.
     */
    private fun withRoutesAdded(
        declared: List<Pair<String, ContextManifest>>,
        conflicts: MutableList<String>,
    ): List<Pair<String, ContextManifest>> = declared.groupBy { it.second.name }.values.flatMap { declarations ->
        // By source, so the routes and errors they add are in one order whatever order the fragments come in: the class
        // path's in the build, the ServiceLoader's in the node (#6841).
        val entries = declarations.sortedBy { it.first }
        val owner = entries.firstOrNull { !it.second.routesOnly } ?: entries.first()
        // A context declared twice stays twice, so each declaration's conflicts are reported.
        val added = entries.filter { it !== owner && it.second.routesOnly }
        val others = entries.filter { it !== owner && !it.second.routesOnly }
        if (added.isEmpty()) return@flatMap listOf(owner) + others
        added.flatMap { it.second.errors }.filter { error -> owner.second.errors.any { it.code == error.code } }
            .forEach { conflicts += "error ${it.code} of context ${owner.second.name} is declared by more than one fragment" }
        val context = owner.second.copyWith(
            errors = owner.second.errors + added.flatMap { it.second.errors },
            routes = owner.second.routes + added.flatMap { it.second.routes },
            // One context of several declarations: a reader must understand what any of them requires.
            requires = ManifestFeatures.union(listOf(owner.second.requires) + added.map { it.second.requires }),
        )
        listOf((listOf(owner) + added).joinToString(" and ") { it.first } to context) + others
    }

    /**
     * The codes a service route refuses with that neither its context, every fragment's errors merged, nor the framework
     * declares: a `wow.` code is the framework's, whose table is [FrameworkErrors] in every Manifest.
     */
    private fun undeclaredRefusals(source: String, context: ContextManifest): List<String> {
        val codes = context.errors.map { it.code }.toSet()
        return context.routes.flatMap { route ->
            route.errors.filterNot { it in codes || it in FrameworkErrors.BY_CODE }.map {
                val owner = if (it.startsWith(FrameworkCodes.PREFIX)) "the framework" else "the context"
                "service route ${context.name}.${route.name} ($source) refuses with $it, which is not an error of $owner"
            }
        }
    }

    /** Whether this context, as a fragment declares it, only adds service routes (and their errors) to it. */
    private val ContextManifest.routesOnly: Boolean
        get() = routes.isNotEmpty() && aggregates.isEmpty() && subscriptions.isEmpty() && published.isEmpty() &&
            commands.isEmpty()

    /**
     * Within one context: a reserved name, subscriptions and error codes declared twice, and error codes that take the
     * framework's prefix. An aggregate declared twice in one context, like a context listed twice in one fragment, is
     * refused when the fragment is read ([ManifestTree.read]), as every fragment merged is.
     */
    private fun conflictsWithin(source: String, context: ContextManifest): List<String> = buildList {
        if (context.name == CommandRoutes.RESERVED_CONTEXT) {
            add("context ${context.name} of $source takes a name the framework reserves")
        }
        context.subscriptions.groupBy { it.name }.filterValues { it.size > 1 }.keys.forEach {
            add("subscription $it of context ${context.name} is declared twice in $source")
        }
        val memberNames = context.subscriptions.flatMap { subscription ->
            subscription.handlers.map { it.name to subscription.name }
        }
        val subscriptionNames = context.subscriptions.map { it.name }.toSet()
        memberNames.filter { (member, _) -> member in subscriptionNames }.forEach { (member, owner) ->
            add(
                "shared subscription $owner member $member of context ${context.name} conflicts with subscription $member in $source"
            )
        }
        memberNames.groupBy({ it.first }, { it.second }).filterValues { it.size > 1 }.forEach { (member, owners) ->
            add(
                "member handler $member of context ${context.name} is declared twice (${owners.joinToString(
                    " and "
                )}) in $source"
            )
        }
        context.aggregates.forEach { aggregate ->
            NameRules.reservedAggregateProblem(aggregate.name)?.let { problem ->
                add("aggregate ${context.name}.${aggregate.name} of $source $problem")
            }
            aggregate.queries.groupBy { it.model }.filterValues { it.size > 1 }.keys.forEach {
                add("query model $it of aggregate ${context.name}.${aggregate.name} is declared twice in $source")
            }
        }
        context.subscriptions.filter { it.isReceiptHandler && it.kind != SubscriptionKind.SAGA }.forEach {
            add("subscription ${it.name} of context ${context.name} in $source handles receipts but is a ${it.kind}")
        }
        addAll(publishedConflicts(source, context))
        addAll(jobConflicts(source, context))
        context.errors.groupBy { it.code }.filterValues { it.size > 1 }.keys.forEach {
            add("error $it of context ${context.name} is declared twice in $source")
        }
        context.routes.groupBy { it.name }.filterValues { it.size > 1 }.keys.forEach {
            add("service route $it of context ${context.name} is declared twice in $source")
        }
        context.errors.filter { it.code.startsWith(FrameworkCodes.PREFIX) }.forEach {
            add("error ${it.code} of context ${context.name} in $source takes the framework's prefix")
        }
    }

    /**
     * Parameter conflicts of [route]:
     * - a parameter listed more than once in one location (#9043);
     * - a template variable of [ServiceRouteManifest.route]'s path (plain `{day}`, regex-constrained `{kind:[a-z]+}`,
     *   or catch-all `{*rest}`) that no [RouteParameterManifest.Location.PATH] parameter of [route] declares (#8998,
     *   #9377), which would leave the OpenAPI document without a parameter for it;
     * - a [RouteParameterManifest.Location.PATH] parameter of [route] that [ServiceRouteManifest.route]'s path does
     *   not name (#9378), which would document a required path parameter on a path with no placeholder for it.
     *
     * The compiler refuses all three; a fragment written by an older one, or by hand, may hold them.
     */
    private fun parameterConflicts(
        source: String,
        context: ContextManifest,
        route: ServiceRouteManifest,
    ): List<String> {
        val where = "service route ${context.name}.${route.name} ($source)"
        val duplicates = route.parameters.groupBy { it.location to it.name }.filterValues { it.size > 1 }
            .map { (key, listed) ->
                val (location, name) = key
                val times = if (listed.size == 2) "twice" else "${listed.size} times"
                when (location) {
                    RouteParameterManifest.Location.PATH ->
                        "$where lists the path variable {$name} $times: a route lists each path variable once; rebuild " +
                            "the module that owns the route, or correct what wrote $source"
                    else ->
                        "$where lists the ${WireNames.of(location)} parameter $name $times: give each of its parameters " +
                            "its own @RouteQuery name and rebuild the module that owns the route, or correct what wrote " +
                            source
                }
            }
        val declaredPath = route.parameters
            .filter { it.location == RouteParameterManifest.Location.PATH }
            .mapTo(linkedSetOf()) { it.name }
        val variables = pathVariables(route.route.path)
        val variableSet = variables.toSet()
        val undeclared = variables
            .filter { it !in declaredPath }
            .map { variable ->
                "$where names the path variable {$variable} in ${route.route.method} ${route.route.path}, which no " +
                    "path parameter declares: declare a path parameter for {$variable} and rebuild the module that " +
                    "owns the route, or correct what wrote $source"
            }
        val unnamed = declaredPath
            .filter { it !in variableSet }
            .map { variable ->
                "$where lists the path parameter {$variable}, which the path ${route.route.method} " +
                    "${route.route.path} does not name: remove the path parameter for {$variable} or add " +
                    "{$variable} to the path and rebuild the module that owns the route, or correct what wrote $source"
            }
        return duplicates + undeclared + unnamed
    }

    /**
     * The path variable names declared in [path] in order of appearance, without duplicates: plain `{id}`,
     * regex-constrained `{kind:[a-z]+}` (including nested quantifiers such as `{year:[0-9]{4}}`), and catch-all
     * `{*rest}` each yield their variable name (`id`, `kind`, `year`, `rest`).
     */
    private fun pathVariables(path: String): List<String> {
        val names = linkedSetOf<String>()
        for (segment in path.split('/')) {
            var depth = 0
            var start = -1
            for (index in segment.indices) {
                when (segment[index]) {
                    '{' -> {
                        if (depth == 0) start = index + 1
                        depth++
                    }
                    '}' -> if (depth > 0 && --depth == 0) {
                        val name = segment.substring(start, index).removePrefix("*").substringBefore(':')
                        if (name.isNotEmpty()) names += name
                    }
                }
            }
        }
        return names.toList()
    }

    /** Jobs of one name that differ. */
    private fun jobConflicts(source: String, context: ContextManifest): List<String> = buildList {
        val jobs = context.subscriptions.mapNotNull { it.job }
        jobs.groupBy { it.name }.filterValues { it.distinct().size > 1 }.keys.forEach {
            add("job $it of context ${context.name} is declared twice, differently, in $source")
        }
    }

    /** A published stream of an aggregate the context does not declare, and an aggregate published twice. */
    private fun publishedConflicts(source: String, context: ContextManifest): List<String> = buildList {
        val aggregates = context.aggregates.map { it.name }.toSet()
        context.published.filter { it.aggregate !in aggregates }.forEach {
            add("context ${context.name} in $source publishes ${it.aggregate}, which is not one of its aggregates")
        }
        context.published.groupBy { it.aggregate }.filterValues { it.size > 1 }.keys.forEach {
            add("aggregate ${context.name}.$it is published twice in $source")
        }
    }

    /** Topics that more than one published stream is written to. */
    private fun topicConflicts(contexts: List<Pair<String, ContextManifest>>): List<String> =
        contexts.flatMap { (source, context) ->
            context.published.map { it.topic to "${context.name}.${it.aggregate} ($source)" }
        }.groupBy({ it.first }, { it.second }).filterValues { it.size > 1 }.map { (topic, owners) ->
            "topic $topic is published by ${owners.joinToString(" and ")}"
        }

    /**
     * Routes that more than one command or query model declares (a domain command's route equal to a system command's
     * among them), a domain command named or routed in the framework's reserved names, and a system command that is
     * not.
     */
    private fun routeConflicts(contexts: List<Pair<String, ContextManifest>>): List<String> {
        val commands = contexts.flatMap { (source, context) ->
            context.commands.map { Triple(it, context.name, source) } +
                context.aggregates.flatMap { aggregate ->
                    aggregate.commands.map { Triple(it, "${context.name}.${aggregate.name}", source) }
                }
        }
        val commandRoutes = commands.flatMap { (command, owner, source) ->
            command.routes.map { it to "$owner.${command.name} ($source)" }
        }
        val names = commandNamespaceConflicts(commands)
        val queryRoutes = contexts.flatMap { (source, context) ->
            context.aggregates.flatMap { aggregate ->
                aggregate.queries.flatMap { query ->
                    query.routes.map { it to "query ${context.name}.${aggregate.name}.${query.model} ($source)" }
                }
            }
        }
        val serviceRoutes = contexts.flatMap { (source, context) ->
            context.routes.map { it.route to "service route ${context.name}.${it.name} ($source)" }
        }
        val reserved = commands.filterNot { (command) -> command.system }.flatMap { (command, owner, source) ->
            command.routes.filter { CommandRoutes.isReserved(it.path.substringAfterLast('/')) }.map {
                "route ${it.method} ${it.path} of $owner.${command.name} ($source) ends in a segment the framework " +
                    "reserves"
            }
        }
        val shared = (commandRoutes + queryRoutes + serviceRoutes).groupBy { (route) -> matched(route) }
            .filterValues { it.size > 1 }
            .map { (_, declared) -> shared(declared) }
        return names + reserved + reservedServiceRoutes(contexts) + shared
    }

    /**
     * System-namespace conflicts for every command's name and aliases (#7912): a domain command never takes a system
     * name (`wow.*`), nor a system command a domain name, counting former names (`@Alias`) as names.
     */
    private fun commandNamespaceConflicts(commands: List<Triple<CommandManifest, String, String>>): List<String> =
        commands.flatMap { (command, owner, source) ->
            val prefix = CommandRoutes.SYSTEM_SEGMENT_PREFIX
            val own = command.name.startsWith(prefix).let { reservedName ->
                when {
                    command.system && !reservedName ->
                        "system command $owner.${command.name} of $source is not named in the system namespace ($prefix*)"

                    !command.system && reservedName ->
                        "command $owner.${command.name} of $source takes a name the framework reserves ($prefix*)"

                    else -> null
                }
            }
            val aliasConflicts = command.aliases.mapNotNull { alias ->
                val reservedAlias = alias.startsWith(prefix)
                when {
                    command.system && !reservedAlias ->
                        "system command $owner.${command.name} of $source has alias $alias not in the system " +
                            "namespace ($prefix*)"

                    !command.system && reservedAlias ->
                        "command $owner.${command.name} of $source has alias $alias in the namespace the framework " +
                            "reserves ($prefix*)"

                    else -> null
                }
            }
            listOfNotNull(own) + aliasConflicts
        }

    /**
     * The service routes whose path breaks the rule of where a route lies, every problem of each one:
     * - always, a route lies below its own context, `/<context>/<segment>…`;
     * - no segment of it is one the framework keeps for itself, and its first segment below the context is neither an
     *   aggregate's name nor, in a context with jobs, the job aggregate's;
     * - in a context with aggregates or jobs, its first segment below the context is a literal: it holds none of `{`,
     *   `*` and `?`, which the edge reads as a pattern (`{kind}`, `{*rest}`, `{kind:[a-z]+}`, `c{rest}`), since a
     *   request may fill a pattern there with an aggregate's or the jobs' name, whose routes the edge mounts first and
     *   may answer (#7523). The rule does not follow the edge's route table, so a route the framework adds later
     *   cannot begin to shadow a route that merged.
     */
    private fun reservedServiceRoutes(contexts: List<Pair<String, ContextManifest>>): List<String> =
        contexts.flatMap { (source, context) ->
            val jobs = listOfNotNull(CommandRoutes.JOBS.takeIf { context.commands.isNotEmpty() })
            val taken = context.aggregates.map { it.name } + jobs
            val below = "/${context.name}/"
            context.routes.flatMap { route ->
                val where = "service route ${context.name}.${route.name} ($source)"
                val path = "${route.route.method} ${route.route.path}"
                val rest = route.route.path.takeIf { it.startsWith(below) }?.removePrefix(below)?.takeIf { it.isNotEmpty() }
                    ?: return@flatMap listOf("$where does not lie below its context, $below…: $path")
                val segments = rest.split('/')
                val first = segments.first()
                listOfNotNull(
                    "$where takes a segment an aggregate, the jobs or the framework reserves: $path".takeIf {
                        first in taken || segments.any(CommandRoutes::isReserved)
                    },
                    (
                        "$where begins, below its context, with the pattern $first, which a request may fill with " +
                            "${taken.joinToString(" or ")}, whose routes may answer first: $path. Begin it with a " +
                            "literal segment of its own, such as $below<literal>/$rest"
                        ).takeIf { taken.isNotEmpty() && first.any { it in PATTERN } },
                )
            }
        }

    /**
     * The routes by id: each command's route with an id variable, and the longest the framework serves of each
     * aggregate, the trace of its state ([CommandRoutes.tracePath]).
     */
    private fun routesById(contexts: List<Pair<String, ContextManifest>>): List<LongRoute> =
        contexts.flatMap { (source, context) ->
            val jobs = context.commands.flatMap { command ->
                command.routes.mapNotNull { route ->
                    CommandRoutes.idVariable(route.path)?.let { variable ->
                        LongRoute(
                            route,
                            "${context.name}.${command.name} ($source)",
                            listOf("context" to context.name),
                            variable,
                        )
                    }
                }
            }
            jobs + context.aggregates.flatMap { aggregate ->
                val names = listOf("context" to context.name, "aggregate" to aggregate.name)
                val owner = "${context.name}.${aggregate.name}"
                val trace = RouteManifest("GET", CommandRoutes.tracePath(context.name, aggregate.name))
                aggregate.commands.flatMap { command ->
                    val named = if (command.system) names else names + ("command" to command.name)
                    command.routes.mapNotNull { route ->
                        CommandRoutes.idVariable(route.path)?.let { variable ->
                            LongRoute(route, "$owner.${command.name} ($source)", named, variable)
                        }
                    }
                } + LongRoute(trace, "the state read of $owner ($source)", names, "id")
            }
        }

    /**
     * The routes by id whose other segments take more than [AggregateIdLimits.MAX_ROUTE_REST] characters
     * percent-encoded, so that an id of [AggregateIdLimits.MAX_BYTES] bytes would make the path longer than a gateway
     * takes ([AggregateIdLimits.MAX_PATH_LENGTH]). Each names the longest of its names, the one to shorten.
     */
    private fun routeLengthConflicts(byId: List<LongRoute>): List<String> = byId.mapNotNull { long ->
        val rest = AggregateIdLimits.encodedLength(long.route.path.replace("{${long.variable}}", ""))
        if (rest <= AggregateIdLimits.MAX_ROUTE_REST) return@mapNotNull null
        val (kind, name) = long.names.maxBy { (_, name) -> AggregateIdLimits.encodedLength(name) }
        "route ${long.route.method} ${long.route.path} of ${long.owner} takes $rest characters percent-encoded " +
            "besides its id, more than the ${AggregateIdLimits.MAX_ROUTE_REST} a route by id may take of a " +
            "gateway's ${AggregateIdLimits.MAX_PATH_LENGTH}-character path: shorten the $kind $name, its longest name"
    }.distinct()

    /**
     * The segments of the routes by id, its id variable aside, longer than [AggregateIdLimits.MAX_LENGTH] characters
     * (UTF-16 code units, as a gateway counts a segment decoded), which a gateway refuses whatever the id. Each names
     * the segment's name: its context's, its aggregate's or its command's, or the segment itself where a hand-written
     * route spells none of them.
     */
    private fun segmentLengthConflicts(byId: List<LongRoute>): List<String> = byId.flatMap { long ->
        val placeholder = "{${long.variable}}"
        long.route.path.split('/').filter { it != placeholder && it.length > AggregateIdLimits.MAX_LENGTH }
            .map { segment ->
                val (kind, name) = long.names.firstOrNull { (_, name) ->
                    segment == name || segment == CommandRoutes.segment(name)
                } ?: ("segment" to segment)
                "route ${long.route.method} ${long.route.path} of ${long.owner} has a segment of ${segment.length} " +
                    "characters, more than the ${AggregateIdLimits.MAX_LENGTH} a gateway takes of one: shorten the " +
                    "$kind $name"
            }
    }.distinct()

    /** A route by id of [owner], and the names its path is made of that its owner may shorten, by kind. */
    private class LongRoute(
        val route: RouteManifest,
        val owner: String,
        val names: List<Pair<String, String>>,
        val variable: String,
    )

    /** The conflict of routes [declared] by their owners that match the same requests. */
    private fun shared(declared: List<Pair<RouteManifest, String>>): String {
        val routes = declared.map { (route) -> route }.distinct()
        if (routes.size == 1) {
            val route = routes.single()
            return "route ${route.method} ${route.path} is declared by ${declared.joinToString(" and ") { it.second }}"
        }
        return "routes ${routes.joinToString(" and ") { "${it.method} ${it.path}" }} match the same requests: " +
            "declared by ${declared.joinToString(" and ") { (route, owner) -> "$owner as ${route.path}" }}"
    }

    /**
     * What of [route] decides the requests it matches: its method and its template with each template variable's name
     * left out while keeping its match form, since `/shop/lookup/{id}` and `/shop/lookup/{key}` (#6284),
     * `/shop/entries/{kind:[a-z]+}` and `/shop/entries/{type:[a-z]+}` (including nested quantifiers such as
     * `{year:[0-9]{4}}`), and `/shop/entries/{*rest}` and `/shop/entries/{*tail}` (#9424) match the same paths.
     * Variables with different regex constraints stay distinct.
     */
    private fun matched(route: RouteManifest): Pair<String, String> =
        route.method to route.path.split('/').joinToString("/", transform = ::normalizeSegment)

    /**
     * [segment] with each template variable's name left out while keeping its match form: plain `{id}` becomes `{}`,
     * regex-constrained `{kind:[a-z]+}` (including nested quantifiers such as `{year:[0-9]{4}}`) becomes `{:[a-z]+}` /
     * `{:[0-9]{4}}`, and catch-all `{*rest}` becomes `{*}`. Literals and unmatched braces stay as written.
     */
    private fun normalizeSegment(segment: String): String {
        if ('{' !in segment) return segment
        val out = StringBuilder(segment.length)
        var depth = 0
        var start = -1
        for (index in segment.indices) {
            when (val ch = segment[index]) {
                '{' -> {
                    if (depth == 0) start = index + 1
                    depth++
                }
                '}' -> {
                    if (depth == 0) {
                        out.append(ch)
                    } else if (--depth == 0) {
                        out.append('{')
                        val body = segment.substring(start, index)
                        val colon = body.indexOf(':')
                        when {
                            body.startsWith("*") -> out.append('*')
                            colon >= 0 -> out.append(body, colon, body.length)
                        }
                        out.append('}')
                    }
                }
                else -> if (depth == 0) out.append(ch)
            }
        }
        if (depth > 0) {
            out.append(segment, start - 1, segment.length)
        }
        return out.toString()
    }

    /** A fragment's top-level errors that are not the framework's as [FrameworkErrors] defines them. */
    private fun frameworkErrorConflicts(fragment: ManifestFragment): List<String> =
        fragment.manifest.errors.filter { FrameworkErrors.BY_CODE[it.code] != it }.map {
            "error ${it.code} of ${fragment.source} is not the framework's; a context lists its domain's errors"
        }

    /** Full type names, names and former names, that more than one command (or event) declares. */
    private fun typeNameConflicts(
        contexts: List<Pair<String, ContextManifest>>,
        kind: String,
        names: (AggregateManifest) -> List<Pair<String, List<String>>>,
    ): List<String> {
        val declared = contexts.flatMap { (source, context) ->
            context.aggregates.flatMap { aggregate ->
                val type = "${context.name}.${aggregate.name}"
                names(aggregate).flatMap { (name, aliases) ->
                    (listOf(name) + aliases).map { fullName(type, it) to "$type.$name ($source)" }
                }
            }
        }
        return declared.groupBy({ it.first }, { it.second }).filterValues { it.size > 1 }.map { (name, owners) ->
            "$kind type $name is declared by ${owners.joinToString(" and ")}"
        }
    }

    private fun fullName(aggregateType: String, name: String): String =
        if ('.' in name) name else "$aggregateType.$name"
}

/** The fragments of a service contradict each other; [conflicts] lists every contradiction found. */
class ManifestConflictException @InternalWowApi constructor(val conflicts: List<String>) :
    IllegalStateException("The Manifest fragments conflict:\n" + conflicts.joinToString("\n") { "- $it" })
