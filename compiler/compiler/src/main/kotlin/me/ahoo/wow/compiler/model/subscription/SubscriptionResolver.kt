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

package me.ahoo.wow.compiler.model.subscription

import com.google.devtools.ksp.getConstructors
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.isInternal
import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.isPublic
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import me.ahoo.wow.api.annotation.Blocking
import me.ahoo.wow.api.annotation.OnEvent
import me.ahoo.wow.api.annotation.Projection
import me.ahoo.wow.api.annotation.Reactor
import me.ahoo.wow.api.annotation.Retry
import me.ahoo.wow.api.annotation.Saga
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.api.subscribe.SubscriptionContext
import me.ahoo.wow.compiler.model.aggregate.Dependency
import me.ahoo.wow.compiler.model.subscription.ReceiptHandlerResolver.receiptHandlers
import me.ahoo.wow.compiler.model.symbol.AnnotationSet
import me.ahoo.wow.compiler.model.symbol.ModelNameCheck
import me.ahoo.wow.compiler.model.symbol.annotatedIn
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.blocking
import me.ahoo.wow.compiler.model.symbol.declaredName
import me.ahoo.wow.compiler.model.symbol.dependencyName
import me.ahoo.wow.compiler.model.symbol.expandAliases
import me.ahoo.wow.compiler.model.symbol.handlerName
import me.ahoo.wow.compiler.model.symbol.innerReason
import me.ahoo.wow.compiler.model.symbol.isHandler
import me.ahoo.wow.compiler.model.symbol.isKotlinProtected
import me.ahoo.wow.compiler.model.symbol.isModuleInternal
import me.ahoo.wow.compiler.model.symbol.isOf
import me.ahoo.wow.compiler.model.symbol.javaPackageReason
import me.ahoo.wow.compiler.model.symbol.javaTypeOf
import me.ahoo.wow.compiler.model.symbol.namesModuleInternal
import me.ahoo.wow.compiler.model.symbol.renderInFull
import me.ahoo.wow.compiler.model.symbol.sourceName
import me.ahoo.wow.compiler.model.symbol.suppresses
import me.ahoo.wow.compiler.model.symbol.unreachableReason

/**
 * Reads a subscription processor and checks its shape:
 *
 * - the class has exactly one of `@Projection`, `@Reactor`, `@Saga`, and at least one `@OnEvent` function, none of
 *   them private, no two of them with the same name (each is the subscription `processor.function`);
 * - a handler takes a `StateEvent` and, optionally, the context of its kind (a projection's or a reactor's
 *   `SubscriptionContext`, a saga's `SagaContext`, or a context it extends: a saga's handler may take a
 *   `SubscriptionContext`), nothing else: the processor's dependencies are its constructor's;
 * - a projection's or a reactor's handler returns nothing; a saga's returns the commands it derives (a
 *   `CommandRequest`, or an `Iterable`, a `Sequence` or a `Flow` of them), or nothing (`Unit`: it derives none); any
 *   of them may instead return a Reactor publisher;
 * - `@OnEvent(aggregates)` names aggregates as `context.aggregate`, all of one context;
 * - only a saga's handler, of any kind, declares `@Sends` ([SendsResolver]): what it derives, schedules and calls,
 *   each a command class or a sealed type, which stands for its concrete subclasses. A handler that returns commands
 *   of no named class (`CommandRequest<*>`) declares what it derives; one that returns `Unit` declares none. A
 *   returned `CommandRequest<S>` of a sealed `S` derives the concrete subclasses of `S`;
 * - an `@OnRejected` or `@OnCommitted` handler is a saga's and no `@OnEvent` handler; what it takes and returns is
 *   [ReceiptHandlerResolver]'s;
 * - no annotation outside the annotation set ([AnnotationSet]);
 * - the generated binding can reach it: the class is concrete, not private, not generic, an `object` or constructed
 *   by a constructor that is not private or protected, whose parameters are domain services, each named by its `@DependencyName`;
 *   a handler's state type takes no type arguments.
 *
 * A handler a processor inherits is its handler, its annotations those of the function it overrides when the
 * override leaves them out ([annotatedIn]): a processor base class, in the module or a library, is read
 * only through the processors that extend it. So is a class-level `@Retry`: the processor's own, else the nearest
 * superclass's, taken whole ([RetryResolver.inherited]).
 *
 * What compiles but is likely wrong is a warning: `@Blocking` on a handler that returns a Reactor publisher, and a
 * receipt handler of a command class no handler of the saga derives or calls (including [SetSchedule] when a handler
 * declares `@Sends(schedules)`) ([unsentReceipts]).
 */
