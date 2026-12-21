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

import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import me.ahoo.wow.api.annotation.Alias
import me.ahoo.wow.api.annotation.Revision
import me.ahoo.wow.compiler.model.symbol.AnnotationArguments
import me.ahoo.wow.compiler.model.symbol.Descriptions
import me.ahoo.wow.compiler.model.symbol.GenericPayloads
import me.ahoo.wow.compiler.model.symbol.ModelNames.ANY_TYPES
import me.ahoo.wow.compiler.model.symbol.ModelNames.BLOCKING
import me.ahoo.wow.compiler.model.symbol.ModelNames.EVENT_STREAM
import me.ahoo.wow.compiler.model.symbol.ModelNames.FRAMEWORK_PACKAGES
import me.ahoo.wow.compiler.model.symbol.ModelNames.SYSTEM_EVENTS
import me.ahoo.wow.compiler.model.symbol.annotatedIn
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.binaryName
import me.ahoo.wow.compiler.model.symbol.concreteClasses
import me.ahoo.wow.compiler.model.symbol.declaredName
import me.ahoo.wow.compiler.model.symbol.expandedInFull
import me.ahoo.wow.compiler.model.symbol.innerReason
import me.ahoo.wow.compiler.model.symbol.isOpenConcrete
import me.ahoo.wow.compiler.model.symbol.render
import me.ahoo.wow.compiler.model.symbol.renderInFull
import me.ahoo.wow.compiler.model.symbol.resolveExpanded

/** The sourcing functions of an aggregate's state, and the events its handlers produce. */
internal object SourcingResolver {
    /**
     * `@OnCommand(produces)` lists events of the aggregate only. A class with type parameters a sourcing function
     * takes, of [generic] by source name, is refused there ([genericEvents]), and not again here.
     */
    fun producesProblems(
        commands: List<CommandBinding>,
        sourcing: List<SourcingBinding>,
        generic: Set<String>,
    ): List<String> {
        // A system event is always one: a command composes a lifecycle event beside its own.
        val events = sourcing.map { it.event }.toSet() + SYSTEM_EVENTS
        return commands.flatMap { command ->
            command.declaredProduces.filterNot { it in events || it.isIn(generic) }.map {
                "@OnCommand(produces) of ${command.function}(${command.command}) lists $it, which is not an event " +
                    "of the aggregate: no sourcing function takes it"
            }
        }
    }

    /**
     * What a command function or an after hook produces, as its return type says ([EventYield]), is an event of the
     * aggregate: the kernel cannot evolve the state with an event no sourcing function takes, so every
     * such command would fail at run time. A system event (lifecycle, schedule) is always one, and a class with type
     * parameters a sourcing function takes, of [generic] by source name, is refused there ([genericEvents]), and not
     * again here.
     */
    fun yieldProblems(
        commands: List<CommandBinding>,
        afters: List<AfterBinding>,
        sourcing: List<SourcingBinding>,
        generic: Set<String>,
    ): List<String> {
        val events = sourcing.map { it.event }.toSet() + SYSTEM_EVENTS
        fun String.isEvent() = this in events || isIn(generic)
        val fix = "no sourcing function takes it; add one to the state, an empty one when the event changes nothing"
        // Events listed in `@OnCommand(produces)` are checked on their own ([producesProblems]).
        return commands.flatMap { command ->
            val declared = command.declaredProduces.toSet()
            command.yields.orEmpty().filterNot { it in declared || it.isEvent() }.map {
                "${command.function}(${command.command}) produces $it, which is not an event of the aggregate: $fix"
            }
        } + afters.flatMap { after ->
            after.yields.orEmpty().filterNot { it.isEvent() }.map {
                "after hook ${after.function} produces $it, which is not an event of the aggregate: $fix"
            }
        }
    }

    /** Whether this event, as a source name with or without its type arguments, is one of the [generic] classes. */
    private fun String.isIn(generic: Set<String>): Boolean = substringBefore('<') in generic

