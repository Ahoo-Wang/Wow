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

package me.ahoo.wow.compiler.model.manifest

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.compiler.model.aggregate.AfterBinding
import me.ahoo.wow.compiler.model.aggregate.AggregateBinding
import me.ahoo.wow.compiler.model.aggregate.CommandBinding
import me.ahoo.wow.compiler.model.aggregate.SourcingBinding
import me.ahoo.wow.compiler.model.route.RouteArgument
import me.ahoo.wow.compiler.model.route.ServiceRouteBinding
import me.ahoo.wow.compiler.model.subscription.CommandClass
import me.ahoo.wow.compiler.model.subscription.HandlerBinding
import me.ahoo.wow.compiler.model.subscription.Receipt
import me.ahoo.wow.compiler.model.subscription.SendsBinding
import me.ahoo.wow.compiler.model.subscription.SubscriptionBinding
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionHandlerManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SubscriptionStart
import me.ahoo.wow.manifest.SystemCommands

/**
 * The Manifest fragment of a module: the structure and the type list the model processor read,
 * with every schema left as a reference to `$defs` keyed by the JVM binary name of its class. `$defs` stays empty
 * and the state's fingerprint null: the build fills them in by introspecting the compiled classes with Jackson
 * (`wow-gradle-plugin`), since only Jackson knows the JSON its serializers write.
 *
 * Names follow the generated model: a command or an event is named by its `@Name`, or its class's
 * simple name. A command's routes follow from its name and whether it creates its aggregate ([CommandRoutes]).
 * The system commands are listed with their routes too ([SystemCommands]), after the domain's: an aggregate's
 * lifecycle commands its model handles ([AggregateBinding.lifecycle]) and, when it keeps snapshots, its snapshot
 * rebuild; a context's schedule job commands when a handler of it runs a job. The edge serves, and a client sends,
 * every command from these routes alone.
 *
 * What M6 adds:
 *
 * - an aggregate's `snapshot` and `queries`: snapshots enabled unless
 *   `@AggregateRoot(snapshot = false)` turns them off, the `snapshot` query only when they are, and `events`, each
 *   with its routes ([QueryRoutes]);
 * - the context's `published` streams: the state events of every aggregate whose
 *   `@AggregateRoot(published)` is not false, with its state unless `publishState` is false, on its `topic`, else
 *   on `wow.<context>.<aggregate>.state`, revealing its `DISPLAY` values when `revealsDisplay` is true;
 * - a subscription's `start`: what `@OnEvent(start)` declares, else the beginning for a
 *   projection or a handler of another context's stream, the end for a reactor or a saga of its own context's log;
 * - a saga's `derives`, of any of its handlers: the classes `@Sends(derives)` declares, else the commands its return
 *   type names (the subclasses of a sealed one; none for `Unit`), a command a module's aggregate decides by its full
 *   type name and any other by its class's schema reference;
 * - the source `@OnEvent(aggregates)` names, of this context or another;
 * - a saga's `@OnRejected` handlers as subscriptions with `rejected`, and its `@OnCommitted`
 *   handlers as subscriptions with `committed`; a handler of both receipts as one subscription with both;
 * - a saga's `schedules` and `calls`: the classes `@Sends(schedules)` and `@Sends(calls)` declare, by the same
 *   references as `derives`;
 *   a command of the module's context is derived, never called;
 * - a saga's `@OnSchedule` handlers as subscriptions of the context's job aggregate with their `job`.
 *
 * An aggregate's mounted commands (`@MountedCommand`) are among its commands, marked `mounted`, with
 * routes with and without an id and the `transformsTo` they declare.
 */
internal object ManifestFragmentBuilder {
    /** The system events' names, by Kotlin name. */
    private val SYSTEM_EVENT_NAMES: Map<String, String> =
        (Lifecycle.EVENTS + Schedules.EVENTS).entries.associate { (name, type) -> type.canonicalName to name }