internal object SubscriptionResolver {
    private enum class Kind(val annotation: String, val context: Class<*>, val label: String) {
        PROJECT(Projection::class.java.name, SubscriptionContext::class.java, "@Projection"),
        REACT(Reactor::class.java.name, SubscriptionContext::class.java, "@Reactor"),
        SAGA(Saga::class.java.name, SagaContext::class.java, "@Saga"),
        ;

        /** The contexts a handler of this kind may take: its own, and the context interfaces it extends. */
        val contexts: Set<String> = contextsOf(context)
    }

    /** The annotations that make a class a subscription processor. */
    val KIND_ANNOTATIONS: List<String> = Kind.entries.map { it.annotation }

    /** The 9.x processor annotations: a class with one of them is read as a processor, to report it. */
    val REMOVED_KIND_ANNOTATIONS: List<String> = listOf("ProjectionProcessor", "EventProcessor", "StatelessSaga")
        .map { "${AnnotationSet.PACKAGE}.$it" }

    val ON_EVENT: String = OnEvent::class.java.name
    val ON_REJECTED: String = Receipt.REJECTED.annotation
    val ON_COMMITTED: String = Receipt.COMMITTED.annotation

    /** The annotations of a processor's handlers, whose `@Name` names them in their subscription. */
    private val HANDLERS = listOf(ON_EVENT, ON_REJECTED, ON_COMMITTED, ScheduleJobResolver.ON_SCHEDULE)
    private const val AGGREGATES = "aggregates"
    private const val START = "start"
    private const val SUBSCRIPTION = "subscription"

    /** The prefix of Wow's built-in subscriptions, which no processor's name takes. */
    private const val RESERVED_PREFIX = "wow."
    private val STATE_EVENT = StateEvent::class.java.name
    private val AGGREGATE_NAME = Regex("[^.\\s]+\\.[^.\\s]+")
    private val BLOCKING = Blocking::class.java.name
    private val RETRY = Retry::class.java.name
    private val REQUEST = CommandRequest::class.java.name
    private const val UNIT = "kotlin.Unit"
    private const val MONO = "reactor.core.publisher.Mono"
    private const val FLUX = "reactor.core.publisher.Flux"

    /** What a projection's or a reactor's `Mono` emits: nothing. */
    private val NOTHING = setOf(UNIT, "java.lang.Void")
    private const val DEPENDENCIES = "me.ahoo.wow.kernel.Dependencies"
    private val COMMAND_COLLECTIONS = setOf(
        "kotlin.collections.List",
        "kotlin.collections.Collection",
        "kotlin.collections.Iterable",
        "kotlin.collections.MutableList",
        "kotlin.collections.MutableCollection",
        "kotlin.collections.MutableIterable",
        "kotlin.collections.Set",
        "kotlin.collections.MutableSet",
        "kotlin.sequences.Sequence",
        "kotlinx.coroutines.flow.Flow",
    )

    /** The context of every handler of a saga: its `@OnEvent`, receipt and job handlers alike. */
    private val SAGA_CONTEXT = SagaContext::class.java.name

    private val EVENT_ONLY = setOf(ProcessorHandler.EVENT)

    /** Every handler context: none is a handler's first parameter. */
    private val CONTEXTS = setOf(SubscriptionContext::class.java.name, SAGA_CONTEXT)

    /** The system command implicitly derived when a saga handler declares `@Sends(schedules)` (`SagaContext.schedule`). */
    private val SET_SCHEDULE = CommandClass(
        binary = SetSchedule::class.java.name,
        source = SetSchedule::class.java.name,
    )

    /**
     * The problems of the annotations on [processor]'s own functions ([AnnotationSet]): `@Name` names a handler in its
     * subscription, and nothing on a function that is no handler.
     */
    private fun functionAnnotationProblems(processor: KSClassDeclaration, className: String): List<String> =
        processor.getDeclaredFunctions().toList().flatMap { function ->
            val handler = HANDLERS.any { function.isHandler(it) }
            val named = if (handler) null else AnnotationSet.NameSites.PROCESSOR_FUNCTION
            AnnotationSet.problemsOfFunction(function, "processor $className", named, processor = true)
        }

