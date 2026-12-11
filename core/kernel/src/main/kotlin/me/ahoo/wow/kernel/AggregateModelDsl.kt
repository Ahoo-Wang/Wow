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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.RestoreAggregate
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.api.naming.TypeNames
import me.ahoo.wow.api.read.EventStream

/** Builds an [AggregateModel] of state [S] for the aggregate [name] of bounded context [context]. */
inline fun <reified S : Any> aggregate(
    context: String,
    name: String,
    noinline block: AggregateModelBuilder<S>.() -> Unit,
): AggregateModel<S> = aggregate(S::class.java, context, name, block)

/** Builds an [AggregateModel] of state [stateType] for the aggregate [name] of bounded context [context]. */
fun <S : Any> aggregate(
    stateType: Class<S>,
    context: String,
    name: String,
    block: AggregateModelBuilder<S>.() -> Unit,
): AggregateModel<S> = AggregateModelBuilder(AggregateType(context, name), stateType).apply(block).build()

/**
 * Builds an [AggregateModel] for a built-in framework aggregate (such as `<context>.schedule` or `<context>.snapshot`),
 * which takes a name reserved by [NameRules] against user declarations.
 */
@InternalWowApi
inline fun <reified S : Any> builtInAggregate(
    context: String,
    name: String,
    noinline block: AggregateModelBuilder<S>.() -> Unit,
): AggregateModel<S> = builtInAggregate(S::class.java, context, name, block)

/** Builds an [AggregateModel] for a built-in framework aggregate of state [stateType]. */
@InternalWowApi
fun <S : Any> builtInAggregate(
    stateType: Class<S>,
    context: String,
    name: String,
    block: AggregateModelBuilder<S>.() -> Unit,
): AggregateModel<S> {
    require(NameRules.isReservedAggregateName(name)) {
        "Built-in aggregate $context.$name must take a reserved aggregate name, not \"$name\"."
    }
    return AggregateModelBuilder(AggregateType(context, name), stateType, builtIn = true).apply(block).build()
}

/**
 * The Kotlin DSL of an aggregate model. Command and event types are named `context.aggregate.Name` after their class's
 * `@Name`, else its simple name, unless a name is given: the name the compiler gives them, so a model
 * written by hand stores what the Manifest says. A name given that disagrees with the class's `@Name`, or an aggregate
 * named otherwise than its `@AggregateRoot` state class, fails here: the log would hold names the Manifest does not.
 * So does a name the compiler would refuse ([NameRules]): the aggregate's, and the last part of a command's or an
 * event's, are names by the one rule, and the aggregate's holds no two separators in a row
 * ([NameRules.aggregateNameProblem]), so a model written by hand takes no name the Manifest's readers cannot use.
 */
