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

package me.ahoo.wow.compiler.model.aggregate

import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.Alias
import me.ahoo.wow.api.annotation.AllowCreate
import me.ahoo.wow.api.annotation.CreateAggregate
import me.ahoo.wow.api.annotation.DependencyName
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.annotation.OnCommand
import me.ahoo.wow.api.annotation.Revision
import me.ahoo.wow.api.annotation.Unaddressed
import me.ahoo.wow.compiler.model.source.AccessSource
import me.ahoo.wow.compiler.model.symbol.AnnotationArguments
import me.ahoo.wow.compiler.model.symbol.AnnotationSet
import me.ahoo.wow.compiler.model.symbol.AnnotationSet.NameSites
import me.ahoo.wow.compiler.model.symbol.Descriptions
import me.ahoo.wow.compiler.model.symbol.ModelNameCheck
import me.ahoo.wow.compiler.model.symbol.ModelNames.AFTER_COMMAND
import me.ahoo.wow.compiler.model.symbol.ModelNames.AFTER_COMMAND_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.ModelNames.COMMAND
import me.ahoo.wow.compiler.model.symbol.ModelNames.DECIDE_SCOPE
import me.ahoo.wow.compiler.model.symbol.ModelNames.FRAMEWORK_PACKAGES
import me.ahoo.wow.compiler.model.symbol.ModelNames.NINE_X_ONLY
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_COMMAND
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_COMMAND_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_SOURCING
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_SOURCING_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.ModelNames.SERVICES
import me.ahoo.wow.compiler.model.symbol.annotatedIn
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.binaryName
import me.ahoo.wow.compiler.model.symbol.blocking
import me.ahoo.wow.compiler.model.symbol.commandClassesOf
import me.ahoo.wow.compiler.model.symbol.declaredName
import me.ahoo.wow.compiler.model.symbol.declaredReturn
import me.ahoo.wow.compiler.model.symbol.dependencyName
import me.ahoo.wow.compiler.model.symbol.isKotlinProtected
import me.ahoo.wow.compiler.model.symbol.isModuleInternal
import me.ahoo.wow.compiler.model.symbol.isOf
import me.ahoo.wow.compiler.model.symbol.javaPackageReason
import me.ahoo.wow.compiler.model.symbol.javaTypeOf
import me.ahoo.wow.compiler.model.symbol.namesModuleInternal
import me.ahoo.wow.compiler.model.symbol.reactorReturn
import me.ahoo.wow.compiler.model.symbol.render
import me.ahoo.wow.compiler.model.symbol.resolveExpanded
import me.ahoo.wow.compiler.model.symbol.sourceName
import me.ahoo.wow.compiler.model.symbol.suppresses
import me.ahoo.wow.compiler.model.symbol.toName

/**
 * Reads an aggregate root into its [AggregateBinding] for the model processor: its state, its command, sourcing and
 * after-command functions with their dependencies, produced events, schedules and error codes, and the problems and
 * warnings found, each naming the declaration. The upgrade functions of the module are known before (`upgrades`); the
 * ones a root names are claimed (`claimedUpgrades`), so the processor reports those no root claims. The processor
 * also gives the mounted commands of an aggregate (`mountedOf`) and the bounded context the module declares
 * (`context`).
 */
