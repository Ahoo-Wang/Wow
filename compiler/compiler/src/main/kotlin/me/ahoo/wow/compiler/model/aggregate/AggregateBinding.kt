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

import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.compiler.model.KotlinNames

/** What `ModelSymbolProcessor` found in one aggregate root, before generating its model. */
internal data class AggregateBinding(
    val root: String,
    val packageName: String,
    /** The simple names of the root and its enclosing classes, outermost first, joined (`CartScopeItem`). */
    val rootSimpleName: String,
    val aggregateName: String,
    val state: String,
    /** How a command function is reached: on a root built from the state, or on the state itself. */
    val rootIsState: Boolean,
    /**
     * The state's constructor arguments from an `AggregateRef`: none for the recommended `()`, or `ref.id`
     * (and `ref.tenantId`) for a state that takes the id.
     */
    val stateArguments: List<String>,
    /** What the root's functions take besides the command: parameters of the generated model factory. */
    val dependencies: List<Dependency>,
    val commands: List<CommandBinding>,
    val sourcing: List<SourcingBinding>,
    /**
     * The binary names of the event classes with type parameters its sourcing functions take, refused there and bound
     * by none: a handler of one adds no second refusal.
     */
    val genericEvents: List<String> = emptyList(),
    val afters: List<AfterBinding>,
    /** The `@Upgrade` functions of its events, by event and revision. */
    val upgrades: List<UpgradeBinding> = emptyList(),
    val problems: List<String>,
    /** The state's JVM binary name, which keys its schema in the Manifest fragment. */
    val stateType: String,
    /** What the root says it is ([Descriptions]). */
    val description: String?,
    /**
     * The system names of the lifecycle commands the model handles, sorted: those of
     * `@AggregateRoot(lifecycle)`, every one by default, as the kernel enables. `configure` can still
     * call `lifecycle(...)`, which the processor cannot see.
     */
    val lifecycle: List<String> = ALL_LIFECYCLE_COMMANDS,
    /** The stream of its state events the context publishes. */
    val publication: Publication = Publication(),
    /** The `@MountedCommand`s mounted under it. */
    val mounted: List<MountedBinding> = emptyList(),
    /** `@AggregateRoot(ownership)`: the name of its `Ownership` entry, `OWNER` by default. */
    val ownership: String = "OWNER",
    /** `@AggregateRoot(idSource)`: the name of its `AggregateIdSource` entry, `ASSIGNED` by default. */
    val idSource: String = "ASSIGNED",
    /** `@AggregateRoot(snapshot)`: whether it keeps snapshots, true by default. */
    val snapshot: Boolean = true,
    /** `@AggregateRoot(stateRevision)`: the revision of its state's structure, 1 by default. */
    val stateRevision: Int = 1,
    /** `@AggregateRoot(accessRevision)`: the revision of how its access attributes are derived, 1 by default. */
    val accessRevision: Int = 1,
    /**
     * `@AggregateRoot(retiredEvents)`: the stored names of the events it no longer has, as written,
     * without a dot within the aggregate.
     */
    val retiredEvents: List<String> = emptyList(),
    /** The state's access attributes (`@Access`), properties before functions, each in declaration order. */
    val access: List<AccessBinding> = emptyList(),
    /** The qualified name of the state's generated `<State>Access`, which holds the references to [access]. */
    val accessObject: String = "",
    /** What compiles but is likely wrong, reported as warnings, such as `@Blocking` on a Reactor function. */
    val warnings: List<String> = emptyList(),
    /** Whether the root or its state is `internal`, so the generated factory is too. */
    val internal: Boolean = false,
) {
    /** Whether the aggregate's id is its owner's (`@AggregateRoot(idSource = OWNER)`). */
    val ownsById: Boolean get() = idSource == "OWNER"

    /** Whether `@AggregateRoot(lifecycle)` narrows the lifecycle commands, which the generated model then says. */
    val narrowsLifecycle: Boolean get() = lifecycle != ALL_LIFECYCLE_COMMANDS

    /** The name of the generated model factory, `<root>Model`, as Kotlin source ([KotlinNames.quoted]). */
    val factoryName: String
        get() = KotlinNames.quoted(rootSimpleName.take(1).lowercase() + rootSimpleName.drop(1) + "Model")

    companion object {
        /** Every lifecycle command, by its system name, sorted. */
        val ALL_LIFECYCLE_COMMANDS: List<String> = Lifecycle.COMMANDS.keys.sorted()
    }
}

