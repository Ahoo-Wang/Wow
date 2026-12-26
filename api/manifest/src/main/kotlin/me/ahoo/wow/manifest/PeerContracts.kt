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

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The peer contracts of a context: what another service needs to know of a context to send it
 * commands, read its published streams and follow a wait chain through it, carried by the jar of the context's api
 * module, so a service that depends on that api knows the context with no configuration.
 *
 * A contract is a [Manifest] without a service: the domain module's completed fragment filtered by [contractOf] (the
 * Gradle plugin's `generateWowContract`), and the contracts of the api's contexts merged into one by [assemble] (its
 * `assembleWowContract`, in the api module). Each jar holds one, at [RESOURCE], which a reader finds on a class path
 * with `ClassLoader.getResources(RESOURCE)`, one URL per jar or directory: no directory is listed.
 *
 * A shaded (uber) jar that merges its libraries' entries into one keeps only one [RESOURCE] unless it merges the files:
 * one JSON object whose `contexts` are those of every file and whose `$defs`, `errors` and `requires` are their union
 * (each context and aggregate keeping its own `requires`); and one
 * [STATE_VIEWS_RESOURCE], whose files it concatenates. An executable Spring Boot jar keeps each library jar whole and
 * needs nothing.
 */
object PeerContracts {
    /** Where a jar carries the contract of the contexts of its api module. */
    const val RESOURCE: String = "META-INF/wow/contract.json"

    /**
     * Where a contract jar lists the `<State>View`s generated from its contract ([viewsOf]), beside [RESOURCE]: its
     * format's mark ([STATE_VIEWS_MARK]) on the first line, then one binary name a line, sorted, written by the task
     * that generates the views, so a view is listed exactly when its class is in the jar. Each view's `@StateView`
     * names the aggregate it views. It is not part of the Manifest, which every language reads: only a JVM consumer
     * can load a view (#6550's rule). A reader takes every such resource on its class path, refuses one whose first
     * line is not the mark or that holds another mark (a line starting with `#`, which no binary name does), and
     * ignores blank lines, the mark repeated (a shaded jar's concatenated lists carry one each) and a name listed
     * twice.
     */
    @InternalWowApi
    const val STATE_VIEWS_RESOURCE: String = "META-INF/wow/state-views.txt"

    /** The first line of a [STATE_VIEWS_RESOURCE], its format: 1, the one this version writes and reads. */
    @InternalWowApi
    const val STATE_VIEWS_MARK: String = "#format 1"

    /**
     * The contract of the contexts of [fragments], the completed Manifest fragments of a domain module: per context its
     * name, description, aggregates (state, snapshot, ownership, query models, the commands no edge mounts with their
     * names, aliases, schemas, creation and produced events, and the events), subscriptions (kind, source, function,
     * and the commands they derive, call, handle the rejections of and the commits of: what a wait chain follows), published
     * streams and errors; the framework's errors; and the `$defs` these refer to, transitively. Routes, schedules,
     * retries and jobs are left out. The service is the one [service] names, the one that hosts the contexts, which a
     * peer finds by its name: its name alone, none when not given. The markers a reader must understand are kept where
     * they stand: each context's and aggregate's its own, and the contract's those of the fragments it keeps a context
     * of ([ManifestFeatures.union]).
     *
     * The state schema is a peer's compile-time API (the api module's generated query fields come from
     * it), except that of an aggregate whose stream is published without its state (`@AggregateRoot(publishState =
     * false)`): its state stays a reference whose definition is `{"type": "object"}`, an object of
     * undisclosed structure, unless a command or an event of the contract refers to the same class.
     *
     * Every command a subscription refers to (`derives`, `calls`, `rejected`, `committed`, and shared subscription
     * handlers' `derives` and `calls`) by its class's schema reference (`#/$defs/<key>`) is named by its wire name
     * ([CommandReferences]) wherever [fragments], the peer contracts [peers] or [systemCommands] decide it, and schemas
     * held only by rewritten references leave `$defs`; a command no contract at hand decides, or a class several
     * commands share, stays a schema reference with its schema so no reference dangles (#9260).
     */
    @InternalWowApi
    fun contractOf(
        fragments: List<Manifest>,
        service: String? = null,
        peers: List<Manifest> = emptyList(),
        systemCommands: Map<String, String> = emptyMap(),
    ): Manifest {
        val contexts = fragments.flatMap { it.contexts }.sortedBy { it.name }.map(::contractOf)
        val conflicts = mutableListOf<String>()
        val defs = SchemaEquivalence.mergeDefs(
            fragments.mapIndexed { index, fragment -> ManifestFragment("fragment[$index]", fragment) },
        ) { key, previous, current ->
            conflicts += "schema $key of ${current.source} differs from ${previous.source}"
        }
        check(conflicts.isEmpty()) {
            "Cannot build peer contract: ${conflicts.joinToString("; ")}."
        }
        val errors = fragments.flatMap { it.errors }.distinctBy { it.code }
        val base = Manifest(
            service = service?.takeIf { it.isNotBlank() }?.let { ServiceInfo(it) },
            contexts = contexts,
            errors = errors,
            // The markers of the fragments it keeps a context of; each context and aggregate keeps its own.
            requires = ManifestFeatures.union(fragments.filter { it.contexts.isNotEmpty() }.map { it.requires }),
            defs = defs,
        )
        val contract = CommandReferences(listOf(base) + peers, systemCommands).resolve(base)
        val withheld = contract.contexts.flatMap(::withheldStates)
        // Each withheld state once: a command or an event may refer to the same class.
        val refs = contract.schemaRefs.toMutableList().apply { withheld.forEach { remove(it) } }
        val reached = referenced(refs, contract.defs)
        val opaque = withheld.map(Manifest::schemaKey).filterNot { it in reached }.associateWith { WITHHELD_STATE }
        return contract.copyWith(defs = (reached + opaque).toSortedMap())
    }