    fun resolve(
        processor: KSClassDeclaration,
        reactorTypes: Set<String>,
        events: ModuleEvents,
        targets: SagaTargets,
    ): SubscriptionBinding {
        val className = processor.simpleName.asString()
        val problems = AnnotationSet.problems(processor, "processor $className", processor = true).toMutableList()
        val declaredName = processor.declaredName(problems)
        val name = declaredName ?: className
        problems += nameProblems(className, declaredName)
        val processorRetry = RetryResolver.inherited(processor, "processor $className", problems)
        val kinds = Kind.entries.filter { kind -> processor.hasAnnotation(kind.annotation) }
        val kind = kinds.singleOrNull()
        problems += kindProblems(processor, className, kinds)
        val receiptFunctions = Receipt.entries.associateWith { receipt ->
            processor.getAllFunctions().filter { it.isHandler(receipt.annotation) }.toList()
        }
        // @OnEvent alone declares an event handler, whatever the function's name; a pair is the job's or a receipt's.
        val functions = processor.getAllFunctions().filter { ProcessorHandler.of(it) == EVENT_ONLY }.toList()
        // A saga's @OnSchedule jobs are handlers of their own.
        val jobFunctions = processor.getAllFunctions().filter { it.isHandler(ScheduleJobResolver.ON_SCHEDULE) }
            .toList()
        val allHandlerFunctions = (functions + receiptFunctions.values.flatten() + jobFunctions).distinct()
        problems += processorHandlerProblems(processor, className, name, kind, functions, jobFunctions, receiptFunctions, allHandlerFunctions)
        // The subscriptions are generated in the processor's package: a Java handler of another, a superclass's, that
        // Java scopes to its package is out of their reach (#9847).
        val generatedPackage = processor.packageName.asString()
        allHandlerFunctions.forEach { function ->
            function.javaPackageReason(generatedPackage)?.let { reason ->
                problems += "handler $className.${function.simpleName.asString()} $reason: the generated " +
                    "subscriptions, in package $generatedPackage, call it, so it is public"
            }
        }
        val jobs = ScheduleJobResolver.handlers(jobFunctions, className, name, kind?.name, reactorTypes, problems)
        val eventHandlers =
            resolveEventHandlers(className, name, kind, processorRetry, functions, allHandlerFunctions, reactorTypes, events, problems)
        val handlers = eventHandlers + jobs.map { it.copy(retry = it.retry?.over(processorRetry) ?: processorRetry) }
        val (rejections, commits) = Receipt.entries.map { receipt ->
            receiptHandlers(className, name, receipt, receiptFunctions.getValue(receipt), reactorTypes, problems)
        }
        val sagaSuppressed = kind == Kind.SAGA && processor.suppresses(UNORDERED_SAGA_HANDLERS, problems)
        val warnings = blockingPublishers(functions + receiptFunctions.values.flatten() + jobFunctions, reactorTypes) +
            unsentReceipts(name, handlers, rejections + commits) +
            if (kind == Kind.SAGA) UnorderedSagaHandlers.warnings(handlers, targets, sagaSuppressed) else emptyList()
        val isObject = processor.classKind == ClassKind.OBJECT
        val dependencies = resolveDependencies(processor, className, isObject, problems)
        return SubscriptionBinding(
            processor = processor.sourceName()!!,
            name = name,
            kind = kind?.name,
            handlers = handlers,
            problems = problems.distinct(),
            warnings = warnings,
            packageName = processor.packageName.asString(),
            simpleNames = generateSequence<KSDeclaration>(processor) { it.parentDeclaration }
                .map { it.simpleName.asString() }.toList().asReversed(),
            isObject = isObject,
            dependencies = dependencies,
            rejections = rejections,
            commits = commits,
            internal = processor.isModuleInternal() ||
                (!isObject && constructorOf(processor)?.isInternal() == true) ||
                dependencies.any { it.internal },
        )
    }

    private fun processorHandlerProblems(
        processor: KSClassDeclaration,
        className: String,
        name: String,
        kind: Kind?,
        functions: List<KSFunctionDeclaration>,
        jobFunctions: List<KSFunctionDeclaration>,
        receiptFunctions: Map<Receipt, List<KSFunctionDeclaration>>,
        allHandlerFunctions: List<KSFunctionDeclaration>,
    ): List<String> = buildList {
        if (functions.isEmpty() && jobFunctions.isEmpty()) {
            add("processor $className declares no @OnEvent function")
        }
        receiptFunctions.forEach { (receipt, receiptHandlers) ->
            addAll(receiptProblems(className, name, kind, receipt, receiptHandlers))
        }
        addAll(functionAnnotationProblems(processor, className))
        addAll(straySends(processor, className))
        addAll(sameNames(className, name, allHandlerFunctions))
    }

    private fun resolveDependencies(
        processor: KSClassDeclaration,
        className: String,
        isObject: Boolean,
        problems: MutableList<String>,
    ): List<Dependency> {
        problems += constructionProblems(processor, className, isObject)
        val dependencies = if (isObject) emptyList() else dependencies(processor, className, problems)
        if (dependencies.singleOrNull()?.erasure == DEPENDENCIES) {
            problems += "processor $className takes the host's Dependencies: a processor takes the services it uses, " +
                "which the generated handlers find in them"
        }
        return dependencies
    }

