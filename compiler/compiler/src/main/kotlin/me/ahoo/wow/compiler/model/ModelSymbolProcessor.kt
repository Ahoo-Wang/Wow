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

package me.ahoo.wow.compiler.model

import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.compiler.model.aggregate.AggregateAnalyzer
import me.ahoo.wow.compiler.model.aggregate.AggregateBinding
import me.ahoo.wow.compiler.model.aggregate.AggregateIdResolver
import me.ahoo.wow.compiler.model.aggregate.AliasCheck
import me.ahoo.wow.compiler.model.aggregate.CommandBinding
import me.ahoo.wow.compiler.model.aggregate.ErrorCodeBinding
import me.ahoo.wow.compiler.model.aggregate.ErrorCodeResolver
import me.ahoo.wow.compiler.model.aggregate.MountedBinding
import me.ahoo.wow.compiler.model.aggregate.MountedCommandResolver
import me.ahoo.wow.compiler.model.aggregate.RootStateResolver
import me.ahoo.wow.compiler.model.aggregate.UpgradeFunction
import me.ahoo.wow.compiler.model.aggregate.UpgradeResolver
import me.ahoo.wow.compiler.model.manifest.ManifestFragmentBuilder
import me.ahoo.wow.compiler.model.route.ServiceRouteBinding
import me.ahoo.wow.compiler.model.route.ServiceRouteResolver
import me.ahoo.wow.compiler.model.source.AccessSource
import me.ahoo.wow.compiler.model.source.ModelProviderSource
import me.ahoo.wow.compiler.model.source.ModelSource
import me.ahoo.wow.compiler.model.source.QueryPropertiesSource
import me.ahoo.wow.compiler.model.source.SubscriptionSource
import me.ahoo.wow.compiler.model.subscription.ModuleEvent
import me.ahoo.wow.compiler.model.subscription.ModuleEvents
import me.ahoo.wow.compiler.model.subscription.PeerTargets
import me.ahoo.wow.compiler.model.subscription.ProcessorBases
import me.ahoo.wow.compiler.model.subscription.ProcessorHandler
import me.ahoo.wow.compiler.model.subscription.SagaTargets
import me.ahoo.wow.compiler.model.subscription.ScheduleJobResolver
import me.ahoo.wow.compiler.model.subscription.SubscriptionBinding
import me.ahoo.wow.compiler.model.subscription.SubscriptionResolver
import me.ahoo.wow.compiler.model.symbol.AnnotationSet
import me.ahoo.wow.compiler.model.symbol.ModelNames.REACTOR_TYPES
import me.ahoo.wow.compiler.model.symbol.QueryLeaves
import me.ahoo.wow.compiler.model.symbol.allSuperTypeDeclarations
import me.ahoo.wow.compiler.model.symbol.binaryName
import me.ahoo.wow.compiler.model.symbol.isValid
import me.ahoo.wow.compiler.model.symbol.neverValidated
import me.ahoo.wow.compiler.model.symbol.render
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import tools.jackson.databind.json.JsonMapper

