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

package me.ahoo.wow.compiler.model.symbol

import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import me.ahoo.wow.api.annotation.Name

/**
 * The annotation set. Its annotations keep the package
 * `me.ahoo.wow.api.annotation` and the names of 9.x's, without the attributes only 9.x reads; the
 * model processor recognizes only them. Any other annotation of that package on a model (one compiled against 9.x
 * `wow-api`) is a compile error that points to the migration skill, and the identity annotations on a command's fields
 * are errors too.
 */
internal object AnnotationSet {
    const val PACKAGE = "me.ahoo.wow.api.annotation"

    /** The set, by simple name. */
    val NAMES = setOf(
        "BoundedContext",
        "AggregateRoot",
        "OnCommand",
        "OnSourcing",
        "CreateAggregate",
        "AllowCreate",
        "MountedCommand",
        "Unaddressed",
        "InternalCommand",
        "AggregateId",
        "OccurredAt",
        "AfterCommand",
        "Name",
        "DependencyName",
        "Revision",
        "Alias",
        "Projection",
        "Reactor",
        "Saga",
        "OnEvent",
        "OnRejected",
        "OnCommitted",
        "OnSchedule",
        "Upgrade",
        "Blocking",
        "Description",
        "Summary",
        "ErrorCode",
        "Retry",
        "Sends",
        "WowSpi",
        "Access",
        // Not domain annotations: they mark the framework's own internals, and a surface a domain opts in to (whose
        // opt-in the domain may pass on by marking its own declarations).
        "InternalWowApi",
        "ExperimentalWowApi",
        "WowGenerated",
    )

    /** What replaces a removed 9.x annotation; the others are removed with no counterpart. */
    private val REPLACEMENTS = mapOf(
        "OnError" to "reject with a Rejection, and compensate in a @Saga",
        "PreparableKey" to "reserve the key with DecideScope.reserve",
        "AggregateRoute" to "routes are materialized from the Manifest",
        "CommandRoute" to "routes are materialized from the Manifest",
        "OnStateEvent" to "use @OnEvent, which receives a StateEvent",
        "OnMessage" to "use @OnEvent",
        "ProjectionProcessor" to "use @Projection",
        "EventProcessor" to "use @Reactor",
        "StatelessSaga" to "use @Saga",
        "Event" to "use @Revision for the event's revision",
        "AggregateName" to "use @Name on the aggregate root",
        "TenantId" to IDENTITY,
        "OwnerId" to IDENTITY,
        "AggregateVersion" to IDENTITY,
        "StaticAggregateId" to IDENTITY,
        "StaticTenantId" to IDENTITY,
    )

    /**
     * The annotations only a subscription processor or its handler takes: `@Retry`, `@OnSchedule` and `@Sends`, which
     * the processor's resolver holds to a saga's handlers.
     */
    private val PROCESSOR_NAMES = setOf("Retry", "OnSchedule", "Sends")

    /** `@Name`, which [nameProblems] takes only where something reads it. */
    private val NAME: String = Name::class.java.name

    /**
     * What names the thing at each site that `@Name` names nothing at, which its refusal there says (#7777). `@Name` is
     * read on the class of an aggregate root, a command, an event, a mounted command and a processor, and on a
     * subscription handler's function (through the function it overrides); a caller passes null for such a site.
     */
    object NameSites {
        const val COMMAND_FUNCTION =
            "a command function has no name, and a command is named by its class, or by @Name on its class"
        const val AFTER_HOOK =
            "an after hook has no name, and a command is named by its class, or by @Name on its class"
        const val SOURCING_FUNCTION =
            "a sourcing function has no name, and an event is named by its class, or by @Name on its class"
        const val AGGREGATE_FUNCTION = "a function of an aggregate that is no handler has no name"
        const val STATE = "a state is named by its aggregate, and @Name on the aggregate root names it"
        const val COMMAND_MEMBER =
            "a command's function has no name, and the command is named by its class, or by @Name on its class"
        const val EVENT_MEMBER =
            "an event's function has no name, and the event is named by its class, or by @Name on its class"
        const val PROCESSOR_FUNCTION = "a processor's function that is no handler has no name"
        const val SERVICE_ROUTE = "a service route is named by its @ServiceRoute's name, else by its function's name"
        const val UPGRADE =
            "an upgrade has no name, and its @Upgrade's event and from say which payload it upgrades"
    }