    /** The handlers among [functions] that are `@Blocking` but return a Reactor publisher ([blocking]). */
    private fun blockingPublishers(functions: List<KSFunctionDeclaration>, reactorTypes: Set<String>): List<String> =
        mutableListOf<String>().also { warnings ->
            functions.distinct().forEach {
                blocking(it, it.returnType?.resolve()?.qualifiedName() in reactorTypes, warnings)
            }
        }

    /**
     * The [receipts] handlers of the saga [name] that never run: each takes the receipts of a command class no handler
     * of the saga ([handlers], [receipts]) derives or calls, nor one of its subclasses. A handler with `@Sends(schedules)`
     * implicitly derives [SetSchedule] (for `SagaContext.schedule`), whereas the scheduled command classes themselves are
     * fired by the timer store rather than producing saga receipts. A misspelled or a stale type compiles, so the
     * handler is silently never called.
     */
    private fun unsentReceipts(
        name: String,
        handlers: List<HandlerBinding>,
        receipts: List<ReceiptBinding>,
    ): List<String> {
        val sends = handlers.map { it.sends } + receipts.map { it.sends }
        val scheduled = if (sends.any { it.schedules.isNotEmpty() }) listOf(SET_SCHEDULE) else emptyList()
        val sent = sends.flatMap { it.derives + it.calls } + scheduled
        return receipts.filter { receipt -> receipt.command != null && sent.none { it.isA(receipt.command) } }
            .groupBy { it.function }.map { (function, unsent) ->
                val nouns = unsent.singleOrNull()?.receipt?.nouns ?: "receipts"
                val command = unsent.first().let { it.commandSource ?: it.command }
                "handler $name.$function takes the $nouns of $command, which no handler of the saga derives or " +
                    "calls: it never runs; name a command the saga sends, or declare it with @Sends"
            }
    }

    /**
     * Two [handlers] of the processor [name] with one subscription name, their `@Name` or else their own (#6830), which
     * would be one subscription. Overloads that `@Name` keeps apart are two.
     */
    private fun sameNames(className: String, name: String, handlers: List<KSFunctionDeclaration>): List<String> =
        handlers.distinct().groupBy { it.handlerName("", mutableListOf()) }.filterValues { it.size > 1 }
            .map { (handler, functions) ->
                "processor $className has two handlers named $handler " +
                    "(${functions.joinToString { it.simpleName.asString() }}): each is the subscription $name.$handler"
            }

    /**
     * Groups `@OnEvent(subscription = "…")` members of a saga into one shared [HandlerBinding] per subscription name,
     * preserving source declaration order, and checks every shared-subscription invariant: the shared name differs from
     * every handler name of the processor, has at least two members, and all members agree on source aggregates, state
     * type, `start` and retry budget.
     */
    private fun groupSharedHandlers(
        className: String,
        processorName: String,
        handlers: List<HandlerBinding>,
        allHandlerNames: Set<String>,
        rawSharedCounts: Map<String, Int>,
        problems: MutableList<String>,
    ): List<HandlerBinding> {
        val grouped = handlers.filter { it.sharedSubscription != null }.groupBy { it.sharedSubscription!! }
        val emitted = HashSet<String>()
        val result = ArrayList<HandlerBinding>()
        handlers.forEach { handler ->
            val shared = handler.sharedSubscription
            if (shared == null) {
                result += handler
                return@forEach
            }
            if (!emitted.add(shared)) {
                return@forEach
            }
            val members = grouped.getValue(shared)
            val before = problems.size
            if (shared in allHandlerNames) {
                problems += "processor $className declares shared subscription $shared, which is also a handler " +
                    "name of $className: choose a subscription name that differs from every handler name"
            }
            if ((rawSharedCounts[shared] ?: members.size) < 2) {
                problems += "processor $className declares shared subscription $shared with only one member " +
                    "(${members.single().function}): a shared subscription requires at least two @OnEvent handlers"
            }
            if (members.size >= 2) {
                sharedMemberProblems("$processorName.$shared", members, problems)
            }
            if (problems.size == before && members.size >= 2) {
                result += sharedHandler(processorName, shared, members)
            }
        }
        return result
    }

    private fun sharedMemberProblems(
        where: String,
        members: List<HandlerBinding>,
        problems: MutableList<String>,
    ) {
        val aggregateSets = members.map { it.aggregates.distinct().sorted() }.distinct()
        val peerFlags = members.map { it.event?.peerEvents.orEmpty().isNotEmpty() }.distinct()
        if (aggregateSets.size > 1 || peerFlags.size > 1) {
            problems += "shared subscription $where has members reading different source aggregates: every member " +
                "of a shared subscription must read the same source aggregates"
        }
        val stateTypes = members.map { it.state to it.nullableState }.distinct()
        if (stateTypes.size > 1) {
            val described = stateTypes.joinToString { (state, nullable) ->
                (state ?: "*") + if (state != null && nullable) "?" else ""
            }
            problems += "shared subscription $where has members with different state types ($described): every " +
                "member of a shared subscription must declare the same state type"
        }
        if (members.map { it.start }.distinct().size > 1) {
            problems += "shared subscription $where has members with different @OnEvent(start) settings: every " +
                "member of a shared subscription must declare the same start"
        }
        if (members.map { it.retry?.normalized() }.distinct().size > 1) {
            problems += "shared subscription $where has members with different @Retry budgets: every member of a " +
                "shared subscription must share the same retry budget"
        }
    }