    /**
     * The event classes with type parameters the sourcing [functions] take, directly or as a sealed type's concrete
     * subclass, each with the problem that refuses it at the first function taking it: an event is stored and read
     * back by its class alone ([GenericPayloads]). One class is refused once, however many functions or
     * instantiations take it.
     */
    fun genericEvents(functions: List<KSFunctionDeclaration>): Map<KSClassDeclaration, String> {
        val refused = functions.flatMap { function ->
            val type = function.parameters.firstOrNull()?.type?.resolveExpanded() ?: return@flatMap emptyList()
            val event = type.declaration as? KSClassDeclaration ?: return@flatMap emptyList()
            concreteClasses(event).filter(GenericPayloads::isGeneric).map { generic ->
                val site = "sourcing function ${function.simpleName.asString()}"
                generic to GenericPayloads.eventProblem(site, type.render(), generic.takeIf { it != event })
            }
        }
        return refused.distinctBy { (event, _) -> event }.toMap()
    }

    /**
     * The bindings of the sourcing [functions] of [state]. A function taking a sealed type evolves each of its
     * concrete subclasses, those another function takes by their own class aside; one taking any other
     * interface or abstract class is a problem: the kernel finds a sourcing function by the event's exact class.
     * An event class of [generic], source names of [genericEvents], is refused, and its functions are not compared.
     */
    fun sourcingOf(
        functions: List<KSFunctionDeclaration>,
        state: KSClassDeclaration,
        generic: Set<String>,
        problems: MutableList<String>,
    ): List<SourcingBinding> {
        val bound = functions.map { function -> function to sourcingBinding(function, state, problems) }
        // A class of [generic] is refused once, not again as two evolve functions of two of its instantiations.
        val direct = bound.filter { (_, binding) -> binding != null && !binding.sealed }.map { it.second!! }
            .filterNot { it.event.isIn(generic) }
        // Two of one event would be two evolve functions of it, which the kernel refuses when the host builds the
        // model (#6836): refused here instead, as the host words it.
        direct.groupBy { it.event }.filterValues { it.size > 1 }.forEach { (event, twice) ->
            problems += "${state.simpleName.asString()} declares two evolve functions for $event: the sourcing " +
                "functions ${twice.joinToString { it.function }} both take it; keep one"
        }
        val expanded = bound.mapNotNull { it.second }.filter { it.sealed }.flatMap { sealed ->
            sealedEvents(sealed.declaration!!, sealed.function, problems)
                .filterNot { event -> direct.any { it.event == event.render() } }
                .map { event ->
                    eventBinding(event, sealed.function, sealed.returnsState, sealed.commit, problems).also {
                        revisionProblem(event, it)?.let(problems::add)
                        innerProblem(event, sealed.function)?.let(problems::add)
                    }
                }
        }
        expanded.groupBy { it.event }.filterValues { it.size > 1 }.forEach { (event, twice) ->
            problems += "the sourcing functions ${twice.joinToString { it.function }} both take $event, through " +
                "sealed types: give $event a sourcing function of its own"
        }
        return direct.distinctBy { it.event } + expanded.distinctBy { it.event }
    }

    /**
     * The concrete classes of the sealed [type], its sealed subclasses' included, each once, though two sealed parents
     * share it (#6835). A subclass that is neither sealed nor a concrete class (an interface, an abstract class) is one
     * of [problems], as when [function] takes it directly: the kernel finds a sourcing function by its event's class,
     * and that subclass's own subclasses are not listed.
     */
    fun sealedEvents(
        type: KSClassDeclaration,
        function: String,
        problems: MutableList<String>
    ): List<KSClassDeclaration> =
        type.getSealedSubclasses().flatMap { sub ->
            when {
                Modifier.SEALED in sub.modifiers -> sealedEvents(sub, function, problems).asSequence()
                sub.classKind == ClassKind.INTERFACE || Modifier.ABSTRACT in sub.modifiers -> {
                    problems += "sourcing function $function takes ${type.render()}, whose subclass " +
                        "${sub.render()} is not a concrete class: the kernel finds a sourcing function by its " +
                        "event's class, so make ${sub.render()} sealed too, or take its events by their own classes"
                    emptySequence()
                }

                sub.isOpenConcrete() -> {
                    problems += "sourcing function $function takes ${type.render()}, whose subclass " +
                        "${sub.render()} is an open (non-final) class: the kernel finds a sourcing function by " +
                        "its event's class, so a subclass of ${sub.simpleName.asString()} would not be handled " +
                        "under it. Make ${sub.render()} final (or sealed too)"
                    emptySequence()
                }

                else -> sequenceOf(sub)
            }
        }.distinct().toList()