    private const val NAMED_SITES = "@Name names an aggregate, a command, an event or a processor on its class, and " +
        "a subscription handler (@OnEvent, @OnRejected, @OnCommitted, @OnSchedule) in its subscription, so remove it"

    /**
     * The refusal of `@Name` on [annotated], described as [where], at a site that [named] says what names instead
     * ([NameSites]); none where [named] is null, a site that reads it. A function's `@Name` is the one on it or on the
     * function it overrides, as a subscription handler's is read.
     */
    fun nameProblems(annotated: KSAnnotated, where: String, named: String?): List<String> {
        named ?: return emptyList()
        val marked = if (annotated is KSFunctionDeclaration) {
            annotated.annotatedIn(NAME) != null
        } else {
            annotated.annotations.any { it.isOf(NAME) }
        }
        if (!marked) return emptyList()
        return listOf("$where is annotated @Name, which names nothing there: $named; $NAMED_SITES")
    }

    /**
     * The annotations of a service route, which Wow 10 has and only the route takes, by what each is refused with on
     * the model's types (#7776): `@ServiceRoute`, on a function of a class of its own, and `@RouteQuery`, on its
     * parameter.
     */
    private val ROUTE_PLACES = mapOf(
        "ServiceRoute" to "which only a service route takes: declare it on a suspend member of a class of its own " +
            "that the host provides (a bean), not on an aggregate, its state, a processor, a command or an event",
        "RouteQuery" to "which only a parameter of a @ServiceRoute function takes",
    )

    /** The annotations only a member of an aggregate's state takes: `@Access`. */
    private val STATE_NAMES = setOf("Access")

    /** The annotation that names a command's aggregate, which a Java record's component takes too. */
    private const val AGGREGATE_ID = "AggregateId"

    /**
     * Why [where] may not take the command annotation [simpleName]: only a property of a command an aggregate decides
     * takes it, and `@AggregateId` a Java record's component as well.
     */
    fun commandPropertyOnly(where: String, simpleName: String): String {
        val places = if (simpleName == AGGREGATE_ID) {
            ": a Kotlin property, a Java field read by its public getter, or a Java record's component"
        } else {
            ""
        }
        return "$where is annotated @$simpleName, which only a property of a command an aggregate decides takes$places"
    }

    /** The annotations only a property of a command an aggregate decides takes: `@AggregateId`, `@OccurredAt`. */
    private val COMMAND_NAMES = setOf("AggregateId", "OccurredAt")

    private const val IDENTITY =
        "a command carries no tenant, owner or version: they are Command.ref's and the scope's, from the route or " +
            "the command message and the principal; the aggregate id alone may be its body's, @AggregateId"

    const val MIGRATION = "the wow-migrate skill rewrites 9.x code for Wow 10"