    private fun RetryBinding.normalized(): RetryBinding = copy(
        recoverable = recoverable?.sorted(),
        unrecoverable = unrecoverable?.sorted(),
        systemic = systemic?.sorted(),
    )

    private fun sharedHandler(
        processorName: String,
        shared: String,
        members: List<HandlerBinding>,
    ): HandlerBinding {
        val first = members.first()
        return HandlerBinding(
            function = shared,
            subscription = "$processorName.$shared",
            callee = shared,
            state = first.state,
            nullableState = first.nullableState,
            context = members.any { it.context },
            suspending = members.any { it.suspending },
            reactor = members.any { it.reactor },
            blocking = members.any { it.blocking },
            aggregates = first.aggregates.distinct().sorted(),
            sends = SendsBinding(
                derives = members.flatMap { it.sends.derives }.distinctBy { it.binary },
                schedules = members.flatMap { it.sends.schedules }.distinctBy { it.binary },
                calls = members.flatMap { it.sends.calls }.distinctBy { it.binary },
            ),
            start = first.start,
            retry = first.retry,
            members = members,
            suppressUnordered = members.any { it.suppressUnordered },
        )
    }

    /** `@Sends` on a function of [processor] that is no handler: it declares what nothing sends. */
    private fun straySends(processor: KSClassDeclaration, className: String): List<String> =
        processor.getAllFunctions().filter { it.isHandler(SendsResolver.SENDS) && ProcessorHandler.of(it).isEmpty() }
            .map {
                "processor $className's function ${it.simpleName.asString()} declares @Sends but is no handler: " +
                    "@Sends goes on a saga's @OnEvent, @OnRejected, @OnCommitted or @OnSchedule handler"
            }.toList()

    /**
     * The problems of the name of the processor [className], its `@Name` [declared] or else its class's: one that
     * takes the prefix of Wow's built-in subscriptions, and one that is no name ([ModelNameCheck]).
     */
    private fun nameProblems(className: String, declared: String?): List<String> {
        val name = declared ?: className
        val reserved = if (name == RESERVED_PREFIX.dropLast(1) || name.startsWith(RESERVED_PREFIX)) {
            "processor $className is named '$name': its subscriptions would be named $RESERVED_PREFIX…, " +
                "the prefix of Wow's built-in subscriptions; give it a @Name of its own"
        } else {
            null
        }
        return listOfNotNull(reserved, ModelNameCheck.problem("processor $className", declared, className))
    }

    private fun kindProblems(processor: KSClassDeclaration, className: String, kinds: List<Kind>): List<String> = when {
        kinds.isEmpty() -> ProcessorBases.kindlessProblems(processor, className)

        kinds.size > 1 -> listOf(
            "processor $className is ${kinds.joinToString(" and ") { it.label }}: a processor is of exactly one kind",
        )

        else -> emptyList()
    }

    /**
     * [receipt] handlers that are `@OnEvent` handlers too, or of both receipt kinds, or annotated `@Retry`, or of a
     * processor that is not a saga.
     */
    private fun receiptProblems(
        className: String,
        name: String,
        kind: Kind?,
        receipt: Receipt,
        functions: List<KSFunctionDeclaration>,
    ): List<String> = buildList {
        functions.filter { it.isHandler(ON_EVENT) }.forEach {
            add(
                "handler $name.${it.simpleName.asString()} is both @OnEvent and ${receipt.label}: a handler takes " +
                    "either a state event or a ${receipt.noun}",
            )
        }
        functions.filter { it.isHandler(RETRY) }.forEach {
            add(
                "handler $name.${it.simpleName.asString()} is annotated @Retry: an ${receipt.label} handler takes " +
                    "the budget of where its receipt arrives, the @OnEvent handler that derived the command for one " +
                    "of the saga's own context, the host's retry of wow.receipts.<context> for one from another " +
                    "context; @Retry goes on that @OnEvent handler or its processor",
            )
        }
        if (functions.isNotEmpty() && kind != null && kind != Kind.SAGA) {
            add(
                "processor $className is a ${kind.label} with ${receipt.label} handlers: only a @Saga derives " +
                    "commands, whose ${receipt.nouns} it handles",
            )
        }
    }