    fun KSClassDeclaration.render(): String = asStarProjectedType().render()

    fun sourcingBinding(
        function: KSFunctionDeclaration,
        state: KSClassDeclaration,
        problems: MutableList<String>,
    ): SourcingBinding? {
        val name = function.simpleName.asString()
        parametersProblem(function, name)?.let {
            problems += it
            return null
        }
        val commit = function.parameters.size == 2
        if (Modifier.SUSPEND in function.modifiers) {
            problems += "sourcing function $name suspends: evolving does no I/O"
        }
        if (function.annotatedIn(BLOCKING) != null) {
            problems += "sourcing function $name is annotated @Blocking: evolving does no I/O"
        }
        val eventType = function.parameters.first().type.resolveExpanded()
        val event = eventType.declaration as? KSClassDeclaration
        val returnsState = returnsState(function, name, state, problems)
        if (event == null || event.qualifiedName?.asString() in ANY_TYPES) {
            problems += "sourcing function $name takes ${eventType.render()}: a sourcing function takes the class of " +
                "its event"
            return null
        }
        val rendered = eventType.render()
        if (rendered !in SYSTEM_EVENTS && FRAMEWORK_PACKAGES.any { rendered.startsWith(it) }) {
            problems += "sourcing function $name takes $rendered: a sourcing function takes an event of " +
                "the aggregate, or a lifecycle or schedule system event"
            return null
        }
        if (Modifier.SEALED in event.modifiers) {
            return SourcingBinding(
                event = eventType.render(),
                eventName = null,
                function = name,
                returnsState = returnsState,
                type = event.binaryName(),
                qualifiedName = event.qualifiedName!!.asString(),
                commit = commit,
                declaration = event,
            )
        }
        if (event.classKind == ClassKind.INTERFACE || Modifier.ABSTRACT in event.modifiers) {
            problems += "sourcing function $name takes ${eventType.render()}, which is not a concrete class: the " +
                "kernel finds a sourcing function by its event's class, so take each event class, or a sealed type " +
                "whose subclasses are the events"
            return null
        }
        if (event.isOpenConcrete()) {
            problems += "sourcing function $name takes ${eventType.render()}, an open (non-final) class: the " +
                "kernel finds a sourcing function by its event's class, so a subclass of " +
                "${event.simpleName.asString()} would not be handled under it. Make it final (or a Java record), " +
                "or make it sealed and take each event class"
            return null
        }
        return eventBinding(event, name, returnsState, commit, problems).also {
            revisionProblem(event, it)?.let(problems::add)
            innerProblem(event, name)?.let(problems::add)
        }
    }

    /**
     * Whether [function] returns the new [state] (reading through type aliases), refusing a return the kernel would
     * not keep (#9843): a nullable state, a subclass of the state, or a supertype of it other than `Any`. The kernel
     * calls a function returning anything else as an in-place change and drops its value: `Unit`, `Nothing`, an
     * unrelated type such as the `Boolean` of `items.add(item)`, and `Any` or `Any?`, the type of a mutating
     * expression body such as `attributes.put(key, value)`.
     */
    private fun returnsState(
        function: KSFunctionDeclaration,
        name: String,
        state: KSClassDeclaration,
        problems: MutableList<String>,
    ): Boolean {
        // A function inherited from a generic superclass (`fun onSourcing(e): S` of `Base<S>`) is given here with the
        // state's type argument for S.
        val shown = function.returnType!!.resolve()
        val returnType = shown.expandedInFull()
        val returned = returnType.makeNotNullable()
        val stateType = state.asStarProjectedType()
        val qualified = returned.declaration.qualifiedName?.asString()
        val stateName = state.simpleName.asString()
        if (qualified == state.qualifiedName?.asString()) {
            if (returnType.isMarkedNullable) {
                problems += "sourcing function $name returns ${shown.renderInFull()}: a sourcing function returning " +
                    "the new state cannot return null; return a non-null $stateName"
                return false
            }
            return true
        }
        // `Nothing`, which every type takes, returns none.
        if (qualified == NOTHING) return false
        if (stateType.isAssignableFrom(returned)) {
            // The kernel would keep it in memory, but it stores a state and reads it back as the state's own class.
            problems += "sourcing function $name returns ${shown.renderInFull()}, a subclass of the state " +
                "$stateName: the kernel stores a state and reads it back as a $stateName, so a sourcing function " +
                "returns the new state as a $stateName"
        } else if (qualified !in ANY_TYPES && returned.isAssignableFrom(stateType)) {
            // It could hold the new state, but the kernel calls the function as an in-place change and drops it.
            problems += "sourcing function $name returns ${shown.renderInFull()}, a supertype of the state " +
                "$stateName, which the kernel would not keep: a sourcing function returns the new $stateName, or " +
                "changes the state in place and returns Unit"
        }
        return false
    }