    /**
     * The problems of the annotations on [annotated], described as [where]. A command's identity annotations are
     * errors. Only a subscription [processor] or its handler takes `@Retry`, only a member of an aggregate's
     * [state] takes `@Access`, and a service route's annotations are none of the model's. `@Name` is refused where
     * [named] says what names the thing instead ([nameProblems]).
     */
    fun problems(
        annotated: KSAnnotated,
        where: String,
        processor: Boolean = false,
        state: Boolean = false,
        command: Boolean = false,
        named: String? = null,
    ): List<String> = nameProblems(annotated, where, named) +
        annotated.annotations.mapNotNull { annotation ->
            val declaration = annotation.annotationClass()
            val qualifiedName = declaration.qualifiedName?.asString() ?: return@mapNotNull null
            if (!qualifiedName.startsWith("$PACKAGE.")) {
                return@mapNotNull null
            }
            val simpleName = qualifiedName.removePrefix("$PACKAGE.").substringBefore('.')
            if (simpleName in PROCESSOR_NAMES && !processor) {
                return@mapNotNull "$where is annotated @$simpleName, which only a subscription processor " +
                    "(@Projection, @Reactor, @Saga) or its @OnEvent handler takes"
            }
            if (simpleName in STATE_NAMES && !state) {
                return@mapNotNull "$where is annotated @$simpleName, which only a member of an aggregate's state takes"
            }
            // A function's @AggregateId, the one command annotation a function can carry, is reported wherever the
            // function is, by AggregateIdResolver.misplaced: not here, by owner.
            if (simpleName == AGGREGATE_ID && annotated is KSFunctionDeclaration) {
                return@mapNotNull null
            }
            if (simpleName in COMMAND_NAMES && !command) {
                return@mapNotNull commandPropertyOnly(where, simpleName)
            }
            if (simpleName in NAMES) {
                return@mapNotNull null
            }
            ROUTE_PLACES[simpleName]?.let { return@mapNotNull "$where is annotated @$simpleName, $it" }
            val replacement = REPLACEMENTS[simpleName] ?: "it is removed with no counterpart"
            "$where is annotated @$simpleName, which Wow 10 removed: $replacement; $MIGRATION"
        }.distinct().toList()

    /**
     * The problems of the annotations on [type] and on its members: its fields (properties, constructor parameters,
     * getters) and its functions with their parameters. [role] says what the type is to the model, such as "command";
     * an aggregate's [state] may mark a member `@Access`. `@Name` is refused on the type where [named] says what names
     * it instead, and on a function where [functionNamed] says so of it ([NameSites]).
     */
    fun problemsOfType(
        type: KSClassDeclaration,
        role: String,
        named: String?,
        functionNamed: (KSFunctionDeclaration) -> String?,
        state: Boolean = false,
        command: Boolean = false,
    ): List<String> {
        val name = type.simpleName.asString()
        val where = "$role $name"
        val constructorParameters = (type.primaryConstructor?.parameters.orEmpty()).flatMap {
            problems(it, "$where's field ${it.name?.asString()}", command = command)
        }
        val properties = type.getDeclaredProperties().flatMap {
            val field = "$where's field ${it.simpleName.asString()}"
            problems(it, field, state = state, command = command) +
                listOfNotNull(it.getter).flatMap { getter -> problems(getter, field, command = command) }
        }
        // A Java record command's component takes @AggregateId, read from its constructor's parameter or accessor.
        val record = command && JavaRecords.isRecord(type)
        val functions = type.getDeclaredFunctions().flatMap {
            problemsOfFunction(
                it,
                where,
                functionNamed(it),
                state = state,
                component = record && JavaRecords.isComponentSite(type, it),
            )
        }
        return (problems(type, where, named = named) + constructorParameters + properties + functions).distinct()
    }

    /**
     * The problems of the annotations on [function] of the type described as [owner], and on its parameters; a
     * [processor]'s function may take `@Retry`, and a [state]'s `@Access`; `@Name` is refused where [named] says what
     * names the function's thing instead.
     */
    fun problemsOfFunction(
        function: KSFunctionDeclaration,
        owner: String,
        named: String?,
        processor: Boolean = false,
        state: Boolean = false,
        component: Boolean = false,
    ): List<String> {
        val where = "$owner's function ${function.simpleName.asString()}"
        val own = problems(function, where, processor, state, command = component, named = named)
        return own + function.parameters.flatMap {
            problems(it, "$where's parameter ${it.name?.asString()}", command = component)
        }
    }
}