    /** Whether the generated binding can construct [processor], or use it when it [isObject]. */
    private fun constructionProblems(
        processor: KSClassDeclaration,
        className: String,
        isObject: Boolean
    ): List<String> =
        buildList {
            val concrete = processor.classKind == ClassKind.CLASS || isObject
            // A sealed class is extended only, as an abstract one is: its constructor is protected (#7752).
            if (!concrete || ProcessorBases.isBaseClass(processor)) {
                add(
                    "processor $className is not a concrete class or an object: the generated subscriptions construct it"
                )
            }
            processor.unreachableReason()?.let { reason ->
                add("processor $className $reason: the generated subscriptions construct it")
            }
            processor.innerReason()?.let { reason ->
                add(
                    "processor $className $reason: the generated subscriptions construct it with no instance of the " +
                        "class around it, so it is a top-level or nested (static) class",
                )
            }
            if (processor.typeParameters.isNotEmpty()) {
                add("processor $className has type parameters: the generated subscriptions construct it")
            }
            val constructor = if (isObject) null else constructorOf(processor)
            if (!isObject) constructorProblem(processor, className)?.let(::add)
            if (constructor != null) {
                if (constructor.isPrivate()) {
                    add("processor $className's constructor is private: the generated subscriptions construct it")
                } else if (constructor.isKotlinProtected() && !ProcessorBases.isBaseClass(processor)) {
                    add(
                        "processor $className's constructor is protected: the generated subscriptions construct it " +
                            "from outside the class, so it is public or internal",
                    )
                }
            }
        }

    /**
     * The constructor the generated subscriptions build [processor] with, as its source determines it (#9848): its
     * Kotlin primary constructor; else its only public constructor; else its only non-private one; else its only one.
     * Null when it has none, or when its source determines none ([constructorProblem]). Every parameter of it is a
     * dependency the host gives, one with a default value included: a default serves only code that constructs the
     * processor itself, such as a test.
     */
    private fun constructorOf(processor: KSClassDeclaration): KSFunctionDeclaration? {
        processor.primaryConstructor?.let { return it }
        val constructors = processor.getConstructors().toList()
        return constructors.singleOrNull { it.isPublic() }
            ?: constructors.filterNot { it.isPrivate() }.singleOrNull()
            ?: constructors.singleOrNull()
    }

    /**
     * That [processor]'s source determines no constructor ([constructorOf]): it has several, none of them a Kotlin
     * primary constructor, and more than one public, or no public and more than one non-private. On `main` the first
     * declared was called.
     */
    private fun constructorProblem(processor: KSClassDeclaration, className: String): String? {
        val constructors = processor.getConstructors().toList()
        if (constructors.isEmpty() || constructorOf(processor) != null) return null
        val listed = constructors.joinToString { constructor ->
            constructor.parameters.joinToString(prefix = "$className(", postfix = ")") {
                it.type.resolve().renderInFull()
            }
        }
        return "processor $className has the constructors $listed, and its source does not say which the generated " +
            "subscriptions call: leave one public, the others private, internal or package-private"
    }

    /**
     * The constructor parameters of [processor], each a domain service the host's `Dependencies` gives by its type
     * and, when the parameter has a `@DependencyName`, by that name.
     */
    private fun dependencies(
        processor: KSClassDeclaration,
        className: String,
        problems: MutableList<String>,
    ): List<Dependency> = constructorOf(processor)?.parameters.orEmpty().mapIndexed { index, parameter ->
        val type = parameter.type.resolve()
        val dependencyName = parameter.dependencyName(problems)
        if (dependencyName != null && dependencyName.isBlank()) {
            // A constructor's parameter always has a name.
            problems += "processor $className's parameter ${parameter.name!!.asString()} has a blank " +
                "@DependencyName: it names the dependency"
        }
        val name = parameter.name?.asString() ?: "dependency$index"
        Dependency(
            name,
            type.renderInFull(),
            type.declaration.sourceName()!!,
            dependencyName,
            type.javaTypeOf(),
            type.namesModuleInternal(),
        )
    }