/**
 * A parameter [name] of a generated factory (a model's, a processor's handlers'): a domain service of [type], found by
 * its class [erasure] and, when the parameter has a `@DependencyName`, by that name, its [dependencyName]. A parameterized
 * [type] is found by its full type too: [fullType] is the Kotlin expression that builds it ([javaTypeOf]), null for a
 * plain class. [internal] when the type names a class of its module alone, which makes the factory internal too.
 */
internal class Dependency(
    val name: String,
    val type: String,
    val erasure: String,
    val dependencyName: String?,
    val fullType: String? = null,
    val internal: Boolean = false,
)

/** The parameter's [Dependency.name] as Kotlin source ([KotlinNames.quoted]): a simple name may be a keyword. */
internal val Dependency.parameter: String get() = KotlinNames.quoted(name)

internal data class CommandBinding(
    val command: String,
    /** The command's `@Name`, which names it within its aggregate; null for its class's simple name. */
    val commandName: String?,
    /** The command's `@Alias` former names: simple ones within the aggregate, or full type names. */
    val aliases: List<String> = emptyList(),
    val function: String,
    /** Whether the function takes the admitted `Command<X>` rather than the body `X`. */
    val admitted: Boolean,
    /** The arguments after the command: dependency names, or `this` for the decide scope. */
    val arguments: List<String>,
    val suspending: Boolean,
    /** Whether the function returns a Reactor publisher, awaited through wow-reactor. */
    val reactor: Boolean,
    /** `NONE`, `REQUIRED` (`@CreateAggregate`) or `ALLOWED` (`@AllowCreate`). */
    val creation: String,
    /** Whether the command is `@Unaddressed`: its request may name no aggregate, which a transformer finds. */
    val unaddressed: Boolean = false,
    /** Whether the command is `@InternalCommand`: only the platform sends it, the public port serves no route of it. */
    val internal: Boolean = false,
    /** The command's `@AggregateId` property, which its body names its aggregate by; null when it has none. */
    val aggregateId: AggregateIdBinding? = null,
    /** The command's `@OccurredAt` property, which declares when what it records happened; null when it has none. */
    val occurredAt: OccurredAtBinding? = null,
    /** The command's JVM binary name, which keys its schema in the Manifest fragment. */
    val type: String,
    /**
     * The classes the function's return type yields as events ([EventYield]), else those `@OnCommand(produces)`
     * declares; null when neither says.
     */
    val yields: List<String>?,
    /** The events `@OnCommand(produces)` declares, checked against the aggregate's events. */
    val declaredProduces: List<String>,
    /** `@OnCommand(schedules)`: the binary names of the command classes the function declares it schedules. */
    val schedules: List<String> = emptyList(),
    /** `@OnCommand(onDeleted)`: whether the command is decided on a deleted aggregate too. */
    val onDeleted: Boolean = false,
    /** What the command's class says it is ([Descriptions]). */
    val description: String? = null,
    /** Whether the function, or one it overrides, is `@Blocking`: the kernel runs it on a virtual thread. */
    val blocking: Boolean = false,
)

/**
 * A `@MountedCommand`: a [command] class mounted under the aggregate named [aggregate], which no
 * function decides; a transformer turns it into the commands of [transformsTo], by binary name, when it says.
 */
internal data class MountedBinding(
    val command: String,
    /** The command's `@Name`, which names it within its aggregate; null for its class's simple name. */
    val commandName: String?,
    val aggregate: String,
    /** The command's JVM binary name, which keys its schema in the Manifest fragment. */
    val type: String,
    val transformsTo: List<String>,
    val problems: List<String>,
    /** What the command's class says it is ([Descriptions]). */
    val description: String? = null,
    /** Whether the command is `@InternalCommand`: only the platform sends it, the public port serves no route of it. */
    val internal: Boolean = false,
    /** The command's `@Alias` former names: simple ones within the aggregate, or full type names. */
    val aliases: List<String> = emptyList(),
)