    /** The state references of [context]'s aggregates whose streams are published without their states. */
    private fun withheldStates(context: ContextManifest): List<String> {
        val stateless = context.published.filterNot { it.includeState }.map { it.aggregate }.toSet()
        return context.aggregates.filter { it.name in stateless }.map { it.state.schema }
    }

    /**
     * The definition a contract gives the state of an aggregate published without its state ([contractOf]): an object,
     * with no structure a peer could compile against.
     */
    private val WITHHELD_STATE: Map<String, Any?> = mapOf("type" to "object")

    /**
     * [context] as its contract carries it: a copy, so a field added later is carried unless it is withheld here,
     * explicitly. The commands keep their routes, the system commands' included: a peer's client sends a command to
     * the route its contract lists. Withheld: the query models' routes, the mounted commands and what a command
     * transforms to (the serving node's edge), the schedules and retired names of an aggregate (its node's own), and a
     * subscription's start, schedules, retry and job (how its node runs it).
     */
    private fun contractOf(context: ContextManifest): ContextManifest = context.copyWith(
        aggregates = context.aggregates.map { aggregate ->
            aggregate.copyWith(
                queries = aggregate.queries.map { it.copyWith(routes = emptyList()) },
                commands = aggregate.commands.filterNot { it.mounted }.map { it.copyWith(transformsTo = null) },
                schedules = null,
                retired = emptyList(),
            )
        },
        subscriptions = context.subscriptions.map {
            it.copyWith(
                start = null,
                schedules = null,
                retry = null,
                job = null,
                handlers = it.handlers.map { handler -> handler.copyWith(schedules = null) },
            )
        },
    )

    /** The [defs] the schema references [refs] point to, and those their subschemas refer to, by key (#7798). */
    internal fun referenced(refs: List<String>, defs: Map<String, Any?>): Map<String, Any?> =
        SchemaWalk.reachable(refs.filter(Manifest::isSchemaRef).map(Manifest::schemaKey), defs)

    /**
     * The definitions of [before] kept for [after]: every definition reachable from [after]'s [Manifest.schemaRefs]
     * together with every unreferenced definition of [before] (not reached by [before]'s [Manifest.schemaRefs]) and
     * everything those definitions transitively reference, so resolving a reference never leaves a kept definition
     * dangling (#7798).
     */
    internal fun pruneUnusedDefs(before: Manifest, after: Manifest): Map<String, Any?> {
        val held = referenced(before.schemaRefs, before.defs).keys
        val unheld = (before.defs.keys - held).map(Manifest::schemaRef)
        return referenced(after.schemaRefs + unheld, before.defs)
    }

    /**
     * The `<State>View` of each state of [context] an api module generates, by aggregate name: the binary name
     * `<package>.<State>View`, its package the one the aggregate's command and event classes share, else the context's
     * [contractPackage] (`wow { contractPackage }` of its domain module), its name the state class's simple name
     * followed by `View` (from its `x-wow-class` in [defs]). A state the contract withholds (its stream
     * published without it) has none, nor has a state of no field.
     *
     * @throws IllegalStateException when two aggregates share a state, or two states would have one view name: a
     *   view is of one aggregate.
     */
    @InternalWowApi
    fun viewsOf(context: ContextManifest, defs: Map<String, Any?>, contractPackage: String): Map<String, String> =
        viewsOf(context, Schemas(defs), contractPackage)