class AggregateModelBuilder<S : Any> internal constructor(
    val type: AggregateType,
    val stateType: Class<S>,
    builtIn: Boolean,
) {
    /** Builds an aggregate model for [type] of state [stateType], refusing names reserved for Wow's built-in aggregates. */
    constructor(type: AggregateType, stateType: Class<S>) : this(type, stateType, builtIn = false)

    init {
        NameRules.nameProblem(type.name)?.let { problem ->
            throw IllegalArgumentException(
                "The aggregate ${type.context}.${type.name} is named \"${type.name}\", which $problem. Give it a " +
                    "name of that form.",
            )
        }
        NameRules.aggregateNameProblem(type.name)?.let { problem ->
            throw IllegalArgumentException(
                "The aggregate ${type.context}.${type.name} is named \"${type.name}\", which $problem. Give it " +
                    "another name.",
            )
        }
        if (!builtIn) {
            NameRules.reservedAggregateProblem(type.name)?.let { problem ->
                throw IllegalArgumentException(
                    "The aggregate ${type.context}.${type.name} is named \"${type.name}\", which $problem. Give it " +
                        "another name.",
                )
            }
        }
        annotatedAggregateName(stateType)?.let { declared ->
            require(type.name == declared) {
                "The aggregate ${type.context}.${type.name} has the state ${stateType.name}, whose annotations name " +
                    "it $declared: name the aggregate $declared, or change the class's @Name."
            }
        }
    }

    private var initial: ((AggregateRef) -> S)? = null
    private val deciders = LinkedHashMap<Class<*>, DecideFunction<S>>()
    private val commandNames = LinkedHashMap<Class<*>, String>()
    private val afterFunctions = ArrayList<AfterFunction<S>>()
    private val afterScopes = AfterHookScopes()
    private val evolvers = LinkedHashMap<Class<*>, (S, Any) -> S>()
    private val commitEvolvers = LinkedHashMap<Class<*>, (S, Any, EventStream) -> S>()
    private val eventNames = LinkedHashMap<Class<*>, Pair<String, Int>>()
    private val upgrades = LinkedHashMap<Class<*>, MutableMap<Int, EventUpgrade>>()
    private val aliases = LinkedHashMap<Class<*>, MutableSet<String>>()

    /** The lifecycle commands [lifecycle] enables; null when it is not called: every one. */
    private var lifecycle: Set<Class<*>>? = null
    private val mounted = LinkedHashMap<Class<*>, String>()
    private var ownership: Ownership = Ownership.OWNER
    private var idSource: AggregateIdSource = AggregateIdSource.ASSIGNED
    private var stateRevision: Int = 1
    private var accessRevision: Int = 1
    private val retired = ArrayList<String>()
    private val aggregateIds = LinkedHashMap<Class<*>, (Any) -> String?>()
    private val idProperties = LinkedHashMap<Class<*>, String>()
    private val occurredAts = LinkedHashMap<Class<*>, (Any) -> Long?>()
    private val access = LinkedHashMap<AccessAttribute<*, *>, (S) -> Any?>()

    /** The state of an aggregate that has no event yet. */
    fun initial(factory: (AggregateRef) -> S) {
        initial = factory
    }

    /**
     * Decides commands of type [C], named [name], with a plain function: the fast path. An [onDeleted] command is
     * decided on a deleted aggregate too ([DecideFunction.onDeleted]). With [produces], the events it may decide, a
     * decision holding another fails the command ([DecideFunction.produces]).
     */
    inline fun <reified C : Any> decide(
        creation: Creation = Creation.NONE,
        name: String = defaultName(C::class.java),
        onDeleted: Boolean = false,
        produces: Set<Class<*>>? = null,
        noinline decide: DecideScope.(S, C) -> Decision,
    ) {
        @Suppress("UNCHECKED_CAST")
        addDecider(
            C::class.java,
            name,
            DecideFunction.Sync(creation, onDeleted, produces, decide as DecideScope.(S, Any) -> Decision),
        )
    }

    /** Decides commands of type [C], named [name], with a suspending function, for decisions that read other systems. */
    inline fun <reified C : Any> decideSuspending(
        creation: Creation = Creation.NONE,
        name: String = defaultName(C::class.java),
        onDeleted: Boolean = false,
        produces: Set<Class<*>>? = null,
        noinline decide: suspend DecideScope.(S, C) -> Decision,
    ) {
        @Suppress("UNCHECKED_CAST")
        addDecider(
            C::class.java,
            name,
            DecideFunction.Suspending(
                creation,
                false,
                onDeleted,
                produces,
                decide as suspend DecideScope.(S, Any) -> Decision,
            ),
        )
    }

    /**
     * Decides commands of type [C], named [name], with a function that blocks its thread (`@Blocking`),
     * such as one calling JDBC: the kernel runs it on its blocking dispatcher, a virtual thread, so it does not
     * hold a worker thread.
     */
    inline fun <reified C : Any> decideBlocking(
        creation: Creation = Creation.NONE,
        name: String = defaultName(C::class.java),
        onDeleted: Boolean = false,
        produces: Set<Class<*>>? = null,
        noinline decide: suspend DecideScope.(S, C) -> Decision,
    ) = decideBlocking(C::class.java, creation, name, onDeleted, produces, decide)

    /** Decides commands of [commandType] with a function that blocks its thread; see the reified overload. */
    fun <C : Any> decideBlocking(
        commandType: Class<C>,
        creation: Creation = Creation.NONE,
        name: String = defaultName(commandType),
        onDeleted: Boolean = false,
        produces: Set<Class<*>>? = null,
        decide: suspend DecideScope.(S, C) -> Decision,
    ) {
        @Suppress("UNCHECKED_CAST")
        addDecider(
            commandType,
            name,
            DecideFunction.Suspending(
                creation,
                true,
                onDeleted,
                produces,
                decide as suspend DecideScope.(S, Any) -> Decision,
            ),
        )
    }

    /**
     * Reads the id of the aggregate a command of type [C] acts on from its body, as its `@AggregateId` property holds
     * it: its request need not name its aggregate. [read] gives null for a creation that leaves it out, which then gets
     * an id. [C] is a command this model decides.
     */
    inline fun <reified C : Any> aggregateId(noinline read: (C) -> String?) {
        @Suppress("UNCHECKED_CAST")
        addAggregateId(C::class.java, read as (Any) -> String?)
    }

    /** Reads the aggregate id of a command of [commandType] from its body; see the reified overload. */
    fun addAggregateId(commandType: Class<*>, read: (Any) -> String?) {
        require(aggregateIds.putIfAbsent(commandType, read) == null) {
            "$type reads the aggregate id of ${commandType.name} twice."
        }
    }

    /**
     * Reads the id of the aggregate a command of type [C] acts on from the JSON property [property] of its body
     * (`@AggregateId`): its request need not name its aggregate. [read] gives null for a creation that leaves it out,
     * which then gets an id. [C] is a command this model decides.
     */
    inline fun <reified C : Any> aggregateId(property: String, noinline read: (C) -> String?) {
        @Suppress("UNCHECKED_CAST")
        addAggregateId(C::class.java, property, read as (Any) -> String?)
    }

    /** Reads the aggregate id of a command of [commandType] from the JSON property [property]; see the reified overload. */
    fun addAggregateId(commandType: Class<*>, property: String, read: (Any) -> String?) {
        require(property.isNotBlank()) { "$type names a blank aggregate id property for ${commandType.name}." }
        addAggregateId(commandType, read)
        idProperties[commandType] = property
    }

    /**
     * Reads when a command of type [C] declares that what it records happened (`@OccurredAt`), from its body: [read]
     * gives null for one that declares nothing. [C] is a command this model decides that creates its aggregate
     * (`Creation.REQUIRED`); when it creates the aggregate, its commit is at that time.
     */
    inline fun <reified C : Any> occurredAt(noinline read: (C) -> Long?) {
        @Suppress("UNCHECKED_CAST")
        addOccurredAt(C::class.java, read as (Any) -> Long?)
    }

    /** Reads when a command of [commandType] declares it occurred, from its body; see the reified overload. */
    fun addOccurredAt(commandType: Class<*>, read: (Any) -> Long?) {
        require(occurredAts.putIfAbsent(commandType, read) == null) {
            "$type reads when ${commandType.name} occurred twice."
        }
    }

    /**
     * Mounts commands of type [C], named [name], under this aggregate's routes without deciding them:
     * a transformer of the service turns each into a command that is decided.
     */
    inline fun <reified C : Any> mount(name: String = defaultName(C::class.java)) {
        addMounted(C::class.java, name)
    }

    /**
     * An after hook for every command that is one of [include] and none of [exclude]: its events follow the
     * command's own in the same stream. An empty [include] is every command of the model's own decide functions, not
     * the system commands the kernel decides (lifecycle and `wow.schedule`): a hook runs after one of
     * those only when [include] names it. With [produces], the events it may return, any other fails the command
     * ([AfterFunction.produces]).
     */
    fun after(
        include: Set<Class<*>> = emptySet(),
        exclude: Set<Class<*>> = emptySet(),
        produces: Set<Class<*>>? = null,
        after: DecideScope.(S, Any) -> List<Any>,
    ) {
        afterFunctions += AfterFunction.Sync(afterScopes.applies(include, exclude), produces, after)
    }

    /** A suspending after hook; see [after]. */
    fun afterSuspending(
        include: Set<Class<*>> = emptySet(),
        exclude: Set<Class<*>> = emptySet(),
        produces: Set<Class<*>>? = null,
        after: suspend DecideScope.(S, Any) -> List<Any>,
    ) {
        afterFunctions += AfterFunction.Suspending(afterScopes.applies(include, exclude), false, produces, after)
    }

    /** An after hook that blocks its thread (`@Blocking`): it runs on a virtual thread; see [after]. */
    fun afterBlocking(
        include: Set<Class<*>> = emptySet(),
        exclude: Set<Class<*>> = emptySet(),
        produces: Set<Class<*>>? = null,
        after: suspend DecideScope.(S, Any) -> List<Any>,
    ) {
        afterFunctions += AfterFunction.Suspending(afterScopes.applies(include, exclude), true, produces, after)
    }

    /** Evolves the state by changing it in place: the default, concise form. */
    inline fun <reified E : Any> evolve(
        name: String = defaultName(E::class.java),
        revision: Int = 1,
        noinline evolve: S.(E) -> Unit,
    ) {
        @Suppress("UNCHECKED_CAST")
        val mutate = evolve as S.(Any) -> Unit
        addEvolver(E::class.java, name, revision) { state, event ->
            state.mutate(event)
            state
        }
    }

    /** Evolves the state by returning a new one, for immutable states. */
    inline fun <reified E : Any> evolveTo(
        name: String = defaultName(E::class.java),
        revision: Int = 1,
        noinline evolve: (S, E) -> S,
    ) {
        @Suppress("UNCHECKED_CAST")
        addEvolver(E::class.java, name, revision, evolve as (S, Any) -> S)
    }

    /**
     * Evolves the state in place, reading the commit the event belongs to ([EventStream]: its time, operator and
     * version, as the log records them), which a rebuild reads again alike.
     */
    inline fun <reified E : Any> evolve(
        name: String = defaultName(E::class.java),
        revision: Int = 1,
        noinline evolve: S.(E, EventStream) -> Unit,
    ) {
        @Suppress("UNCHECKED_CAST")
        val mutate = evolve as S.(Any, EventStream) -> Unit
        addCommitEvolver(E::class.java, name, revision) { state, event, commit ->
            state.mutate(event, commit)
            state
        }
    }

    /** Evolves an immutable state by returning a new one, reading the commit the event belongs to. */
    inline fun <reified E : Any> evolveTo(
        name: String = defaultName(E::class.java),
        revision: Int = 1,
        noinline evolve: (S, E, EventStream) -> S,
    ) {
        @Suppress("UNCHECKED_CAST")
        addCommitEvolver(E::class.java, name, revision, evolve as (S, Any, EventStream) -> S)
    }

    /** Reads revision [from] payloads of event [E] as revision `from + 1` ones. */
    inline fun <reified E : Any> upgrade(from: Int, upgrade: EventUpgrade) {
        addUpgrade(E::class.java, from, upgrade)
    }

    /**
     * A former name of the command or event type [T]: records of an event stored under it are read as [T], and a
     * request id recorded with a command under it is a retry of [T]. A simple name (with no dot) is qualified with
     * this aggregate's [type] (`context.aggregate.<former>`), as the compiler and the Manifest qualify it.
     */
    inline fun <reified T : Any> alias(former: String) {
        addAlias(T::class.java, former)
    }

    /**
     * Enables only the lifecycle commands [commands]; all are enabled unless this is called, and calling
     * it with none disables them. A command disabled is not handled, as any command the model does not decide; the
     * lifecycle events stay readable. A decide function declared for a lifecycle command enables it too. An aggregate
     * whose owner is fixed (of its tenant, or its id its owner's) handles no `TransferOwner`: left out when this is
     * not called, refused when [commands] names it.
     */
    fun lifecycle(vararg commands: Class<*>) {
        lifecycle = commands.toSet()
    }

    /**
     * Who the aggregate belongs to besides its tenant: [Ownership.OWNER] unless this is called.
     * `@AggregateRoot(ownership)` calls it in a generated model.
     */
    fun ownership(ownership: Ownership) {
        this.ownership = ownership
    }

    /**
     * Where the aggregate's id comes from: [AggregateIdSource.ASSIGNED] unless this is called. `@AggregateRoot(idSource)`
     * calls it in a generated model.
     */
    fun id(source: AggregateIdSource) {
        idSource = source
    }

    /**
     * The revision of the state's structure its snapshots are written at: 1 unless this is called.
     * `@AggregateRoot(stateRevision)` calls it in a generated model.
     */
    fun stateRevision(revision: Int) {
        stateRevision = revision
    }

    /**
     * The revision of how the access attributes are derived from the state: 1 unless this is called. Raised, the
     * history's attributes are stamped again. `@AggregateRoot(accessRevision)` calls it in a generated model.
     */
    fun accessRevision(revision: Int) {
        accessRevision = revision
    }

    /**
     * Retires the events stored under [names] (9.x `DroppedEvent`): the aggregate no longer has them,
     * and their records left in the log are skipped, never decoded. Each is a full stored name,
     * `context.aggregate.Event`; none may name a current event or command type, or be one of their former names.
     * `@AggregateRoot(retiredEvents)` calls it in a generated model.
     */
    fun retired(vararg names: String) {
        names.forEach { name ->
            require(name.isNotBlank()) { "$type retires an event with a blank name." }
            require(name !in retired) { "$type retires the event $name twice." }
            retired += name
        }
    }

    /**
     * Declares the access attribute [attribute], one value of the state that [read] gives, null for none: a fact the
     * aggregate's access policies compare with a caller's claims ([AggregateModel.accessOf]). [read] is a pure, cheap
     * function of the state, derived on each commit: it reads the state alone, does no I/O, reads no clock and draws
     * no random number. A state member marked `@Access` calls it in a generated model, a value class unwrapped.
     */
    fun <V : Any> access(attribute: AccessAttribute.Single<S, V>, read: (S) -> V?) {
        declare(attribute, read)
    }

    /**
     * Declares the access attribute [attribute], several values of the state that [read] gives, as
     * [access] of one value does.
     */
    fun <V : Any> access(attribute: AccessAttribute.Multiple<S, V>, read: (S) -> Collection<V>) {
        declare(attribute, read)
    }

    private fun declare(attribute: AccessAttribute<*, *>, read: (S) -> Any?) {
        require(access.keys.none { it.name == attribute.name }) {
            "$type declares the access attribute ${attribute.name} twice."
        }
        access[attribute] = read
    }

    /**
     * The name of a command or event type declared without one: `context.aggregate.SimpleName`, or the system name of
     * a lifecycle or schedule command or event ([Lifecycle], [me.ahoo.wow.api.schedule.Schedules]).
     */
    fun defaultName(typeClass: Class<*>): String =
        KernelLifecycle.systemNameOf(typeClass) ?: "$type.${typeNameOf(typeClass)}"

    /**
     * Adds the decide function of [commandType]. A decide function of a lifecycle command overrides the kernel's, to
     * add domain rules to it: it decides the command's own lifecycle event (`AggregateDeleted` for `DeleteAggregate`)
     * beside the aggregate's own events, `NoOp` or a rejection, and deciding another lifecycle event fails the command
     * ([LifecycleOverride]). An override of `RestoreAggregate` is decided on a deleted aggregate as the kernel's is,
     * so it takes no `onDeleted`. The schedule commands (`wow.schedule.*`) are the kernel's alone: a decide function
     * schedules with `DecideScope.schedule`.
     */
    fun addDecider(commandType: Class<*>, name: String, decider: DecideFunction<S>) {
        requireAnnotatedName("command", commandType, name)
        require(commandType !in KernelLifecycle.SCHEDULE_COMMANDS) {
            "$type declares a decide function for ${commandType.name}, a schedule command the kernel decides: a " +
                "decide function schedules with DecideScope.schedule."
        }
        require(commandType != RestoreAggregate::class.java || !decider.onDeleted) {
            "$type declares its RestoreAggregate onDeleted: it is decided on a deleted aggregate already."
        }
        val guarded = if (commandType in KernelLifecycle.COMMANDS) {
            LifecycleOverride.of(type, commandType, decider)
        } else {
            decider
        }
        require(deciders.putIfAbsent(commandType, guarded) == null) {
            "$type declares two decide functions for ${commandType.name}."
        }
        commandNames[commandType] = name
    }

    fun addMounted(commandType: Class<*>, name: String) {
        requireAnnotatedName("command", commandType, name)
        require(mounted.putIfAbsent(commandType, name) == null) { "$type mounts ${commandType.name} twice." }
    }

    fun addEvolver(eventClass: Class<*>, name: String, revision: Int, evolver: (S, Any) -> S) {
        requireAnnotatedName("event", eventClass, name)
        require(eventClass !in commitEvolvers && evolvers.putIfAbsent(eventClass, evolver) == null) {
            "$type declares two evolve functions for ${eventClass.name}."
        }
        eventNames[eventClass] = name to revision
    }

    fun addCommitEvolver(eventClass: Class<*>, name: String, revision: Int, evolver: (S, Any, EventStream) -> S) {
        requireAnnotatedName("event", eventClass, name)
        require(eventClass !in evolvers && commitEvolvers.putIfAbsent(eventClass, evolver) == null) {
            "$type declares two evolve functions for ${eventClass.name}."
        }
        eventNames[eventClass] = name to revision
    }

    fun addUpgrade(eventClass: Class<*>, from: Int, upgrade: EventUpgrade) {
        require(upgrades.getOrPut(eventClass) { HashMap() }.putIfAbsent(from, upgrade) == null) {
            "$type declares two upgrades of ${eventClass.name} from revision $from."
        }
    }

    fun addAlias(typeClass: Class<*>, former: String) {
        require(former.isNotBlank()) { "$type gives ${typeClass.name} a blank alias." }
        val qualified = if ('.' in former) former else "$type.$former"
        aliases.getOrPut(typeClass) { LinkedHashSet() } += qualified
    }

    fun build(): AggregateModel<S> {
        val unknown = aliases.keys.filterNot { it in eventNames || it in commandNames || it in mounted }
        require(unknown.isEmpty()) {
            "$type gives aliases to ${unknown.map { it.name }}, which are none of its command or event types."
        }
        val unknownUpgrades = upgrades.keys.filterNot { it in eventNames }
        require(unknownUpgrades.isEmpty()) {
            "$type declares upgrades for ${unknownUpgrades.map { it.name }}, which are none of its event types."
        }
        afterScopes.requireCommands(type, deciders.keys)
        if (lifecycle.orEmpty().contains(TransferOwner::class.java)) {
            fixedOwnerOf(type, ownership, idSource)?.let { fixed ->
                throw IllegalArgumentException("$fixed, so its lifecycle(...) names no TransferOwner.")
            }
        }
        return model()
    }

    private fun model(): AggregateModel<S> = AggregateModel(
        type = type,
        stateType = stateType,
        initial = requireNotNull(initial) { "$type needs an initial state." },
        deciders = deciders.toMap(),
        evolvers = evolvers.toMap(),
        commitEvolvers = commitEvolvers.toMap(),
        eventTypes = eventNames.map { (eventClass, nameAndRevision) ->
            EventType(
                name = nameAndRevision.first,
                revision = nameAndRevision.second,
                type = eventClass,
                upgrades = upgrades[eventClass].orEmpty().toMap(),
                aliases = aliases[eventClass].orEmpty().toSet(),
            )
        },
        commandTypes = commandNames.map { (commandClass, name) ->
            CommandType(name, commandClass, aliases[commandClass].orEmpty().toSet())
        },
        afterFunctions = afterFunctions.toList(),
        lifecycle = lifecycle ?: Lifecycle.COMMANDS.values.toSet(),
        mountedCommandTypes = mounted.map { (commandClass, name) ->
            CommandType(name, commandClass, aliases[commandClass].orEmpty().toSet())
        },
        ownership = ownership,
        stateRevision = stateRevision,
        retiredEvents = retired.toList(),
        idSource = idSource,
        aggregateIds = aggregateIds.toMap(),
        access = access.toMap(),
        occurredAts = occurredAts.toMap(),
        accessRevision = accessRevision,
        idProperties = idProperties.toMap(),
    )

    /**
     * A [name] given for a class that has a `@Name` must be the one that `@Name` gives, and its last part is a name
     * by the rule the compiler holds every name to ([NameRules]), unless it is one of the framework's own.
     */
    private fun requireAnnotatedName(kind: String, typeClass: Class<*>, name: String) {
        if (!NameRules.isFrameworkName(name)) {
            val problem = NameRules.nameProblem(name.substringAfterLast('.'))
            require(problem == null) {
                "$type names the $kind ${typeClass.name} \"$name\", whose last part $problem. Give it a name of " +
                    "that form."
            }
        }
        val annotated = typeClass.getDeclaredAnnotation(Name::class.java)?.value ?: return
        val expected = Lifecycle.nameOf(typeClass) ?: "$type.$annotated"
        require(name == expected) {
            "$type names the $kind ${typeClass.name} $name, but its @Name names it $expected: leave the name out, " +
                "or give the one its @Name gives."
        }
    }
}

/**
 * The last part of the name of a command or event type, as the compiler names it ([TypeNames.typeName]): its class's
 * own `@Name`, else its simple name.
 */
internal fun typeNameOf(typeClass: Class<*>): String =
    TypeNames.typeName(typeClass.simpleName, typeClass.getDeclaredAnnotation(Name::class.java)?.value)

/**
 * The aggregate name the compiler gives [stateType] when it is an `@AggregateRoot` ([TypeNames.aggregateName]), its
 * `@Name` when it carries only that, or null when it carries neither.
 */
private fun annotatedAggregateName(stateType: Class<*>): String? {
    val annotated = stateType.getDeclaredAnnotation(Name::class.java)?.value
    if (annotated != null || !stateType.isAnnotationPresent(AggregateRoot::class.java)) {
        return annotated
    }
    return TypeNames.aggregateName(stateType.simpleName, null)
}