    fun build(
        context: String,
        description: String?,
        aggregates: List<AggregateBinding>,
        subscriptions: List<SubscriptionBinding>,
        errors: List<ErrorManifest>,
        routes: List<ServiceRouteBinding> = emptyList(),
    ): Manifest {
        val commands = CommandNames(context, aggregates)
        val aggregateManifests = aggregates.map { aggregate(context, it, commands) }.sortedBy { it.name }
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    name = context,
                    description = description,
                    aggregates = aggregateManifests,
                    subscriptions = subscriptions.flatMap { subscriptions(context, it, aggregates, commands) }
                        .sortedBy { it.name },
                    published = aggregates.filter { it.publication.published }.map {
                        PublishedManifest(
                            it.aggregateName,
                            it.publication.topic ?: PublishedManifest.defaultTopic(context, it.aggregateName),
                            it.publication.includeState,
                            revealsDisplay = it.publication.revealsDisplay,
                        )
                    }.sortedBy { it.aggregate },
                    errors = errors.sortedBy { it.code },
                    commands = if (subscriptions.any { binding -> binding.handlers.any { it.job != null } }) {
                        SystemCommands.jobs(context)
                    } else {
                        emptyList()
                    },
                    routes = routes.map { serviceRoute(context, it) }.sortedBy { it.name },
                ),
            ),
        )
    }

    /** A `@ServiceRoute` as its context lists it: its route below the context, its parameters and its schemas. */
    private fun serviceRoute(context: String, route: ServiceRouteBinding): ServiceRouteManifest = ServiceRouteManifest(
        name = route.name,
        route = RouteManifest(route.method.name, "/$context/${route.path}"),
        parameters = route.arguments.mapNotNull { argument ->
            when (argument) {
                is RouteArgument.Path -> RouteParameterManifest(
                    argument.name,
                    RouteParameterManifest.Location.PATH,
                    route.parameterSchemas.getValue("path:${argument.name}"),
                )
                is RouteArgument.Query -> RouteParameterManifest(
                    argument.name,
                    RouteParameterManifest.Location.QUERY,
                    route.parameterSchemas.getValue("query:${argument.name}"),
                    required = argument.required,
                )
                else -> null
            }
        },
        request = route.request,
        response = route.response,
        responseOptional = route.responseOptional,
        errors = route.errors.sorted(),
        description = route.description,
        deprecated = route.deprecated,
    )

    /**
     * What the fragment of [context] cannot say: two [aggregates] whose storage parts are one
     * ([NameRules.storageClashes]); of [subscriptions], two handlers declaring one `@OnSchedule` job with different
     * rules, an `@OnEvent(aggregates)` of [context] that is not an aggregate of the module whose state the handler
     * takes, and a command of [context] a saga's handler calls.
     */
    fun problems(
        context: String,
        aggregates: List<AggregateBinding>,
        subscriptions: List<SubscriptionBinding>,
    ): List<String> {
        val commands = CommandNames(context, aggregates)
        val clashes = NameRules.storageClashes(aggregates.map { it.aggregateName }).map { (name, other) ->
            "aggregate $context.$name ${NameRules.storageClashProblem(name, "$context.$other")}"
        }
        return clashes + jobConflicts(subscriptions) + subscriptions.flatMap { binding ->
            binding.handlers.flatMap { handler ->
                val where = "handler ${handler.subscription} of ${binding.processor}"
                val local = handler.aggregates.takeIf { handler.sourceContext == context }.orEmpty()
                local.map { it.substringAfter('.') }.mapNotNull { name ->
                    val aggregate = aggregates.firstOrNull { it.aggregateName == name }
                    when {
                        aggregate == null ->
                            "$where reads $context.$name, which is not an aggregate of this module"

                        handler.state != null && aggregate.state != handler.state ->
                            "$where reads $context.$name, whose state is ${aggregate.state}, not ${handler.state}"

                        else -> null
                    }
                } + if (handler.members.isNotEmpty()) {
                    handler.members.flatMap { member ->
                        ownCalls("handler ${member.subscription} of ${binding.processor}", member.sends, commands)
                    }
                } else {
                    ownCalls(where, handler.sends, commands)
                }
            } + (binding.rejections + binding.commits).flatMap { handler ->
                ownCalls("handler ${handler.subscription} of ${binding.processor}", handler.sends, commands)
            }.distinct()
        }
    }

    /** Two processors of one module declaring one `@OnSchedule` job name with different rules (#10015). */
    private fun jobConflicts(subscriptions: List<SubscriptionBinding>): List<String> {
        val entries = subscriptions.flatMap { binding ->
            binding.handlers.mapNotNull { handler ->
                handler.job?.let { job -> Triple(binding.processor, "${binding.processor}.${handler.function}", job) }
            }
        }
        return entries.groupBy { it.third.name }
            .filterValues { group ->
                group.map { it.first }.distinct().size > 1 && group.map { it.third }.distinct().size > 1
            }
            .map { (name, group) ->
                val handlers = group.map { it.second }.distinct().sorted().joinToString(" and ")
                "handlers $handlers declare the job $name with different rules: a job has one rule"
            }
    }

    /** A command of this context a handler's `@Sends(calls)` names: the saga derives it instead. */
    private fun ownCalls(where: String, sends: SendsBinding, commands: CommandNames): List<String> =
        sends.calls.mapNotNull { commands.nameOf(it.binary) }.map {
            "$where calls $it, a command of its own context: derive it (return it) instead of calling it"
        }

    private fun aggregate(context: String, binding: AggregateBinding, commands: CommandNames): AggregateManifest {
        // System events (lifecycle, schedule) every model knows: omitted from `events`, named by SYSTEM_EVENT_NAMES in `produces`.
        val domainSourcing = binding.sourcing.filterNot { it.event in SYSTEM_EVENT_NAMES }
        val eventNames = domainSourcing.associate { it.event to (it.eventName ?: simpleName(it.type)) }
        val snapshot = SnapshotManifest(enabled = binding.snapshot, stateRevision = binding.stateRevision)
        return AggregateManifest(
            name = binding.aggregateName,
            description = binding.description,
            state = StateManifest(Manifest.schemaRef(binding.stateType)),
            snapshot = snapshot,
            commands = (
                binding.commands.map { command ->
                    val name = command.commandName ?: simpleName(command.type)
                    val creation = Creation.valueOf(command.creation)
                    CommandManifest(
                        name = name,
                        aliases = command.aliases,
                        schema = Manifest.schemaRef(command.type),
                        creation = creation,
                        produces = produces(command, binding.afters, eventNames),
                        routes = routesOf(context, binding, command, name),
                        description = command.description,
                        idProperty = command.aggregateId?.json,
                        internal = command.internal,
                        occurredAtProperty = command.occurredAt?.json,
                    )
                } + binding.mounted.map { mounted ->
                    val name = mounted.commandName ?: simpleName(mounted.type)
                    CommandManifest(
                        name = name,
                        aliases = mounted.aliases,
                        schema = Manifest.schemaRef(mounted.type),
                        routes = CommandRoutes.of(context, binding.aggregateName, name, Creation.NONE, unaddressed = true),
                        mounted = true,
                        transformsTo = mounted.transformsTo.map(commands::referenceOf).distinct().sorted()
                            .ifEmpty { null },
                        description = mounted.description,
                        internal = mounted.internal,
                    )
                }
                ).sortedBy { it.name } + systemCommands(context, binding),
            events = eventsOf(domainSourcing, eventNames),
            queries = QueryRoutes.queries(context, binding.aggregateName, snapshot.enabled),
            schedules = binding.commands.flatMap { it.schedules }.map(commands::referenceOf).distinct().sorted()
                .ifEmpty { null },
            ownership = Ownership.valueOf(binding.ownership),
            retired = binding.retiredEvents.sorted(),
            idSource = AggregateIdSource.valueOf(binding.idSource),
            access = binding.access.map {
                AccessAttributeManifest(it.name, AccessAttributeManifest.Type.valueOf(it.type), it.multiple)
            },
        )
    }

    /** The domain events [sourcing] names by [eventNames], sorted by name. */
    private fun eventsOf(sourcing: List<SourcingBinding>, eventNames: Map<String, String>): List<EventManifest> =
        sourcing.map {
            EventManifest(
                name = eventNames.getValue(it.event),
                aliases = it.aliases,
                revision = it.revision,
                schema = Manifest.schemaRef(it.type),
                description = it.description,
            )
        }.sortedBy { it.name }

    /**
     * The earliest revision a typed consumer of another context reads of each event of [aggregates] whose class comes
     * from a dependency, the api module such a consumer depends on too ([SourcingBinding.fromDependency]), keyed
     * `context.aggregate.Event` ([Manifest.EVENT_UPGRADES_DIRECTORY]): the start of the longest run of the `@Upgrade`
     * functions its class carries ([SourcingBinding.travelling]) that ends at its revision, as the consumer's runtime
     * reads it (`PeerUpgrades.floor`), the revision itself with none. An event whose class this module compiles is left
     * out: no consumer of another context takes its class (#7644).
     */
    fun upgradeFloors(context: String, aggregates: List<AggregateBinding>): Map<String, Int> =
        aggregates.flatMap { binding ->
            binding.sourcing.filter { it.fromDependency && it.event !in SYSTEM_EVENT_NAMES }.map { event ->
                val from = event.travelling.filter { it.event == event.event }.map { it.from }.toSet()
                val floor = generateSequence(event.revision) { (it - 1).takeIf { earlier -> earlier in from } }.last()
                "$context.${binding.aggregateName}.${event.eventName ?: simpleName(event.type)}" to floor
            }
        }.toMap(sortedMapOf())

    /**
     * The routes of [command], named [name], of [binding]: by its id and, for one that may create its aggregate or is
     * unaddressed, by no id; every command of an aggregate whose id is its owner's also by no id, the caller's own; one
     * whose body holds its aggregate's id by no id alone.
     */
    private fun routesOf(context: String, binding: AggregateBinding, command: CommandBinding, name: String) =
        if (command.aggregateId != null) {
            listOf(CommandRoutes.unaddressed(context, binding.aggregateName, name))
        } else {
            val unaddressed = command.unaddressed || binding.ownsById
            CommandRoutes.of(context, binding.aggregateName, name, Creation.valueOf(command.creation), unaddressed)
        }

    /** The system commands of [binding]: its lifecycle commands, then its snapshot rebuild when it keeps snapshots. */
    private fun systemCommands(context: String, binding: AggregateBinding): List<CommandManifest> =
        binding.lifecycle.map { SystemCommands.lifecycle(context, binding.aggregateName, it, binding.ownsById) } +
            listOfNotNull(SystemCommands.rebuild(context, binding.aggregateName).takeIf { binding.snapshot })

    /**
     * The events [command] can produce: what its function yields and what the after hooks that run after it yield,
     * by event name; null when one of them does not say, or yields a class that is not an event of the aggregate.
     */
    private fun produces(
        command: CommandBinding,
        afters: List<AfterBinding>,
        eventNames: Map<String, String>,
    ): List<String>? {
        val yields = listOf(command.yields) + afters.filter { it.appliesTo(command.command) }.map { it.yields }
        val classes = yields.flatMap { it ?: return null }.distinct()
        // A system event a command composes is listed by its system name.
        return classes.map { eventNames[it] ?: SYSTEM_EVENT_NAMES[it] ?: return null }.distinct().sorted()
    }

    /**
     * Each handler of [binding] is a subscription, and so is each of its `@OnRejected` and
     * `@OnCommitted` handlers.
     */
    private fun subscriptions(
        context: String,
        binding: SubscriptionBinding,
        aggregates: List<AggregateBinding>,
        commands: CommandNames,
    ): List<SubscriptionManifest> {
        // A processor without exactly one kind is a problem, and a model with problems gets no fragment.
        val (kind, functionKind) = KINDS.getValue(requireNotNull(binding.kind))
        val handlers = binding.handlers.map { handler ->
            if (handler.members.isNotEmpty()) {
                sharedSubscriptionManifest(context, binding, handler, kind, functionKind, aggregates, commands)
            } else {
                SubscriptionManifest(
                    name = handler.subscription,
                    kind = kind,
                    source = source(context, handler, aggregates),
                    function = FunctionManifest(functionKind, context, binding.name, handler.function),
                    derives = references(handler.sends.derives, commands).takeIf { kind == SubscriptionKind.SAGA },
                    start = SubscriptionStart.valueOf(handler.startIn(context, requireNotNull(binding.kind))),
                    schedules = references(handler.sends.schedules, commands).ifEmpty { null },
                    calls = references(handler.sends.calls, commands).ifEmpty { null },
                    retry = handler.retry?.manifest(),
                    job = handler.job?.manifest(),
                )
            }
        }
        // A handler of both receipts, bound on both paths, is one subscription that takes both.
        val receipts = (binding.rejections + binding.commits).groupBy { it.subscription }.map { (name, paths) ->
            val handler = paths.first()
            val rejected = paths.firstOrNull { it.receipt == Receipt.REJECTED }
            val committed = paths.firstOrNull { it.receipt == Receipt.COMMITTED }
            SubscriptionManifest(
                name = name,
                kind = kind,
                source = SubscriptionSource(),
                function = FunctionManifest(functionKind, context, binding.name, handler.function),
                derives = references(handler.sends.derives, commands),
                rejected = rejected?.let { listOfNotNull(it.command?.let(commands::referenceOf)) },
                schedules = references(handler.sends.schedules, commands).ifEmpty { null },
                committed = committed?.let { listOfNotNull(it.command?.let(commands::referenceOf)) },
                calls = references(handler.sends.calls, commands).ifEmpty { null },
            )
        }
        return handlers + receipts
    }

    private fun sharedSubscriptionManifest(
        context: String,
        binding: SubscriptionBinding,
        handler: HandlerBinding,
        kind: SubscriptionKind,
        functionKind: FunctionKind,
        aggregates: List<AggregateBinding>,
        commands: CommandNames,
    ): SubscriptionManifest {
        val memberSources = handler.members.map { it to source(context, it, aggregates) }
        val first = memberSources.first().second
        val mergedSource = SubscriptionSource(
            context = first.context,
            aggregates = first.aggregates,
            events = memberSources.flatMap { it.second.events }.distinct().sorted(),
            nullableState = first.nullableState,
            eventSchemas = memberSources.flatMap { it.second.eventSchemas }.distinct().sorted(),
        )
        return SubscriptionManifest(
            name = handler.subscription,
            kind = kind,
            source = mergedSource,
            function = FunctionManifest(functionKind, context, binding.name, handler.function),
            derives = references(handler.sends.derives, commands),
            start = SubscriptionStart.valueOf(handler.startIn(context, requireNotNull(binding.kind))),
            schedules = references(handler.sends.schedules, commands).ifEmpty { null },
            calls = references(handler.sends.calls, commands).ifEmpty { null },
            retry = handler.retry?.manifest(),
            handlers = memberSources.map { (member, memberSource) ->
                SubscriptionHandlerManifest(
                    name = member.subscription,
                    events = memberSource.events,
                    derives = references(member.sends.derives, commands),
                    schedules = references(member.sends.schedules, commands).ifEmpty { null },
                    calls = references(member.sends.calls, commands).ifEmpty { null },
                )
            },
        )
    }

    /**
     * What [handler] reads: the aggregates `@OnEvent(aggregates)` names, of this context or another, else the module's
     * aggregate whose state it takes; nothing it can name for another state type. And whether its state is nullable.
     */
    private fun source(
        context: String,
        handler: HandlerBinding,
        aggregates: List<AggregateBinding>,
    ): SubscriptionSource {
        val nullable = handler.nullableState
        if (handler.job != null) {
            // A job's handler reads the context's built-in job aggregate.
            return SubscriptionSource(context, listOf(ScheduleJobs.AGGREGATE))
        }
        if (handler.aggregates.isNotEmpty()) {
            return SubscriptionSource(
                handler.sourceContext,
                handler.aggregates.map { it.substringAfter('.') },
                events = handler.event?.names.orEmpty(),
                nullableState = nullable,
            )
        }
        handler.event?.peerEvents?.takeIf { it.isNotEmpty() }?.let { peerEvents ->
            return SubscriptionSource(
                events = handler.event.names,
                nullableState = nullable,
                eventSchemas = peerEvents.map(Manifest::schemaRef),
            )
        }
        val matching = aggregates.filter { it.state == handler.state }
        if (matching.isEmpty()) {
            return SubscriptionSource(nullableState = nullable)
        }
        // A handler of each event of a type reads only the streams with one of those events.
        val events = handler.event?.events.orEmpty().let { types ->
            matching.flatMap { aggregate ->
                aggregate.sourcing.filter { it.type in types }
                    .map { SYSTEM_EVENT_NAMES[it.event] ?: it.eventName ?: simpleName(it.type) }
            }.distinct().sorted()
        }
        val names = matching.map { it.aggregateName }.distinct().sorted()
        return SubscriptionSource(context, names, events = events, nullableState = nullable)
    }

    /** How the Manifest refers to each command of [classes], once each, in order. */
    private fun references(classes: List<CommandClass>, commands: CommandNames): List<String> =
        classes.map { commands.referenceOf(it.binary) }.distinct().sorted()

    /**
     * The full type names of the commands the module's aggregates decide, by their classes' binary names: a class two
     * aggregates decide has none.
     */
    private class CommandNames(context: String, aggregates: List<AggregateBinding>) {
        private val names: Map<String, String> = aggregates.flatMap { aggregate ->
            aggregate.commands.map {
                it.type to "$context.${aggregate.aggregateName}.${it.commandName ?: simpleName(it.type)}"
            }
        }.groupBy({ it.first }, { it.second }).mapNotNull { (type, names) -> names.singleOrNull()?.let { type to it } }
            .toMap()

        /** The full type name of the command class [type], when an aggregate of the module decides it. */
        fun nameOf(type: String): String? = names[type]

        /** The command class [type] as the Manifest refers to it: its full type name, else its schema reference. */
        fun referenceOf(type: String): String = nameOf(type) ?: Manifest.schemaRef(type)
    }

    private val KINDS = mapOf(
        "PROJECT" to (SubscriptionKind.PROJECTION to FunctionKind.PROJECT),
        "REACT" to (SubscriptionKind.REACTOR to FunctionKind.REACT),
        "SAGA" to (SubscriptionKind.SAGA to FunctionKind.SAGA),
    )

    /** What `Class.getSimpleName` gives for the binary name [type], as the kernel names a type by default. */
    private fun simpleName(type: String): String = type.substringAfterLast('.').substringAfterLast('$')
}