/**
 * Compiles annotated aggregate roots into aggregate models: for each `@AggregateRoot` it
 * generates `fun <root>Model(context: String): AggregateModel<State>`, built with the kernel DSL, so the annotated
 * and the DSL style are one model and the runtime never reflects.
 *
 * Command and event types are named `context.aggregate.Name`: the class's simple name, or its `@Name`.
 *
 * It recognizes only the annotation set ([AnnotationSet]): any other annotation of
 * `me.ahoo.wow.api.annotation` on the root, its state, its commands or its events is a problem that points to the
 * migration skill, and so is an identity annotation on a command's field. An event's `@Name`,
 * `@Revision` and `@Alias` and a command's `@Name` and `@Alias` flow into the model ([AliasCheck] checks the aliases).
 * The `@Upgrade` functions of the module and of an event's class in a dependency ([UpgradeResolver]) are chained per
 * event: an event at revision `n` needs one from each revision 1 to `n - 1`, none missing (no upgrade at all
 * included), and an upgrade of a class that is not an event of an aggregate of the module is an error. The last
 * parameter of the generated factory, `configure`, runs on the model builder after the bindings: an extension point.
 *
 * Subscription processors (`@Projection`, `@Reactor`, `@Saga` with `@OnEvent` handlers) are checked by
 * [SubscriptionResolver] and bound by [SubscriptionSource]: each gets
 * `fun <processor>Handlers(dependencies)` in its package, one kernel `ProcessorBinding` per function, and the
 * module's model provider lists them all in its `processors`; the generated code builds on `wow-kernel` only, as the
 * models do, so a domain module never depends on the runtime.
 *
 * It recognizes these forms: a root built from its state (`ctor(state)`) or a root that is its own state, command
 * functions annotated `@OnCommand` or named `onCommand`, sourcing functions annotated `@OnSourcing` or named
 * `onSourcing`, after hooks annotated `@AfterCommand` or named `afterCommand`, `@CreateAggregate` commands and
 * suspending functions, `@AllowCreate`, functions returning a Reactor publisher (awaited through wow-reactor), and
 * parameters after the command, which become parameters of the generated factory (dependencies bound once, when
 * the host builds the model). Anything else is a problem: with `wow.model=generate` it fails the compilation; with
 * `wow.model=report` the processor generates nothing and writes `META-INF/wow/model-report.json`, from which the
 * model's coverage is measured. Without the option it does nothing.
 *
 * The context is a parameter, which defaults to the module's when the compiler knows it (`wow.context`, else the
 * module's one `@BoundedContext`); the model then also gets an object of its names, `<Root>Model.TYPE`.
 *
 * With `wow.model=generate`, a model without problems also gets its Manifest fragment
 * ([ManifestFragmentBuilder]): `META-INF/wow/manifest/<module>.json` holds the module's aggregates and subscriptions
 * under its bounded context, with schemas left as references for the build to fill in. The KSP option
 * `wow.context` names the context (else the module's one `@BoundedContext` does; with neither, no fragment is
 * written), and `wow.manifest.module` names the file, a path that may hold `/`, else the context does;
 * `wow.query.leaves` lists the classes and properties no query path of a state continues into or below
 * ([QueryLeaves]). Beside the
 * fragment goes the module's binding index ([ModelProviderSource]): a `ModelProvider` that builds every model of the
 * module with the factories' parameters from the host's `Dependencies`, registered for `ServiceLoader`.
 *
 * `@AggregateRoot(lifecycle = [...])` narrows the lifecycle commands a model handles: the generated
 * model calls `lifecycle(...)` with them before `configure`, and the fragment lists them.
 *
 * `@DependencyName` on a dependency parameter names it: the binding index asks for the dependency of its
 * type by that name, and two parameters of one type with different names are two dependencies.
 * `@OnCommand(produces = [...])` declares the events of a function whose return type does not say,
 * such as a `Decision`; a conventionally named `onCommand` needs the annotation to declare them. The module's
 * `@ErrorCode` constants ([ErrorCodeResolver]) are the context's `errors` in the fragment.
 *
 * A `@MountedCommand` of the module is mounted under the aggregate of the module it names: the
 * generated model mounts it (`mount<C>()`), and the fragment lists it among the aggregate's commands as mounted, with
 * its `transformsTo`. One that names no aggregate of the module, that a command function of its aggregate also takes,
 * or whose name its aggregate's commands already use, fails the compilation, and so does a `transformsTo` entry not
 * named `context.aggregate.Command`.
 *
 * `@OnEvent(aggregates = ["ctx.agg"])` names the aggregates a handler reads: of the module's context,
 * they must be aggregates of the module whose state the handler takes; of another context, the handler's binding
 * names them, and the runtime reads their published streams for it. A handler of a nullable state,
 * `StateEvent<S?>` or `StateEvent<*>`, says so in its binding and in its Manifest source. A saga's
 * `@OnRejected` handlers and `@OnCommitted` handlers are in the fragment too, and
 * bound with each of its handlers.
 */