internal class AggregateAnalyzer(
    private val upgrades: List<UpgradeFunction>,
    private val claimedUpgrades: MutableSet<UpgradeFunction>,
    private val mountedOf: (String, List<CommandBinding>, MutableList<String>) -> List<MountedBinding>,
    private val context: () -> String?,
    private val languageVersion: KotlinVersion,
) {
    fun analyze(root: KSClassDeclaration): AggregateBinding {
        val problems = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val rootName = root.sourceName()!!
        // Read once: its arguments are the aggregate's, from its ownership to its retired events.
        val rootArguments = root.argumentsOf(AggregateRoot::class, problems)
        val state = RootStateResolver.stateOf(root, problems)
        val rootIsState = state == root
        val generatedPackage = root.packageName.asString()
        val stateArguments = StateConstructors.stateArguments(state, generatedPackage, problems)

        val dependencies = linkedMapOf<String, Dependency>()
        val handlers = handlersOf(root, rootArguments, state, dependencies, problems, warnings)
        val (commands, sourcing, afters) = handlers
        problems += RootStateResolver.misplacedProblems(root, state)
        val aggregateName = root.toName(problems)
        problems += aliasProblems(aggregateName, commands, sourcing) + ModelNameCheck.problems(commands, sourcing)
        val upgradeBindings = upgradeBindings(sourcing, generatedPackage, problems)
        val mounted = mountedOf(aggregateName, commands, problems)
        val ownership = AggregateRootArguments.ownership(rootArguments)
        val idSource = AggregateRootArguments.idSource(rootArguments, ownership, problems)
        if (idSource == AggregateIdSource.OWNER.name) {
            commands.filter { it.aggregateId != null }.forEach { command ->
                problems += "command ${AliasCheck.simpleName(command.type)} has an @AggregateId property, but " +
                    "${root.simpleName.asString()}'s id is its owner's (idSource = OWNER): its commands name no aggregate"
            }
        }
        val retiredEvents = RetiredEvents.of(rootArguments)
        problems += RetiredEvents.problems(retiredEvents, aggregateName, context(), commands, sourcing, mounted)
        return AggregateBinding(
            root = rootName,
            packageName = root.packageName.asString(),
            rootSimpleName = root.joinedSimpleName(),
            aggregateName = aggregateName,
            state = state.sourceName()!!,
            rootIsState = rootIsState,
            stateArguments = stateArguments,
            dependencies = dependencies.values.toList(),
            commands = commands,
            sourcing = sourcing,
            genericEvents = handlers.genericEvents,
            afters = afters,
            upgrades = upgradeBindings,
            problems = problems,
            stateType = state.binaryName(),
            description = Descriptions.of(root, problems),
            lifecycle = AggregateRootArguments.lifecycle(rootArguments, ownership, idSource, problems),
            publication = AggregateRootArguments.publication(rootArguments, problems),
            ownership = ownership,
            idSource = idSource,
            mounted = mounted,
            snapshot = AggregateRootArguments.snapshot(rootArguments),
            stateRevision = AggregateRootArguments.stateRevision(rootArguments, problems),
            accessRevision = AggregateRootArguments.accessRevision(rootArguments, problems),
            retiredEvents = retiredEvents,
            access = AccessResolver.of(state, generatedPackage, problems),
            accessObject = AccessSource.qualifiedName(state),
            warnings = warnings,
            // The generated factory exposes the state and the domain services in its signature: `internal` too, the
            // module's provider calls it.
            internal = root.isModuleInternal() || state.isModuleInternal() || dependencies.values.any { it.internal },
        )
    }

    /**
     * The handlers of an aggregate, as [handlersOf] finds them, and the [genericEvents] its sourcing functions take,
     * refused ([SourcingResolver.genericEvents]).
     */
    private data class Handlers(
        val commands: List<CommandBinding>,
        val sourcing: List<SourcingBinding>,
        val afters: List<AfterBinding>,
        val genericEvents: List<String>,
    )

    /**
     * The command functions and after hooks of [root] and the sourcing functions of [state], their dependencies in
     * [dependencies]; the problems of each, of the events they produce and of the annotations on their types go to
     * [problems].
     */
    private fun handlersOf(
        root: KSClassDeclaration,
        rootArguments: AnnotationArguments?,
        state: KSClassDeclaration,
        dependencies: MutableMap<String, Dependency>,
        problems: MutableList<String>,
        warnings: MutableList<String>,
    ): Handlers {
        val ownership = AggregateRootArguments.ownership(rootArguments)
        // Its problem is the root's, which analyze reports.
        val idSource = AggregateRootArguments.idSource(rootArguments, ownership, mutableListOf())
        fun KSClassDeclaration.kind(name: String, annotation: String) = HandlerPairs.Kind(
            annotation,
            name,
            functionsNamedOrAnnotated(name, annotation, root.packageName.asString(), problems),
        )
        val kinds = listOf(
            root.kind(ON_COMMAND, ON_COMMAND_ANNOTATION),
            root.kind(AFTER_COMMAND, AFTER_COMMAND_ANNOTATION),
            state.kind(ON_SOURCING, ON_SOURCING_ANNOTATION),
        )
        // A function of two kinds is bound as neither: its problem names both.
        val paired = HandlerPairs.paired(root.simpleName.asString(), kinds, problems)
        val (commandFunctions, afterFunctions, sourcingFunctions) = kinds.map { it.functions - paired }
        val generatedPackage = root.packageName.asString()
        val commands = commandFunctions.mapNotNull { function ->
            commandBinding(function, generatedPackage, dependencies, problems, warnings)
        }
        commands.groupBy { it.command }.filterValues { it.size > 1 }.keys.forEach {
            problems += "two command functions handle $it"
        }
        val genericEvents = SourcingResolver.genericEvents(sourcingFunctions)
        problems += genericEvents.values
        val generic = genericEvents.keys.mapNotNull { it.sourceName() }.toSet()
        val sourcing = SourcingResolver.sourcingOf(sourcingFunctions, state, generic, problems)
        val commandTypes = commandFunctions.mapNotNull { firstParameterClass(it, unwrapCommand = true) }
        // A command could name its aggregate where it is not @Unaddressed and its aggregate's id is not its owner's.
        if (idSource != AggregateIdSource.OWNER.name) {
            commandFunctions.mapNotNull { function -> firstParameterClass(function, true)?.to(function) }
                .filterNot { (command, _) -> command.hasAnnotation(Unaddressed::class.java.name) }
                .groupBy({ it.first }, { it.second })
                .forEach { (command, handlers) ->
                    val creates = creationOf(command) != "NONE"
                    AggregateIdResolver.unmarkedId(
                        command,
                        handlers,
                        creates,
                        generatedPackage,
                        problems,
                        languageVersion,
                    )?.let { if (creates) problems += it else warnings += it }
                }
        }
        val afters = afterFunctions.mapNotNull { function ->
            AfterHookResolver.afterBinding(function, commandTypes, problems, warnings) { name, parameter ->
                argument(name, parameter, dependencies, problems)
            }
        }
        problems += SourcingResolver.producesProblems(commands, sourcing, generic)
        problems += SourcingResolver.yieldProblems(commands, afters, sourcing, generic)
        problems += LifecycleCompositions.problems(commands, afters, ownership, idSource)
        val eventTypes = sourcingFunctions.mapNotNull { firstParameterClass(it, unwrapCommand = false) }
        problems += annotationProblems(root, state, kinds, commandTypes, eventTypes)
        warnings += InternalSerializedProperties.warnings(root, state, commandTypes, eventTypes, problems)
        return Handlers(commands, sourcing, afters, genericEvents.keys.map { it.binaryName() })
    }

    /** The problems of the `@Alias` values of the aggregate's commands and events ([AliasCheck]). */
    private fun aliasProblems(
        aggregateName: String,
        commands: List<CommandBinding>,
        sourcing: List<SourcingBinding>,
    ): List<String> {
        val context = context()
        return commands.flatMap {
            val simpleName = AliasCheck.simpleName(it.type)
            AliasCheck.problems(
                "command",
                simpleName,
                it.commandName ?: simpleName,
                it.aliases,
                aggregateName,
                context
            )
        } + sourcing.flatMap {
            val simpleName = AliasCheck.simpleName(it.type)
            AliasCheck.problems("event", simpleName, it.eventName ?: simpleName, it.aliases, aggregateName, context)
        }
    }

    /**
     * The upgrades of the aggregate's events, from the module's `@Upgrade` functions and those written on an event's
     * class in a dependency; the problems of their chains, a missing chain included, go to [problems].
     */
    private fun upgradeBindings(
        sourcing: List<SourcingBinding>,
        generatedPackage: String,
        problems: MutableList<String>,
    ): List<UpgradeBinding> = sourcing.flatMap { event ->
        val (travelling, misplaced) = event.travelling.partition { it.event == event.event }
        problems += misplaced.flatMap { it.problems }
        val functions = upgrades.filter { it.event == event.event }
        claimedUpgrades += functions
        val chain = functions + travelling
        val simpleName = AliasCheck.simpleName(event.type)
        problems += UpgradeResolver.chainProblems(simpleName, event.revision, chain, generatedPackage)
        chain.sortedBy { it.from }.map { it.binding.copy(event = event.event) }
    }

    private fun KSClassDeclaration.joinedSimpleName(): String =
        generateSequence<KSDeclaration>(this) { it.parentDeclaration }
            .map { it.simpleName.asString() }
            .toList()
            .asReversed()
            .joinToString("")

    private fun KSClassDeclaration.isFramework(): Boolean =
        qualifiedName?.asString().orEmpty().let { name -> FRAMEWORK_PACKAGES.any { name.startsWith(it) } }

    private fun firstParameterClass(function: KSFunctionDeclaration, unwrapCommand: Boolean): KSClassDeclaration? {
        val type = function.parameters.firstOrNull()?.type?.resolveExpanded() ?: return null
        val unwrapped = if (unwrapCommand && type.declaration.qualifiedName?.asString() == COMMAND) {
            type.arguments.firstOrNull()?.type?.resolve() ?: return null
        } else {
            type
        }
        return unwrapped.declaration as? KSClassDeclaration
    }

    /**
     * What the processor does not recognize on the model's types: the root, its state, its commands and its events.
     * A handler of one of the [kinds] is a site of `@Name` of its own ([AnnotationSet.NameSites]), and so is one
     * the root or the state inherits without declaring it, which their own functions do not hold.
     */
    private fun annotationProblems(
        root: KSClassDeclaration,
        state: KSClassDeclaration,
        kinds: List<HandlerPairs.Kind>,
        commands: List<KSClassDeclaration>,
        events: List<KSClassDeclaration>,
    ): List<String> {
        val functionNamed = { function: KSFunctionDeclaration ->
            HANDLER_SITES[kinds.firstOrNull { function in it.functions }?.annotation] ?: NameSites.AGGREGATE_FUNCTION
        }
        val inherited = kinds.flatMap { it.functions }.distinct().filter {
            it.parentDeclaration != root && it.parentDeclaration != state
        }.flatMap {
            val owner = if (it in kinds.last().functions) state else root
            val where = "${if (owner == root) "aggregate root" else "state"} ${owner.simpleName.asString()}'s " +
                "function ${it.simpleName.asString()}"
            AnnotationSet.nameProblems(it, where, functionNamed(it))
        }
        val ofState = if (state != root) {
            AnnotationSet.problemsOfType(state, "state", NameSites.STATE, functionNamed, state = true)
        } else {
            emptyList()
        }
        val ofCommands = commands.distinct().filterNot { it.isFramework() }.flatMap {
            AnnotationSet.problemsOfType(it, "command", null, { NameSites.COMMAND_MEMBER }, command = true)
        }
        val ofEvents = events.distinct().filterNot { it.isFramework() }.flatMap {
            AnnotationSet.problemsOfType(it, "event", null, { NameSites.EVENT_MEMBER })
        }
        val ofRoot = AnnotationSet.problemsOfType(root, "aggregate root", null, functionNamed, state = state == root)
        return (ofRoot + ofState + inherited + ofCommands + ofEvents).distinct()
    }

    /** How [command] creates its aggregate: `REQUIRED` (`@CreateAggregate`), `ALLOWED` (`@AllowCreate`) or `NONE`. */
    private fun creationOf(command: KSClassDeclaration): String = when {
        command.hasAnnotation(CreateAggregate::class.java.name) -> "REQUIRED"
        command.hasAnnotation(AllowCreate::class.java.name) -> "ALLOWED"
        else -> "NONE"
    }

    private fun commandBinding(
        function: KSFunctionDeclaration,
        generatedPackage: String,
        dependencies: MutableMap<String, Dependency>,
        problems: MutableList<String>,
        warnings: MutableList<String>,
    ): CommandBinding? {
        val name = function.simpleName.asString()
        val parameters = function.parameters
        if (parameters.isEmpty()) return null.also { problems += "$name takes no command" }
        val declared = parameters.first().type.resolveExpanded()
        // `Command<X>` asks for the admitted command, not only its body X: the generated code passes the scope's.
        val admitted = declared.declaration.qualifiedName?.asString() == COMMAND
        val commandType = CommandTypeResolver.commandTypeOf(name, declared, admitted, problems) ?: return null
        val command = commandType.declaration as KSClassDeclaration
        if (command.hasAnnotation(Revision::class.java.name)) {
            problems += "command ${command.simpleName.asString()} is annotated @Revision: only events have revisions"
        }
        if (parameters.first().hasAnnotation(DependencyName::class.java.name)) {
            problems += "$name's command parameter is annotated @DependencyName: only a dependency parameter takes one"
        }
        val returnType = function.declaredReturn()
        val open = EventYield.openEvent(returnType)?.also { problems += EventYield.openProblem(name, it) }
        val returned = if (open == null) EventYield.of(returnType) else null
        val reactor = reactorReturn(function) != null
        // The function's @OnCommand, or the one of the function it overrides.
        val onCommand = function.annotatedIn(ON_COMMAND_ANNOTATION)?.argumentsOf(OnCommand::class, problems)
        val producesListed = declaredProduces(onCommand)
        // Beside a return type that names its events, produces lists the others: those a rejection carries.
        returned?.filter { it in producesListed }?.forEach {
            problems += "$name's @OnCommand(produces) lists $it, which its return type already names: list only the " +
                "events the return type does not, such as those a rejection carries"
        }
        unlistedEvents(function, open, returned, producesListed, problems)?.let { warnings += it }
        val creation = creationOf(command)
        val unaddressed = command.hasAnnotation(Unaddressed::class.java.name)
        val id = AggregateIdResolver.of(command, creation, unaddressed, generatedPackage, problems, languageVersion)
        return CommandBinding(
            command = commandType.render(),
            commandName = command.declaredName(problems),
            aliases = command.argumentsOf(Alias::class, problems)?.strings(AnnotationArguments.VALUE).orEmpty(),
            function = name,
            admitted = admitted,
            arguments = parameters.drop(1).mapNotNull { argument(name, it, dependencies, problems) },
            suspending = Modifier.SUSPEND in function.modifiers,
            reactor = reactor,
            creation = creation,
            unaddressed = unaddressed,
            internal = command.hasAnnotation(InternalCommand::class.java.name),
            aggregateId = id,
            occurredAt = OccurredAtResolver.of(command, creation, generatedPackage, problems, languageVersion),
            type = command.binaryName(),
            yields = returned?.plus(producesListed)?.distinct() ?: producesListed.ifEmpty { null },
            declaredProduces = producesListed,
            schedules = declaredSchedules(function, onCommand, problems),
            onDeleted = declaredOnDeleted(onCommand),
            description = Descriptions.of(command, problems),
            blocking = blocking(function, reactor, warnings),
        )
    }

    /** The events `@OnCommand(produces)` lists, of the function's [onCommand] read, by qualified name. */
    private fun declaredProduces(onCommand: AnnotationArguments?): List<String> =
        onCommand?.types(PRODUCES).orEmpty().mapNotNull { it.declaration.sourceName() }.distinct()

    /** `@OnCommand(onDeleted)`, of the function's [onCommand] read: false by default. */
    private fun declaredOnDeleted(onCommand: AnnotationArguments?): Boolean = onCommand?.boolean(ON_DELETED) ?: false

    /**
     * The command classes `@OnCommand(schedules)` lists, of [function]'s [onCommand] read, by binary name; one that
     * names no command class (`Any`, an interface or an abstract class that is not sealed) is a problem.
     */
    private fun declaredSchedules(
        function: KSFunctionDeclaration,
        onCommand: AnnotationArguments?,
        problems: MutableList<String>,
    ): List<String> =
        onCommand?.types(SCHEDULES).orEmpty().flatMap { type ->
            commandClassesOf(type).ifEmpty {
                problems += "${function.simpleName.asString()} schedules ${type.render()}, which is no command " +
                    "class: @OnCommand(schedules) names command classes, or a sealed type whose subclasses they are"
                emptyList()
            }
        }.map { it.binaryName() }.distinct()

    /**
     * The argument for a parameter after the command: the decide scope itself, or a dependency the model factory
     * takes, named by the parameter's `@DependencyName`. One type with one dependencyName, or none, is one
     * dependency, however many functions take it. Of Wow's types, only the services every host binds are dependencies
     * ([SERVICES]): a framework type of 9.x has no Wow 10 counterpart to pass, and no host passes any other.
     */
    private fun argument(
        function: String,
        parameter: KSValueParameter,
        dependencies: MutableMap<String, Dependency>,
        problems: MutableList<String>,
    ): String? {
        val type = parameter.type.resolveExpanded()
        val rendered = type.render()
        val dependencyName = parameter.dependencyName(problems)
        val where = "$function's parameter ${parameter.name?.asString()}"
        if (rendered == DECIDE_SCOPE) {
            if (dependencyName != null) {
                problems += "$where is annotated @DependencyName: the decide scope takes none"
            }
            return "this"
        }
        if (type.isError) {
            problems += "$where is of $rendered, which does not resolve"
            return null
        }
        if (NINE_X_ONLY.any { rendered.startsWith(it) }) {
            problems += "$function takes $rendered, a 9.x framework type with no Wow 10 counterpart"
            return null
        }
        val service = type.declaration.qualifiedName?.asString() in SERVICES
        if (!service && FRAMEWORK_PACKAGES.any { rendered.startsWith(it) }) {
            val services = SERVICES.joinToString { it.substringAfterLast('.') }
            problems += "$function takes $rendered, a Wow type no host binds: after its command, a function takes " +
                "the decide scope, the services every host binds ($services) and the domain's own"
            return null
        }
        if (parameter.hasDefault) {
            problems += "$where has a default value: the generated model passes every parameter after the command, " +
                "a dependency from the host, so it has none"
            return null
        }
        if (dependencyName != null && dependencyName.isBlank()) {
            problems += "$where has a blank @DependencyName: it names the dependency"
            return null
        }
        return dependencies.getOrPut(if (dependencyName == null) rendered else "$rendered@$dependencyName") {
            // Named as written, an alias's own name included: the generated factory's parameters are called by name.
            val written = parameter.type.resolve().declaration.simpleName.asString()
            val simple = written.withFirst(Char::lowercaseChar) + dependencyName?.let(::identifierSuffix).orEmpty()
            // Neither another parameter's name nor one the generated factory binds itself (ModelSource): the name it
            // has always taken when that is free (its class's, else suffixed with the count), else the next free one.
            val taken = dependencies.values.mapTo(HashSet()) { it.name } + FACTORY_NAMES
            val counted = if (dependencies.values.any { it.name == simple }) "$simple${dependencies.size}" else null
            val unique = (sequenceOf(simple) + listOfNotNull(counted) + generateSequence(2) { it + 1 }.map { "$simple$it" })
                .first { it !in taken }
            val erasure = type.declaration.sourceName()!!
            Dependency(unique, rendered, erasure, dependencyName, type.javaTypeOf(), type.namesModuleInternal())
        }.parameter
    }

    /** `"fx.primary"` gives `FxPrimary`, to name a named dependency's factory parameter. */
    private fun identifierSuffix(dependencyName: String): String =
        dependencyName.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
            .joinToString("") { it.withFirst(Char::uppercaseChar) }

    /** This non-empty name with its first character mapped by [first]. */
    private fun String.withFirst(first: (Char) -> Char): String = first(this[0]) + substring(1)

    /**
     * The functions of this class named [conventionalName] or carrying [annotation] (or overriding one that does). Not
     * only public: 9.x found package-private Java handlers too, and the generated model, in [generatedPackage], shares
     * their package. A private one annotated is a problem, as on a subscription processor: the generated model cannot
     * call it, and leaving it out would drop the handler silently. So is a Java package-private or protected one of
     * another package, a state's or a superclass's (#9847).
     */
    private fun KSClassDeclaration.functionsNamedOrAnnotated(
        conventionalName: String,
        annotation: String,
        generatedPackage: String,
        problems: MutableList<String>,
    ): List<KSFunctionDeclaration> {
        val found = getAllFunctions()
            .filter { it.simpleName.asString() == conventionalName || it.isAnnotatedOrOverrides(annotation) }
            .toList()
        found.filter { it.isPrivate() && it.isAnnotatedOrOverrides(annotation) }.forEach {
            problems += "${it.simpleName.asString()} is private and annotated @${annotation.substringAfterLast('.')}: " +
                "the generated model calls it, so it is public or internal"
        }
        // A Kotlin protected function is out of the generated model's reach; a Java one is in its package.
        val protected = found.filter { it.isKotlinProtected() }
        protected.forEach {
            problems += "${it.simpleName.asString()} is protected: the generated model calls it from outside the " +
                "class, so it is public or internal"
        }
        val otherPackage = found.filter { it.javaPackageReason(generatedPackage) != null }
        otherPackage.forEach {
            problems += "${it.simpleName.asString()} ${it.javaPackageReason(generatedPackage)}: the generated model, in " +
                "package $generatedPackage, calls it, so it is public"
        }
        return found.filterNot { it.isPrivate() || it in protected || it in otherPackage }
    }

    /**
     * Whether this function, or one it overrides, carries [annotation]. Inherited handlers bind with the type
     * arguments the root or state gives its superclass, a library's included (a reusable aggregate
     * such as wow-models' `Tree`); an annotation is not inherited by an override, so an override that leaves it out
     * still overrides a handler instead of silently dropping it.
     */
    private fun KSFunctionDeclaration.isAnnotatedOrOverrides(annotation: String): Boolean =
        generateSequence(this) { it.findOverridee() as? KSFunctionDeclaration }.any { it.hasAnnotation(annotation) }

    /**
     * The warning of a command [function] whose events neither its return type ([returned]) nor its `produces`
     * ([produces]) names: the Manifest lists none of them, so the kernel refuses no event it was not meant to produce.
     * It names the return type by its reference (`Decision`), which is what the author looks for in the source.
     * None for an [open] return type, refused already; nor where the function's source is not compiled here, since its
     * author is the one who lists them, and a library's `@Suppress` does not reach a subclass compiled against it. A
     * `@Suppress` without a value is one of [problems].
     */
    private fun unlistedEvents(
        function: KSFunctionDeclaration,
        open: KSClassDeclaration?,
        returned: List<String>?,
        produces: List<String>,
        problems: MutableList<String>,
    ): String? {
        if (open != null || returned != null || produces.isNotEmpty()) {
            return null
        }
        if (function.origin !in SOURCE || function.suppresses(UNLISTED_EVENTS, problems)) {
            return null
        }
        return "${function.simpleName.asString()} returns ${function.returnType}, which names no event " +
            "it produces, and lists none in @OnCommand(produces): the Manifest lists no event of it, so the kernel " +
            "does not refuse an event it was not meant to produce. List the events it may produce in " +
            "@OnCommand(produces = [...]); a function that only rejects or does nothing suppresses this with " +
            "@Suppress(\"$UNLISTED_EVENTS\")"
    }

    /** The JVM binary name of this class: `a.b.Outer$Inner` for a nested class. */
    private fun KSAnnotated.hasAnnotation(qualifiedName: String): Boolean = annotations.any { it.isOf(qualifiedName) }

    private companion object {
        /** What names the thing of each kind of handler instead of its `@Name`, by the kind's annotation. */
        val HANDLER_SITES = mapOf(
            ON_COMMAND_ANNOTATION to NameSites.COMMAND_FUNCTION,
            AFTER_COMMAND_ANNOTATION to NameSites.AFTER_HOOK,
            ON_SOURCING_ANNOTATION to NameSites.SOURCING_FUNCTION,
        )

        const val PRODUCES = "produces"
        const val SCHEDULES = "schedules"
        const val ON_DELETED = "onDeleted"

        /** The origins of a declaration whose source this compilation reads. */
        val SOURCE: Set<Origin> = setOf(Origin.KOTLIN, Origin.JAVA)

        /**
         * The name a command function suppresses the warning of a return type that names no event with, where it
         * lists none in `@OnCommand(produces)` either: one that only rejects or does nothing.
         */
        const val UNLISTED_EVENTS = "UnlistedEvents"

        /**
         * The names the generated factory binds itself (`ModelSource`): its own parameters and the lambdas' and the
         * builder's names its body reads. A domain service's parameter takes none of them, or it shadows one.
         */
        val FACTORY_NAMES: Set<String> =
            setOf("context", "configure", "state", "command", "event", "commit", "node", "it", "type")
    }
}