internal data class SourcingBinding(
    /** The event's class as Kotlin source, each segment of its name quoted where Kotlin needs it (#6388). */
    val event: String,
    val eventName: String?,
    /** The event's `@Revision`, 1 without it. */
    val revision: Int = 1,
    /** The event's `@Alias` former names: simple ones within the aggregate, or full type names. */
    val aliases: List<String> = emptyList(),
    val function: String,
    /** Whether the function returns the new state (immutable form) rather than changing it in place. */
    val returnsState: Boolean,
    /** The event's JVM binary name, which keys its schema in the Manifest fragment. */
    val type: String,
    /** The event's qualified name as KSP gives it, unquoted: the name the processor finds its class by. */
    val qualifiedName: String,
    /** Whether the function takes the commit of its event (`EventStream`) second. */
    val commit: Boolean = false,
    /** What the event's class says it is ([Descriptions]). */
    val description: String? = null,
    /**
     * The sealed type the function takes, before it is expanded into a binding per concrete subclass;
     * null for a function of one event class, the only kind the model is generated from.
     */
    val declaration: com.google.devtools.ksp.symbol.KSClassDeclaration? = null,
    /** The `@Upgrade` functions written on the event's class in a dependency ([UpgradeResolver.travelling]). */
    val travelling: List<UpgradeFunction> = emptyList(),
    /** Whether the event's class comes from a dependency ([UpgradeResolver.fromDependency]). */
    val fromDependency: Boolean = false,
) {
    /** Whether the function takes a sealed type, which is expanded into its subclasses. */
    val sealed: Boolean get() = declaration != null
}

internal data class AfterBinding(
    val function: String,
    /** The type of the command parameter, the body or `Command<X>`; null when the hook takes no command. */
    val parameter: String?,
    /** Whether the hook takes the admitted `Command<X>` rather than the body. */
    val admitted: Boolean = false,
    val arguments: List<String>,
    val reactor: Boolean,
    val include: List<String>,
    val exclude: List<String>,
    val suspending: Boolean,
    /** The classes the hook's return type yields as events ([EventYield]); null when it does not say. */
    val yields: List<String>?,
    /** Whether the hook, or one it overrides, is `@Blocking`: the kernel runs it on a virtual thread. */
    val blocking: Boolean = false,
) {
    /** Whether the hook runs after [command], a command type as [CommandBinding.command] renders it. */
    fun appliesTo(command: String): Boolean = (include.isEmpty() || command in include) && command !in exclude
}

/**
 * The published stream of an aggregate's state events, as `@AggregateRoot` declares it: none unless
 * [published]; with the state after each commit unless [includeState] is false; on [topic], or on
 * `wow.<context>.<aggregate>.state` when it is null; its `DISPLAY` values raw when [revealsDisplay], masked else.
 */
internal data class Publication(
    val published: Boolean = true,
    val includeState: Boolean = true,
    val topic: String? = null,
    val revealsDisplay: Boolean = false,
) {
    companion object {
        /** The longest topic name Kafka accepts. */
        const val MAX_TOPIC_LENGTH = 249
        private val TOPIC = Regex("[a-zA-Z0-9._-]+")

        /** Why Kafka would refuse [topic] as a topic name, or null when it accepts it. */
        fun topicProblem(topic: String): String? = when {
            topic.length > MAX_TOPIC_LENGTH ->
                "@AggregateRoot(topic) is ${topic.length} characters long: a Kafka topic has at most $MAX_TOPIC_LENGTH"

            !TOPIC.matches(topic) ->
                "@AggregateRoot(topic) \"$topic\" is not a Kafka topic name: only a-z, A-Z, 0-9, '.', '_' and '-'"

            topic == "." || topic == ".." -> "@AggregateRoot(topic) \"$topic\" is not a Kafka topic name"
            else -> null
        }
    }
}