internal class ModelSymbolProcessor(
    private val mode: Mode,
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
    private val manifest: ManifestOptions,
    private val queryLeaves: QueryLeaves = QueryLeaves.parse(null),
    private val peerTargets: PeerTargets = PeerTargets.EMPTY,
) : SymbolProcessor {
    enum class Mode { OFF, GENERATE, REPORT }

    /** Manifest fragment options ([module] and [context]) and the compilation's Kotlin [language] version. */
    internal data class ManifestOptions(
        val module: String?,
        val context: String?,
        val language: KotlinVersion,
    )

    private val bindings = mutableListOf<AggregateBinding>()

    /** The module's `@Upgrade` functions, and those of them an aggregate's event has claimed. */
    private val upgrades = mutableListOf<UpgradeFunction>()
    private val claimedUpgrades = mutableSetOf<UpgradeFunction>()
    private val reportedUpgrades = mutableSetOf<UpgradeFunction>()
    private val subscriptions = mutableListOf<SubscriptionBinding>()

    /**
     * The classes each generated file of a state (`<State>Access`, `<State>Properties`) or of a processor
     * (`<Processor>Subscriptions`) is written for, by its package and name, across rounds: a nested class's name joins
     * its enclosing classes' (`Shop.CartState` and `ShopCartState` both write `ShopCartStateAccess`), and a second file
     * of one name would fail the code generator with an exception (#9849).
     */
    private val generatedFiles = mutableMapOf<String, MutableSet<String>>()

    /** The module's `@ServiceRoute` functions without problems. */
    private val routes = mutableListOf<ServiceRouteBinding>()

    /** The module's `@BoundedContext`s, and the context it is compiled for ([BoundedContexts]). */
    private val contexts = BoundedContexts(mode == Mode.GENERATE, logger, manifest.context)

    /** Reads each aggregate root into its binding, claiming the upgrade functions it names. */
    private val analyzer =
        AggregateAnalyzer(upgrades, claimedUpgrades, ::mountedOf, contexts::context, manifest.language)

    /** The module's handler functions, and those a model bound: the others are reported once KSP is done. */
    private val unbound = UnboundHandlers()

    /** The module's `@MountedCommand`s, and those of them an aggregate of the module has claimed. */
    private val mountedCommands = mutableListOf<Pair<MountedBinding, KSClassDeclaration>>()
    private val claimedMounted = mutableSetOf<String>()
    private val reportedMounted = mutableSetOf<String>()

    /** The module's `@ErrorCode` codes without problems, by property. */
    private val errorCodes = sortedMapOf<String, ErrorCodeBinding>()

    /**
     * The origins of the module's aggregating outputs, the Manifest fragment, the model provider and its service file:
     * every file a binding was read from (roots, upgrades, error codes, routes, mounted commands, subscription
     * processors, the `@BoundedContext`s). Any change invalidates an aggregating output, and KSP then hands the
     * processor every one of its origins again, so each round collects the whole module, as a clean build does.
     */
    private val sources = mutableSetOf<KSFile>()

    /** The files of the module's analyzed aggregates (roots, states and their supertypes), for subscription origins. */
    private val aggregateFiles = mutableSetOf<KSFile>()

    /** Whether the module has `wow-query-api`, so each state gets its `<State>Properties` ([QueryPropertiesSource]). */
    private var queryApi: Boolean? = null

    /** Whether the module has `wow-reactor`, whose `awaitResult` the code generated for a Reactor return calls. */
    private var reactor: Boolean? = null

    /** The states whose `<State>Properties` were generated. */
    private val propertiesOf = mutableSetOf<String>()

    /** The states whose `<State>Access` this processor wrote ([AccessSource]). */
    private val accessOf = mutableSetOf<String>()

    /** The packages of the module's aggregate roots and subscription processors, where its binding index goes. */
    private val packages = sortedSetOf<String>()

    /**
     * The symbols the last round deferred: one still deferred when KSP ends never validated, and fails the compilation
     * ([finish]) rather than leaving the model without it.
     */
    private var waiting: List<KSAnnotated> = emptyList()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (mode == Mode.OFF) {
            return emptyList()
        }
        AggregateIdResolver.reportMisplaced(resolver, logger)
        val unread = contexts.collect(resolver)
        unbound.collect(resolver)
        // The contexts' files in the order read: sources keeps its order, so a new one lands where collecting put it.
        sources += contexts.files
        if (unread.isNotEmpty()) {
            // Named after the module's context, nothing is generated while its name is unread: this round's symbols wait.
            return unread + ROUND_ANNOTATIONS.flatMap { resolver.getSymbolsWithAnnotation(it) }.distinct()
        }
        queryApi = queryApi ?: QueryPropertiesSource.available(resolver)
        reactor = reactor ?: reactorAvailable(resolver)
        val deferredUpgrades = collectUpgrades(resolver)
        val deferredErrorCodes = processErrorCodes(resolver)
        val deferredMounted = collectMountedCommands(resolver)
        val roots = resolver.getSymbolsWithAnnotation(AGGREGATE_ROOT).filterIsInstance<KSClassDeclaration>().toList()
        val invalidRoots = roots.filterNot { it.isValid() }
        val waitForAggregates = deferredUpgrades.isNotEmpty() || deferredMounted.isNotEmpty()
        val deferredRoots = if (waitForAggregates) roots else invalidRoots
        if (!waitForAggregates) {
            analyzeRoots(roots.filter { it.isValid() })
        }
        val (invalidProcessors, deferredProcessors) = processSubscriptions(
            resolver,
            deferAll = deferredRoots.isNotEmpty(),
        )
        val deferredRoutes = processRoutes(resolver)
        waiting = deferredUpgrades + deferredErrorCodes + deferredMounted + invalidRoots +
            invalidProcessors + deferredRoutes
        return (waiting + deferredRoots + deferredProcessors).distinct()
    }

    /** Collects the module's `@Upgrade` functions; the ones not yet valid are deferred. */
    private fun collectUpgrades(resolver: Resolver): List<KSAnnotated> {
        val functions = resolver.getSymbolsWithAnnotation(UpgradeResolver.UPGRADE)
            .filterIsInstance<KSFunctionDeclaration>().toList()
        functions.filter { it.isValid() }.forEach { function ->
            // Read location in the round that created the symbol: KSP2 invalidates its session after new files land.
            function.location
            function.containingFile?.let { sources += it }
            upgrades += UpgradeResolver.read(function)
        }
        return functions.filterNot { it.isValid() }
    }

    /** Analyzes each valid aggregate root and, in generate mode, emits its model, access and query properties. */
    private fun analyzeRoots(roots: List<KSClassDeclaration>) {
        val analyzed = roots.map { root ->
            val state = RootStateResolver.stateOf(root)
            val files = (declarationFiles(root) + declarationFiles(state)).distinct()
            sources += files
            aggregateFiles += files
            packages += root.packageName.asString()
            root to analyzer.analyze(root)
        }
        // Former names two types claim are found across the module, the aggregates of earlier rounds included.
        val all = bindings + analyzed.map { it.second }
        val duplicates = AliasCheck.duplicates(all, contexts.context())
        val stateFiles = analyzed.associate { (root, _) ->
            val state = RootStateResolver.stateOf(root)
            root to generatedFile(state.packageName.asString(), AccessSource.className(state), state)
        }
        val modelNameDuplicates = all.groupBy { it.packageName to it.rootSimpleName }
            .values.filter { it.size > 1 }
            .flatMap { same ->
                val names = same.joinToString(" and ") { it.root }
                same.map { it.root to "generated model name ${it.rootSimpleName}Model is shared by $names" }
            }.toMap()
        analyzed.forEach { (root, analyzedBinding) ->
            unbound.bindAggregate(root)
            val publishers = analyzedBinding.commands.filter { it.reactor }.map { it.function } +
                analyzedBinding.afters.filter { it.reactor }.map { it.function }
            val binding = analyzedBinding.copy(
                problems = analyzedBinding.problems + duplicates[analyzedBinding.root].orEmpty() +
                    listOfNotNull(modelNameDuplicates[analyzedBinding.root]) +
                    listOfNotNull(sharedFileProblem(stateFiles.getValue(root), "states")) +
                    reactorProblems(publishers),
            )
            bindings += binding
            if (mode == Mode.GENERATE) {
                binding.warnings.forEach { logger.warn("${binding.root}: $it", root) }
                if (binding.problems.isEmpty()) {
                    generate(binding, root)
                } else {
                    binding.problems.forEach { logger.error("${binding.root}: $it", root) }
                }
            }
        }
    }

    /** The files of [declaration] and of its supertypes compiled in this module. */
    private fun declarationFiles(declaration: KSClassDeclaration): List<KSFile> =
        (sequenceOf(declaration) + declaration.allSuperTypeDeclarations())
            .mapNotNull { it.containingFile }.distinct().toList()

    /**
     * Collects the module's `@ServiceRoute` functions; in generate mode, their problems fail the compilation, and so
     * does a name two of them take.
     */
    private fun processRoutes(resolver: Resolver): List<KSAnnotated> {
        val functions = resolver.getSymbolsWithAnnotation(ServiceRouteResolver.SERVICE_ROUTE)
            .filterIsInstance<KSFunctionDeclaration>().toList()
        functions.filter { it.isValid() }.forEach { function ->
            function.containingFile?.let { sources += it }
            function.parentDeclaration?.packageName?.asString()?.let { packages += it }
            val binding = ServiceRouteResolver.read(function)
            val problems = binding.problems + listOfNotNull(
                "service route ${binding.name} is declared twice".takeIf { routes.any { it.name == binding.name } },
            )
            if (problems.isEmpty()) {
                routes += binding
            } else if (mode == Mode.GENERATE) {
                problems.forEach { logger.error(it, function) }
            }
        }
        return functions.filterNot { it.isValid() }
    }

    /** Collects the module's `@MountedCommand` classes; the ones not yet valid are deferred. */
    private fun collectMountedCommands(resolver: Resolver): List<KSAnnotated> {
        val declarations = resolver.getSymbolsWithAnnotation(MountedCommandResolver.MOUNTED_COMMAND)
            .filterIsInstance<KSClassDeclaration>().toList()
        declarations.filter { it.isValid() }.forEach { declaration ->
            // Read location in the round that created the symbol: KSP2 invalidates its session after new files land.
            declaration.location
            declaration.containingFile?.let { sources += it }
            mountedCommands += MountedCommandResolver.read(declaration) to declaration
        }
        return declarations.filterNot { it.isValid() }
    }

    /** The mounted commands of the aggregate [aggregateName] with [commands], and their problems in [problems]. */
    private fun mountedOf(
        aggregateName: String,
        commands: List<CommandBinding>,
        problems: MutableList<String>,
    ): List<MountedBinding> {
        val mounted = mountedCommands.map { it.first }.filter { it.aggregate == aggregateName }
        claimedMounted += mounted.map { it.command }
        mounted.forEach { problems += MountedCommandResolver.problems(it, commands, aggregateName, contexts.context()) }
        return mounted
    }

    /** A `@MountedCommand` that names no aggregate of the module is mounted nowhere. */
    private fun reportUnclaimedMounted(): Boolean {
        if (mode != Mode.GENERATE) {
            return false
        }
        val unclaimed = mountedCommands.filter { (binding, _) ->
            binding.command !in claimedMounted && binding.command !in reportedMounted
        }
        unclaimed.forEach { (binding, declaration) ->
            reportedMounted += binding.command
            binding.problems.forEach { logger.error(it, declaration) }
            if (binding.aggregate.isNotBlank()) {
                logger.error(
                    "mounted command ${binding.command} is mounted under ${binding.aggregate}, which is not an " +
                        "aggregate of this module",
                    declaration,
                )
            }
        }
        return unclaimed.isNotEmpty()
    }

    /**
     * Collects the module's `@ErrorCode` constants; in generate mode, their problems fail the
     * compilation. A code two of them hold, once qualified ([errors]), fails it too.
     */
    private fun processErrorCodes(resolver: Resolver): List<KSAnnotated> {
        val properties = resolver.getSymbolsWithAnnotation(ErrorCodeResolver.ERROR_CODE)
            .filterIsInstance<KSPropertyDeclaration>().toList()
        val stringType = resolver.builtIns.stringType
        properties.filter { it.isValid() }.forEach { property ->
            sources += listOfNotNull(property.containingFile)
            val binding = ErrorCodeResolver.resolve(property, stringType)
            // A full code is known now; a local one once its aggregate is ([errors]).
            val code = binding.error?.code?.takeIf(ErrorCodeResolver::isFull)
            val previous = code?.let { full -> errorCodes.values.firstOrNull { it.error?.code == full } }
            val problems = binding.problems + listOfNotNull(
                previous?.let { "error code $code is declared by ${it.property} and ${binding.property}" },
            )
            if (problems.isEmpty() && binding.error != null) {
                errorCodes[binding.property] = binding
            } else if (mode == Mode.GENERATE) {
                problems.forEach { logger.error(it, property) }
            }
        }
        return properties.filterNot { it.isValid() }
    }

    /**
     * The module's error codes as the Manifest names them, each with its property: a local name
     * qualified with its aggregate in [context].
     */
    private fun errors(context: String): List<Pair<String, ErrorManifest>> {
        val aggregates = bindings.associate { it.root to it.aggregateName }
        return errorCodes.values.mapNotNull { binding ->
            binding.qualified(context, aggregates)?.let {
                binding.property to it
            }
        }
    }

    /**
     * An `@Upgrade` of a class that is not an event of an aggregate of the module upgrades nothing; its own problems,
     * an argument of its annotation without a value among them, are reported with it.
     */
    private fun reportUnclaimedUpgrades(): Boolean {
        if (mode != Mode.GENERATE) {
            return false
        }
        val unclaimed = upgrades - claimedUpgrades - reportedUpgrades
        unclaimed.forEach { upgrade ->
            reportedUpgrades += upgrade
            upgrade.problems.forEach { logger.error(it, upgrade.declaration) }
            val event = upgrade.event ?: "an unresolved class"
            logger.error(
                "upgrade ${upgrade.name} upgrades $event, which is not an event of an aggregate of this module",
                upgrade.declaration,
            )
        }
        return unclaimed.isNotEmpty()
    }

    /** Reports upgrades and mounted commands no aggregate of the module claimed once all rounds have ended. */
    private fun reportUnclaimed(): Boolean = reportUnclaimedUpgrades() or reportUnclaimedMounted()

    private fun processSubscriptions(
        resolver: Resolver,
        deferAll: Boolean,
    ): Pair<List<KSAnnotated>, List<KSAnnotated>> {
        // A class with an @OnSchedule job and no kind is a processor too, so its missing kind is refused (#6832).
        val handlerClasses = ProcessorHandler.entries.asSequence()
            .flatMap { resolver.getSymbolsWithAnnotation(it.annotation) }
            .filterIsInstance<KSFunctionDeclaration>()
            .mapNotNull { it.parentDeclaration as? KSClassDeclaration }
            // A processor base class is read through the processors extending it.
            .filterNot { ProcessorBases.isProcessorBase(it) }
        // Deduplicate by binaryName(): in KSP2 on Java sources, getSymbolsWithAnnotation and
        // handler.parentDeclaration can return distinct KSClassDeclaration wrappers for the same class.
        val processors = (
            (SubscriptionResolver.KIND_ANNOTATIONS + SubscriptionResolver.REMOVED_KIND_ANNOTATIONS).asSequence()
                .flatMap { resolver.getSymbolsWithAnnotation(it) }
                .filterIsInstance<KSClassDeclaration>() + handlerClasses
            ).distinctBy { it.binaryName() }.toList()
        val invalid = processors.filterNot { it.isValid() }
        if (deferAll) {
            return invalid to processors
        }
        // The events of the module's aggregates, which a handler of each event of a type takes, and those refused for
        // their type parameters, which a handler takes without a second refusal.
        val events = bindings.flatMap { aggregate ->
            aggregate.sourcing.mapNotNull { sourcing ->
                resolver.getClassDeclarationByName(resolver.getKSNameFromString(sourcing.qualifiedName))?.let {
                    ModuleEvent(it.asStarProjectedType(), sourcing.type, aggregate.state)
                }
            }
        }
        val moduleEvents = ModuleEvents(events, bindings.flatMap { it.genericEvents }.toSet())
        val sagaTargets = SagaTargets.of(contexts.context(), bindings, peerTargets)
        val valid = processors.filter { it.isValid() }
        val processorFiles = valid.associateWith { processor ->
            val names = generateSequence<KSDeclaration>(processor) { it.parentDeclaration }
                .map { it.simpleName.asString() }.toList().asReversed()
            generatedFile(processor.packageName.asString(), names.joinToString("") + "Subscriptions", processor)
        }
        valid.forEach { processor ->
            unbound.bindProcessor(processor)
            sources += declarationFiles(processor)
            packages += processor.packageName.asString()
            val resolved = SubscriptionResolver.resolve(processor, REACTOR_TYPES, moduleEvents, sagaTargets)
            val publishers = resolved.handlers.filter { it.reactor }.map { it.function } +
                (resolved.rejections + resolved.commits).filter { it.reactor }.map { it.function }
            val binding = resolved.copy(
                problems = resolved.problems + reactorProblems(publishers) +
                    listOfNotNull(sharedFileProblem(processorFiles.getValue(processor), "processors")),
            )
            subscriptions += binding
            if (mode == Mode.GENERATE) {
                binding.warnings.forEach { logger.warn("${binding.processor}: $it", processor) }
                if (binding.problems.isNotEmpty()) {
                    binding.problems.forEach { logger.error("${binding.processor}: $it", processor) }
                } else {
                    generate(binding, processor)
                }
            }
        }
        return invalid to invalid
    }

    /** The generated file [name] of [packageName], recorded as written for [owner] ([generatedFiles]). */
    private fun generatedFile(packageName: String, name: String, owner: KSClassDeclaration): Pair<String, Set<String>> {
        val owners = generatedFiles.getOrPut("$packageName.$name") { sortedSetOf() }
        owners += owner.qualifiedName!!.asString()
        return name to owners
    }

    /** That the generated file of [file], a name and the classes it is written for, is written for more than one. */
    private fun sharedFileProblem(file: Pair<String, Set<String>>, kind: String): String? {
        val (name, owners) = file
        return "generated file name $name is shared by the $kind ${owners.joinToString(" and ")}: rename one"
            .takeIf { owners.size > 1 }
    }

    @OptIn(KspExperimental::class)
    private fun reactorAvailable(resolver: Resolver): Boolean = resolver
        .getFunctionDeclarationsByName(resolver.getKSNameFromString(REACTOR_AWAIT), includeTopLevel = true).any()

    /**
     * The functions of [publishers], each returning a Reactor publisher, when the module has no `wow-reactor`: the
     * generated code would not compile.
     */
    private fun reactorProblems(publishers: List<String>): List<String> =
        if (reactor == true) {
            emptyList()
        } else {
            publishers.distinct().map {
                "$it returns a Reactor publisher, which needs wow-reactor: add me.ahoo.wow:wow-reactor to the " +
                    "module, or make $it a suspend function"
            }
        }

    /**
     * The processor's `<Processor>Subscriptions`: an aggregating output, whose origins are the [processor]'s file and
     * its base classes', the module's event-source aggregates' files (for typed event handlers), and the
     * `@BoundedContext`s'.
     */
    private fun generate(binding: SubscriptionBinding, processor: KSClassDeclaration) {
        codeGenerator.createNewFile(
            Dependencies(
                aggregating = true,
                sources = (declarationFiles(processor) + aggregateFiles + contexts.files).distinct().toTypedArray(),
            ),
            binding.packageName,
            "${binding.simpleNames.joinToString("")}Subscriptions",
        ).bufferedWriter().use { it.write(SubscriptionSource.render(binding, contexts.context())) }
    }

    override fun finish() {
        if (contexts.unread.isNotEmpty() || waiting.isNotEmpty()) {
            contexts.unread.forEach {
                logger.error(
                    "@BoundedContext of $it: KSP evaluated no value for its name or description, so nothing of the " +
                        "module was generated; an argument must be a constant KSP can read, a literal or a const val",
                )
            }
            waiting.forEach { logger.error(it.neverValidated(), it) }
            return
        }
        if (reportUnclaimed()) {
            return
        }
        if (mode == Mode.GENERATE) unbound.report(logger)
        val collected = listOf(bindings, subscriptions, errorCodes.values, routes)
        if (collected.all { it.isEmpty() }) {
            return
        }
        // With the processor off, nothing was collected: the mode is report or generate.
        if (mode == Mode.REPORT) {
            codeGenerator.createNewFileByPath(
                Dependencies(aggregating = true, sources = sources.toTypedArray()),
                "META-INF/wow/model-report",
                "json",
            ).bufferedWriter().use { it.write(ModelReport.json(bindings, subscriptions)) }
        } else {
            writeManifestFragment()
        }
    }

    /**
     * After a model's error: the unclaimed upgrades and mounted commands, and the handlers no model binds, as [finish]
     * reports them, so that one build names every problem rather than the next build the rest (#9849).
     */
    override fun onError() {
        if (contexts.unread.isNotEmpty() || waiting.isNotEmpty() || reportUnclaimed()) return
        if (mode == Mode.GENERATE) unbound.report(logger)
    }

    /**
     * Writes the module's Manifest fragment ([ManifestFragmentBuilder]) when its bounded context is known. A model
     * with problems never gets here: their errors make KSP call [onError] instead of [finish].
     */
    private fun writeManifestFragment() {
        val context = contexts.context()
        if (context == null) {
            // A model, its handlers and its fragment are named after the module's context: without one, nothing it
            // generated could join a service's Manifest, so the compilation fails here, naming why.
            logger.error(contexts.noContext())
            return
        }
        val errors = errors(context)
        val problems = ManifestFragmentBuilder.problems(context, bindings, subscriptions) +
            errors.groupBy({ it.second.code }, { it.first }).filterValues { it.size > 1 }
                .map { (code, properties) -> "error code $code is declared by ${properties.joinToString(" and ")}" }
        if (problems.isNotEmpty()) {
            problems.forEach { logger.error(it) }
            return
        }
        val module = manifest.module ?: context
        val description = contexts.declared[context]?.ifBlank { null }
        val fragment = ManifestFragmentBuilder.build(
            context,
            description,
            bindings,
            subscriptions,
            errors.map { it.second },
            routes,
        )
        codeGenerator.createNewFileByPath(
            Dependencies(aggregating = true, sources = sources.toTypedArray()),
            "${Manifest.FRAGMENT_DIRECTORY}/$module",
            "json",
        ).bufferedWriter().use { it.write(FRAGMENT_WRITER.writeValueAsString(ManifestTree.write(fragment))) }
        writeModelProvider(context, "${Manifest.FRAGMENT_DIRECTORY}/$module.json", module)
    }

    /**
     * Writes the module's binding index ([ModelProviderSource]) beside its fragment, with the handlers
     * of its subscription processors, and registers it for `ServiceLoader` in
     * [Manifest.MODEL_PROVIDERS].
     */
    private fun writeModelProvider(context: String, fragment: String, module: String) {
        val packageName = ModelProviderSource.commonPackage(packages)
        val className = ModelProviderSource.className(module)
        val dependencies = Dependencies(aggregating = true, sources = sources.toTypedArray())
        codeGenerator.createNewFile(dependencies, packageName, className).bufferedWriter().use {
            it.write(
                ModelProviderSource.render(packageName, className, context, fragment, bindings, subscriptions, routes),
            )
        }
        codeGenerator.createNewFileByPath(
            dependencies,
            Manifest.MODEL_PROVIDERS,
            "",
        ).bufferedWriter().use {
            it.write((if (packageName.isEmpty()) className else "$packageName.$className") + "\n")
        }
    }

    /**
     * Generates the aggregate's `<Aggregate>Model` (aggregating over root, state, upgrades, mounted commands and
     * contexts), `<State>Access` and `<State>Properties` outputs.
     */
    private fun generate(binding: AggregateBinding, root: KSClassDeclaration) {
        val state = RootStateResolver.stateOf(root)
        val upgradeFiles = upgrades.filter { upgrade -> binding.upgrades.any { it.function == upgrade.name } }
            .mapNotNull { it.declaration.containingFile }
        val mountedFiles = mountedCommands.filter { (mounted, _) -> mounted.aggregate == binding.aggregateName }
            .mapNotNull { (_, declaration) -> declaration.containingFile }
        // Without a context the compilation fails at its end ([BoundedContexts.noContext]), so no model names none.
        contexts.context()?.let { context ->
            codeGenerator.createNewFile(
                Dependencies(
                    aggregating = true,
                    sources = (
                        declarationFiles(root) + declarationFiles(state) + upgradeFiles + mountedFiles + contexts.files
                        ).distinct().toTypedArray(),
                ),
                binding.packageName,
                "${binding.rootSimpleName}Model",
            ).bufferedWriter().use { it.write(ModelSource.render(binding, context)) }
        }
        AccessSource.generate(codeGenerator, state, root, binding.access, binding.internal, accessOf)
        if (queryApi == true) {
            val language = manifest.language
            QueryPropertiesSource.generate(codeGenerator, state, root, propertiesOf, queryLeaves, language)
                .forEach { logger.error("${binding.root}: $it", root) }
        }
    }

    private companion object {
        val AGGREGATE_ROOT = AggregateRoot::class.java.name

        /** The function of `wow-reactor` the code generated for a Reactor return awaits the publisher with. */
        const val REACTOR_AWAIT = "me.ahoo.wow.reactor.awaitResult"

        /** The annotations of the symbols a round processes, besides `@BoundedContext`: what waits for its name. */
        val ROUND_ANNOTATIONS: List<String> = listOf(
            UpgradeResolver.UPGRADE,
            ErrorCodeResolver.ERROR_CODE,
            MountedCommandResolver.MOUNTED_COMMAND,
            AGGREGATE_ROOT,
            ServiceRouteResolver.SERVICE_ROUTE,
            SubscriptionResolver.ON_EVENT,
            SubscriptionResolver.ON_REJECTED,
            SubscriptionResolver.ON_COMMITTED,
            ScheduleJobResolver.ON_SCHEDULE,
        ) + SubscriptionResolver.KIND_ANNOTATIONS + SubscriptionResolver.REMOVED_KIND_ANNOTATIONS

        // A plain tree needs no Kotlin module, whose reflection KSP's class loader does not provide.
        val FRAGMENT_WRITER = JsonMapper.builder().build().writerWithDefaultPrettyPrinter()
    }
}