    private fun handler(
        function: KSFunctionDeclaration,
        processor: String,
        kind: Kind?,
        reactorTypes: Set<String>,
        events: ModuleEvents,
        problems: MutableList<String>,
    ): HandlerBinding? {
        val callee = function.simpleName.asString()
        val where = "handler $processor.$callee"
        val count = problems.size
        val name = function.handlerName(where, problems)
        if (function.isPrivate()) {
            problems += "$where is private: the generated subscription calls it"
        }
        if (function.isKotlinProtected()) {
            problems += "$where is protected: the generated subscription calls it from outside the class, so it is " +
                "public or internal"
        }
        val parameters = function.parameters.map { it.type.resolve() }
        problems += parameterProblems(where, parameters, kind)
        val first = parameters.firstOrNull()
        val context = parameters.getOrNull(1)
        val returned = function.returnType?.resolve()
        val reactor = returned?.qualifiedName() in reactorTypes
        if (kind != null && returned != null) {
            returnProblem(kind, returned, reactor)?.let { problems += "$where $it" }
        }
        // The handler's @OnEvent, or the one of the function it overrides.
        val onEvent = function.annotatedIn(ON_EVENT)?.argumentsOf(OnEvent::class, problems)
        val aggregates = onEvent?.strings(AGGREGATES).orEmpty()
        val sharedSubscription = onEvent?.string(SUBSCRIPTION)?.takeIf { it.isNotEmpty() }
        if (sharedSubscription != null) {
            problems += sharedSubscriptionProblems(where, sharedSubscription, kind, first)
        }
        val sends = SendsResolver.resolve(function, where, kind == Kind.SAGA, kind?.label, returned, reactor, problems)
        problems += sourceProblems(where, aggregates)
        val retry = RetryResolver.read(function.annotatedIn(RETRY) ?: function, where, problems)
        // BEGINNING or END when the handler declares it, null for DEFAULT.
        val start = onEvent?.enumName(START)?.takeIf { it != OnEvent.Start.DEFAULT.name }
        val suppressUnordered = kind == Kind.SAGA && function.suppresses(UNORDERED_SAGA_HANDLERS, problems)
        if (problems.size > count) {
            return null
        }
        val handler = HandlerBinding(
            function = name,
            subscription = "$processor.$name",
            callee = callee,
            state = null,
            context = context != null,
            suspending = Modifier.SUSPEND in function.modifiers,
            reactor = reactor,
            blocking = function.isHandler(BLOCKING),
            aggregates = aggregates,
            sends = sends,
            start = start,
            retry = retry,
            sharedSubscription = sharedSubscription,
            suppressUnordered = suppressUnordered,
        )
        if (first!!.qualifiedName() != STATE_EVENT) {
            // A handler of each event of a type, of the aggregate whose events they are.
            val parameter = TypedEventResolver.resolve(where, first, aggregates, events, problems) ?: return null
            return handler.copy(state = parameter.state, nullableState = parameter.nullableState, event = parameter)
        }
        return streamHandler(handler, where, first, problems)
    }

    private fun resolveEventHandlers(
        className: String,
        processorName: String,
        kind: Kind?,
        processorRetry: RetryBinding?,
        functions: List<KSFunctionDeclaration>,
        allHandlerFunctions: List<KSFunctionDeclaration>,
        reactorTypes: Set<String>,
        events: ModuleEvents,
        problems: MutableList<String>,
    ): List<HandlerBinding> {
        val allHandlerNames = allHandlerFunctions.mapTo(HashSet()) { it.handlerName("", mutableListOf()) }
        val rawSharedCounts = functions.mapNotNull { function ->
            function.annotatedIn(ON_EVENT)?.argumentsOf(OnEvent::class, mutableListOf())
                ?.string(SUBSCRIPTION)?.takeIf { it.isNotEmpty() }
        }.groupingBy { it }.eachCount()
        val resolvedEventHandlers = functions.mapNotNull {
            handler(it, processorName, kind, reactorTypes, events, problems)
        }.map { it.copy(retry = it.retry?.over(processorRetry) ?: processorRetry) }
        return groupSharedHandlers(
            className,
            processorName,
            resolvedEventHandlers,
            allHandlerNames,
            rawSharedCounts,
            problems,
        )
    }

    private fun sharedSubscriptionProblems(
        where: String,
        sharedSubscription: String,
        kind: Kind?,
        first: KSType?,
    ): List<String> = buildList {
        if (kind != null && kind != Kind.SAGA) {
            add(
                "$where declares @OnEvent(subscription = \"$sharedSubscription\"): only a @Saga's " +
                    "@OnEvent handlers may share a subscription",
            )
        }
        NameRules.nameProblem(sharedSubscription)?.let { problem ->
            add("@OnEvent(subscription = \"$sharedSubscription\") of $where $problem. Write a name of that form.")
        }
        if (first?.qualifiedName() == STATE_EVENT) {
            add(
                "$where declares @OnEvent(subscription = \"$sharedSubscription\") and takes a " +
                    "StateEvent: a shared subscription's members handle each event (StateTypedEvent<S, E> or E)",
            )
        }
    }

    /** [handler] of the whole stream, the `StateEvent<S>` it takes [first]: `S` takes no type arguments. */
    private fun streamHandler(
        handler: HandlerBinding,
        where: String,
        first: KSType,
        problems: MutableList<String>,
    ): HandlerBinding? {
        val stateType = first.arguments.firstOrNull()?.type?.resolve()?.expandAliases()
        if (stateType != null && stateType.arguments.isNotEmpty()) {
            problems += "$where takes a StateEvent of ${stateType.renderInFull()}: an aggregate's state takes no " +
                "type arguments"
            return null
        }
        return handler.copy(
            state = stateType?.declaration?.sourceName(),
            nullableState = stateType == null || stateType.isMarkedNullable,
        )
    }