    /** Typed-schema overload of [viewsOf]. */
    @InternalWowApi
    fun viewsOf(context: ContextManifest, schemas: Schemas, contractPackage: String): Map<String, String> {
        val withheld = context.published.filterNot { it.includeState }.map { it.aggregate }.toSet()
        val viewed = context.aggregates.filter { aggregate ->
            val state = Manifest.schemaKey(aggregate.state.schema)
            aggregate.name !in withheld && schemas[state]?.let { hasFields(it, setOf(state)) } == true
        }
        val names = mutableMapOf<String, String>()
        return viewed.groupBy { aggregate ->
            val state = Manifest.schemaKey(aggregate.state.schema)
            checkNotNull(schemas.classNameOf(state)) {
                "The state schema $state of ${context.name}.${aggregate.name} carries no $CLASS_KEYWORD."
            }
        }.entries.associate { (stateClass, aggregates) ->
            check(aggregates.size == 1) {
                "The aggregates ${aggregates.joinToString { "${context.name}.${it.name}" }} share the state " +
                    "$stateClass, which a state view cannot name: give each aggregate a state class of its own."
            }
            val aggregate = aggregates.single()
            val pkg = packageOf(classesOf(aggregate, schemas)).ifEmpty { contractPackage }
            val simple = stateClass.substringAfterLast('.').substringAfterLast('$')
            val view = if (pkg.isEmpty()) "${simple}View" else "$pkg.${simple}View"
            names.put(view, stateClass)?.let { other ->
                error(
                    "The states $other and $stateClass of the context ${context.name} would both be viewed as $view: " +
                        "rename one of them."
                )
            }
            aggregate.name to view
        }
    }

    /**
     * The package of [context]'s generated `<Context>Contract` among [contractPackages], by context name: what its
     * domain module's `wow { contractPackage }` sets, which the domain module's build refuses to leave unset.
     *
     * @throws IllegalStateException when it has none: its domain module was built by another version of the plugin.
     */
    @InternalWowApi
    fun contractPackageOf(context: ContextManifest, contractPackages: Map<String, String>): String =
        checkNotNull(contractPackages[context.name]) {
            "The context ${context.name} has no contract package: build its domain module with this version of the " +
                "Wow Gradle plugin, which writes its wow { contractPackage } beside its contract."
        }

    /** The package the binary names [classes] share: the longest common one, empty when they share none. */
    @InternalWowApi
    fun packageOf(classes: List<String>): String {
        val packages = classes.map { it.substringBeforeLast('.', "").split('.').filter(String::isNotEmpty) }
        val common = packages.reduceOrNull { shared, next ->
            shared.zip(next).takeWhile { it.first == it.second }.map { it.first }
        }
        return common.orEmpty().joinToString(".")
    }

    private fun classesOf(aggregate: AggregateManifest, schemas: Schemas): List<String> =
        (aggregate.domainCommands.map { it.schema } + aggregate.events.map { it.schema })
            .mapNotNull(schemas::classNameAt)

    /**
     * Whether [schema] declares any field, directly, through a `$ref`, or in any `allOf` part (matching how the state
     * view generator reads properties, #9010, #9011); definitions already in [seen] are not entered again.
     */
    private fun hasFields(schema: Schema, seen: Set<String>): Boolean {
        if (schema.properties.isNotEmpty()) return true
        val ref = schema.refKey
        if (ref != null && ref !in seen && schema.owner[ref]?.let { hasFields(it, seen + ref) } == true) return true
        return schema.parts.any { hasFields(it, seen) }
    }

    /** The binary names (`x-wow-class` in [schemas]) of the classes of [context]'s commands and events. */
    @InternalWowApi
    fun classesOf(
        context: ContextManifest,
        schemas: Schemas,
    ): List<String> = context.aggregates.flatMap { aggregate ->
        classesOf(aggregate, schemas)
    }.distinct()

    /** The binary names (`x-wow-class` in [defs]) of the classes of [context]'s commands and events. */
    @InternalWowApi
    fun classesOf(
        context: ContextManifest,
        defs: Map<String, Any?>,
    ): List<String> = classesOf(context, Schemas(defs))