    /**
     * That [event], taken by the sourcing function [function], is an inner class or is declared in one, which Jackson
     * cannot read back from the log (#9847).
     */
    private fun innerProblem(event: KSClassDeclaration, function: String): String? = event.innerReason()?.let {
        "sourcing function $function's event ${event.simpleName.asString()} $it: Jackson builds it from its JSON with no instance of the class around " +
            "it, so it is a top-level or nested (static) class"
    }

    /** That [event], bound as [binding], has a revision below 1, which `EventType` refuses when the model is built. */
    private fun revisionProblem(event: KSClassDeclaration, binding: SourcingBinding): String? =
        "event ${event.simpleName.asString()} has @Revision(${binding.revision}): a revision starts at 1"
            .takeIf { binding.revision < 1 }

    /**
     * What is wrong with the parameters of the sourcing [function] named [name]: null when it takes its event, and its
     * commit or nothing second.
     */
    private fun parametersProblem(function: KSFunctionDeclaration, name: String): String? {
        if (function.parameters.size !in 1..2) {
            return "sourcing function $name must take its event, and may take its commit ($EVENT_STREAM) second"
        }
        val unresolved = function.parameters.map { it.type.resolveExpanded() }.firstOrNull { it.isError }
        if (unresolved != null) {
            return "sourcing function $name takes ${unresolved.render()}, which does not resolve: a sourcing " +
                "function takes (event[, commit: EventStream]), the event's own class and, to read when it was " +
                "committed and by whom, its $EVENT_STREAM; 9.x's DomainEvent<E> is (event: E, commit: EventStream)"
        }
        val commit = function.parameters.getOrNull(1)?.type?.resolveExpanded()
        if (commit == null || isCommit(commit)) {
            return null
        }
        return "sourcing function $name takes ${commit.renderInFull()} second: a sourcing function's second " +
            "parameter is the commit of its event, a $EVENT_STREAM"
    }

    /** Whether [type] is the commit of an event, a sourcing function's second parameter: a non-null `EventStream`. */
    private fun isCommit(type: KSType): Boolean = type.render() == EVENT_STREAM && !type.isMarkedNullable

    /**
     * The binding of [function] evolving [event], a concrete event class, reading its [commit] or not. An annotation of
     * the event with no value is one of [problems].
     */
    fun eventBinding(
        event: KSClassDeclaration,
        function: String,
        returnsState: Boolean,
        commit: Boolean,
        problems: MutableList<String>,
    ): SourcingBinding =
        SourcingBinding(
            event = event.render(),
            eventName = event.declaredName(problems),
            revision = event.argumentsOf(Revision::class, problems)?.int(AnnotationArguments.VALUE) ?: 1,
            aliases = event.argumentsOf(Alias::class, problems)?.strings(AnnotationArguments.VALUE).orEmpty(),
            function = function,
            returnsState = returnsState,
            type = event.binaryName(),
            qualifiedName = event.qualifiedName!!.asString(),
            commit = commit,
            description = Descriptions.of(event, problems),
            travelling = UpgradeResolver.travelling(event),
            fromDependency = UpgradeResolver.fromDependency(event),
        )

    private const val NOTHING = "kotlin.Nothing"
}