    /** `@OnEvent(aggregates)`: each `context.aggregate`, all of one context. */
    private fun sourceProblems(where: String, aggregates: List<String>): List<String> = buildList {
        aggregates.filterNot { AGGREGATE_NAME.matches(it) }.forEach {
            add("$where reads the aggregate \"$it\": @OnEvent(aggregates) names each as context.aggregate")
        }
        val contexts = aggregates.map { it.substringBefore('.') }.distinct()
        if (contexts.size > 1) {
            add(
                "$where reads aggregates of the contexts ${contexts.joinToString(" and ")}: a handler reads the " +
                    "aggregates of one context",
            )
        }
    }

    private fun parameterProblems(where: String, parameters: List<KSType>, kind: Kind?): List<String> = buildList {
        val first = parameters.firstOrNull()
        if (first == null || first.qualifiedName() in CONTEXTS) {
            add(
                "$where must take a $STATE_EVENT, a StateTypedEvent or an event first, not " +
                    "${first?.qualifiedName() ?: "nothing"}: a handler receives the committed stream, or each of its " +
                    "events of a type, with the state after it",
            )
        }
        val context = parameters.getOrNull(1)?.qualifiedName()
        if (context != null && kind != null && context !in kind.contexts) {
            add(
                "$where takes $context: a ${kind.label} handler takes a ${kind.context.name}, or a context it " +
                    "extends, after the state event, if anything",
            )
        }
        if (context != null && kind == null && context !in CONTEXTS) {
            add("$where takes $context: a handler takes its kind's context after the state event, if anything")
        }
        if (parameters.size > 2) {
            add(
                "$where takes ${parameters.size} parameters: a handler takes (StateEvent[, context]), or a StateTypedEvent or an event instead of the StateEvent; the " +
                    "processor's dependencies are its constructor's",
            )
        }
    }

    /**
     * Why a handler of [kind] may not return [returned], a Reactor publisher when [reactor]; null when it may. A
     * publisher is checked by what it emits: a saga's a `Mono` or a `Flux` of command requests, a projection's or a
     * reactor's a `Mono<Void>` or a `Mono<Unit>`, which completes when the handling does.
     */
    private fun returnProblem(kind: Kind, returned: KSType, reactor: Boolean): String? {
        val name = returned.qualifiedName()
        if (reactor) {
            return publisherProblem(kind, name, returned)
        }
        return if (kind == Kind.SAGA) {
            val element = returned.arguments.firstOrNull()?.type?.resolve()?.qualifiedName()
            val commands = name == UNIT || name == REQUEST || (name in COMMAND_COLLECTIONS && element == REQUEST)
            if (commands) {
                null
            } else {
                "returns $name: a @Saga handler returns the commands it derives, a $REQUEST or an Iterable, a " +
                    "Sequence or a Flow of them, or Unit for none"
            }
        } else {
            if (name == UNIT) null else "returns $name: a ${kind.label} handler returns nothing"
        }
    }

    /** Why a saga's handler may not return [returned], a Reactor publisher when [reactor]; null when it may. */
    internal fun sagaReturnProblem(returned: KSType, reactor: Boolean): String? = returnProblem(
        Kind.SAGA,
        returned,
        reactor
    )

    private fun publisherProblem(kind: Kind, name: String?, returned: KSType): String? {
        val element = returned.arguments.firstOrNull()?.type?.resolve()?.qualifiedName()
        val (allowed, problem) = if (kind == Kind.SAGA) {
            ((name == MONO || name == FLUX) && element == REQUEST) to
                "a @Saga handler that returns a publisher returns a Mono or a Flux of $REQUEST, the commands it derives"
        } else {
            (name == MONO && element in NOTHING) to
                "a ${kind.label} handler that returns a publisher returns Mono<Void> or Mono<Unit>, which completes " +
                "when its handling does"
        }
        return if (allowed) null else "returns ${returned.renderInFull()}: $problem"
    }

    private fun KSType.qualifiedName(): String? = declaration.qualifiedName?.asString()

    private fun com.google.devtools.ksp.symbol.KSAnnotated.hasAnnotation(qualifiedName: String): Boolean =
        annotations.any { it.isOf(qualifiedName) }
}

/** [context] and the context interfaces it extends, by their names: a handler may take any of them. */
internal fun contextsOf(context: Class<*>): Set<String> =
    linkedSetOf(context.name) + context.interfaces.flatMap { contextsOf(it) }