    /**
     * The contract the api module [owner] carries: of the contexts of the domain modules' [contracts], those whose
     * command and event classes are its own ([owns], by binary name). A context with none of its classes is another
     * api module's, and is left out; a context with some of them and not others fails, as does a context two
     * contracts declare. Null when no context is the api module's. Each context and aggregate keeps its markers
     * (`requires`), and the contract's are those of the contracts it keeps a context of. Any remaining command schema
     * references decided by the assembled contexts or [systemCommands] are rewritten to their wire names
     * ([CommandReferences]), pruning schemas only those references held (#9260).
     *
     * @throws IllegalStateException listing every problem.
     */
    @InternalWowApi
    fun assemble(
        owner: String,
        contracts: List<ManifestFragment>,
        systemCommands: Map<String, String>,
        owns: (String) -> Boolean,
    ): Manifest? {
        val problems = mutableListOf<String>()
        val kept = contracts.flatMap { contract ->
            contract.manifest.contexts.mapNotNull { context ->
                val classes = classesOf(context, contract.manifest.schemas)
                val foreign = classes.filterNot(owns)
                when {
                    foreign.isEmpty() -> contract to context
                    foreign.size == classes.size -> null
                    else -> {
                        problems += "context ${context.name} of ${contract.source} has classes that are not in $owner: " +
                            "${foreign.joinToString()}; a context's commands and events are in its api module"
                        null
                    }
                }
            }
        }
        kept.groupBy({ it.second.name }, { it.first.source }).forEach { (context, sources) ->
            if (sources.size > 1) {
                problems += "context $context of $owner is declared by ${sources.joinToString(" and ")}"
            }
        }
        val defs = SchemaEquivalence.mergeDefs(kept.map { it.first }.distinct()) { key, _, current ->
            problems += "schema $key of ${current.source} differs from that of another contract of $owner"
        }
        val services = kept.map { it.first }.distinct().mapNotNull { contract ->
            contract.manifest.service?.name?.let { it to contract.source }
        }
        if (services.map { it.first }.distinct().size > 1) {
            problems += "the contracts of $owner name different services: " +
                services.joinToString { (service, source) -> "$service ($source)" } +
                "; the contexts of one api module are hosted by one service"
        }
        check(problems.isEmpty()) {
            "The contract of $owner cannot be assembled:\n" + problems.joinToString("\n") { "- $it" }
        }
        if (kept.isEmpty()) {
            return null
        }
        val contract = Manifest(
            service = services.firstOrNull()?.let { ServiceInfo(it.first) },
            contexts = kept.map { it.second }.sortedBy { it.name },
            errors = kept.flatMap { it.first.manifest.errors }.distinctBy { it.code },
            // The markers of the contracts it keeps a context of; each context and aggregate keeps its own.
            requires = ManifestFeatures.union(kept.map { it.first }.distinct().map { it.manifest.requires }),
            defs = defs,
        )
        val resolved = CommandReferences(listOf(contract), systemCommands).resolve(contract)
        return resolved.copyWith(defs = referenced(resolved.schemaRefs, resolved.defs))
    }

    /**
     * The [contracts] a node reads on its class path, as the node that serves the contexts [served] sees them (DX gap
     * G21): each contract without the contexts the node serves, and without the contracts left with none. The node's
     * own api is on its class path, and services that share one class path carry each other's: the node's own class
     * path decides the contexts it serves, never such a contract. Identical copies count once.
     *
     * What is left still has its [conflicts]: two contracts that declare one context.
     */
    @InternalWowApi
    fun outside(served: Collection<String>, contracts: List<ManifestFragment>): List<ManifestFragment> {
        val own = served.toSet()
        return contracts.mapNotNull { contract ->
            val contexts = contract.manifest.contexts.filterNot { it.name in own }
            when {
                contexts.size == contract.manifest.contexts.size -> contract
                contexts.isEmpty() -> null
                else -> ManifestFragment(contract.source, contract.manifest.copyWith(contexts = contexts))
            }
        }.distinctBy { it.manifest }
    }

    /** Every context two of the [contracts] declare: a context is one api module's. */
    @InternalWowApi
    fun conflicts(contracts: List<ManifestFragment>): List<String> =
        contracts.flatMap { contract -> contract.manifest.contexts.map { it.name to contract.source } }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size > 1 }
            .map { (context, sources) ->
                "context $context is declared by the contracts " + sources.joinToString(" and ")
            }
}
