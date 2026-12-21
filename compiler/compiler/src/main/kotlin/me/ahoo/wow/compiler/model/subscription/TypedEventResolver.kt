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

import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSType
import me.ahoo.wow.api.subscribe.StateTypedEvent
import me.ahoo.wow.compiler.model.symbol.GenericPayloads
import me.ahoo.wow.compiler.model.symbol.binaryName
import me.ahoo.wow.compiler.model.symbol.concreteClasses
import me.ahoo.wow.compiler.model.symbol.declaredName
import me.ahoo.wow.compiler.model.symbol.expandAliases
import me.ahoo.wow.compiler.model.symbol.render
import me.ahoo.wow.compiler.model.symbol.renderInFull
import me.ahoo.wow.compiler.model.symbol.sourceName

/** An event class of an aggregate of the module: its [type], its [binary] name and its [state]. */
internal data class ModuleEvent(val type: KSType, val binary: String, val state: String)

/**
 * The events of the module's aggregates a handler may take: those [bound], and the binary names of the classes with
 * type parameters a sourcing function takes, [generic], refused there ([GenericPayloads]).
 */
internal data class ModuleEvents(val bound: List<ModuleEvent>, val generic: Set<String>)

/**
 * The event a handler of each event of a type takes: `StateTypedEvent<S, E>` ([TYPED]) or `E` itself
 * ([BARE]), [source] being `E`'s qualified name, [state] the state of the aggregate whose events it takes, declared or
 * inferred from `E` (null for another context's stream whose `S` it leaves out), and [events] the binary names of the
 * module's events that are an `E`; for the events of the aggregate `@OnEvent(aggregates)` names, another context's,
 * [names] are the events' names instead, as their api classes give them.
 */
internal data class EventParameter(
    val form: String,
    val source: String,
    /** `E` as a type argument: [source], star-projected when its class has type parameters (`CartEvent<*>`). */
    val type: String,
    val state: String?,
    val events: List<String> = emptyList(),
    val names: List<String> = emptyList(),
    /** Whether the handler takes a null state: another context's stream published without it. */
    val nullableState: Boolean = false,
    /**
     * The binary names of another context's events a handler takes by type without naming their aggregate: the
     * service's Manifest finds the aggregate from the peer contracts.
     */
    val peerEvents: List<String> = emptyList(),
    /** The upgrades the events of another context it takes carry on their classes ([PeerChains]). */
    val chains: List<PeerChain> = emptyList(),
) {
    companion object {
        const val TYPED = "TYPED"
        const val BARE = "BARE"
    }
}

/**
 * Reads the event parameter of a handler of each event of a type: the aggregate is the one of the
 * module whose events are an `E` (`E` may be a supertype of several of them), its state the `S` of a
 * `StateTypedEvent<S, E>` when it names one. `E` must be an event of exactly one aggregate of the module: a handler of
 * another context's events by type waits for its peer's event classes.
 */
internal object TypedEventResolver {
    val STATE_TYPED_EVENT: String = StateTypedEvent::class.java.name

    fun resolve(
        where: String,
        first: KSType,
        aggregates: List<String>,
        events: ModuleEvents,
        problems: MutableList<String>,
    ): EventParameter? {
        val expanded = first.expandAliases()
        val typed = expanded.declaration.qualifiedName?.asString() == STATE_TYPED_EVENT
        val declaredState = if (typed) expanded.arguments.firstOrNull()?.type?.resolve()?.expandAliases() else null
        val event = (if (typed) expanded.arguments.getOrNull(1)?.type?.resolve() else expanded)
            ?.expandAliases()?.makeNotNullable()
        if (event != null && event.isError) {
            problems += "$where takes ${event.render()}, which does not resolve"
            return null
        }
        val eventName = event?.declaration?.sourceName()
        if (event == null || eventName == null) {
            problems += "$where takes a StateTypedEvent of no event type: name the event, StateTypedEvent<S, E>"
            return null
        }
        stateProblem(where, declaredState)?.let {
            problems += it
            return null
        }
        genericProblems(where, event, events)?.let {
            problems += it
            return null
        }
        val state = declaredState?.declaration?.sourceName()
        val nullable = declaredState == null || declaredState.isMarkedNullable
        if (aggregates.isNotEmpty()) {
            return named(where, typed, event, eventName, state, peer = false, problems)?.copy(nullableState = nullable)
        }
        if (typed && events.bound.none { event.isAssignableFrom(it.type) }) {
            // Another context's events, of its api: the service's Manifest finds their aggregate from its contract.
            return named(where, typed, event, eventName, state, peer = true, problems)?.copy(nullableState = nullable)
        }
        return local(where, typed, event, eventName, state, events.bound, problems)
    }

    /** Why the state type argument [state] of a `StateTypedEvent` at [where] is invalid, or null when valid. */
    private fun stateProblem(where: String, state: KSType?): String? = when {
        state == null -> null
        state.isError -> "$where takes a StateTypedEvent of ${state.render()}, which does not resolve"
        state.arguments.isNotEmpty() ->
            "$where takes a StateTypedEvent of ${state.renderInFull()}: an aggregate's state takes no type arguments"
        else -> null
    }

    /**
     * The problems of the handler at [where] of [event] whose class, or a concrete class of its sealed type, has type
     * parameters, which the class an event is found by cannot have; null when it has none. One of the module's
     * aggregates takes is refused at its sourcing function, which fails the build, and not again here; another
     * context's is refused here. A handler of a supertype of the module's events (an open or sealed generic base)
     * reads those bound, which have none.
     */
    private fun genericProblems(where: String, event: KSType, events: ModuleEvents): List<String>? {
        val generic = (event.declaration as? KSClassDeclaration)?.let(::concreteClasses).orEmpty()
            .filter(GenericPayloads::isGeneric)
        if (generic.isEmpty() || events.bound.any { event.isAssignableFrom(it.type) }) {
            return null
        }
        return generic.filterNot { it.binaryName() in events.generic }.map { refused ->
            GenericPayloads.eventProblem(where, event.render(), refused.takeIf { refused != event.declaration })
        }
    }

    /** The event parameter of a handler of the module's own events that are an `E`. */
    private fun local(
        where: String,
        typed: Boolean,
        event: KSType,
        eventName: String,
        state: String?,
        events: List<ModuleEvent>,
        problems: MutableList<String>,
    ): EventParameter? {
        val matches = events.filter { event.isAssignableFrom(it.type) && (state == null || it.state == state) }
        val states = matches.map { it.state }.distinct()
        return when {
            matches.isEmpty() -> {
                problems += "$where takes $eventName, which is no event of an aggregate of this module" +
                    (state?.let { " whose state is $it" } ?: "") + ": for another context's event, take a " +
                    "StateTypedEvent<V, E> of its api's event class"
                null
            }

            states.size > 1 -> {
                problems += "$where takes $eventName, an event of the aggregates of the states " +
                    "${states.joinToString()}: take a StateTypedEvent<S, $eventName> whose S names one"
                null
            }

            else -> EventParameter(
                form = if (typed) EventParameter.TYPED else EventParameter.BARE,
                source = eventName,
                type = typeArgumentOf(event, eventName),
                state = states.single(),
                events = matches.map { it.binary }.distinct().sorted(),
            )
        }
    }

    /**
     * The event parameter of a handler of another context's events: either of the aggregate `@OnEvent(aggregates)`
     * names ([peer] is false), or of a peer's api event class without naming its aggregate ([peer] is true). `E` is a
     * concrete class of that context's api, or a sealed type of them, and the events' names are their `@Name`s or
     * simple names, as the contract names them.
     */
    private fun named(
        where: String,
        typed: Boolean,
        event: KSType,
        eventName: String,
        state: String?,
        peer: Boolean,
        problems: MutableList<String>,
    ): EventParameter? {
        val classes = (event.declaration as? KSClassDeclaration)?.let(::concreteClasses).orEmpty()
        if (classes.isEmpty()) {
            problems += if (peer) {
                "$where takes $eventName, which is no event class of this module or another context's api: " +
                    "name an event class of its context's api, or a sealed type of them"
            } else {
                "$where takes $eventName of the aggregate @OnEvent(aggregates) names: name an event class " +
                    "of its context's api, or a sealed type of them"
            }
            return null
        }
        return EventParameter(
            form = if (typed) EventParameter.TYPED else EventParameter.BARE,
            source = eventName,
            type = typeArgumentOf(event, eventName),
            state = state,
            names = classes.map { nameOf(it, problems) }.distinct().sorted(),
            peerEvents = if (peer) classes.map { it.binaryName() }.distinct().sorted() else emptyList(),
            chains = PeerChains.of(classes.distinct(), problems),
        )
    }

    /** [event], named [eventName], as the generated binding's type argument: its class, star-projected. */
    private fun typeArgumentOf(event: KSType, eventName: String): String =
        (event.declaration as? KSClassDeclaration)?.asStarProjectedType()?.render() ?: eventName

    /**
     * The name the model gives the event [declaration]: its `@Name`, else its simple name. A `@Name` without a value is
     * one of [problems].
     */
    private fun nameOf(declaration: KSClassDeclaration, problems: MutableList<String>): String =
        declaration.declaredName(problems) ?: declaration.simpleName.asString()
}
