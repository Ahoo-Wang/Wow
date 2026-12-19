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

import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeArgument
import com.google.devtools.ksp.symbol.Variance
import me.ahoo.wow.api.annotation.AfterCommand
import me.ahoo.wow.api.annotation.Blocking
import me.ahoo.wow.api.annotation.OnCommand
import me.ahoo.wow.api.annotation.OnSourcing
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.compiler.model.KotlinNames

/** The names and forms the model processor and its resolvers share. */
internal object ModelNames {
    val BLOCKING = Blocking::class.java.name
    val ON_COMMAND_ANNOTATION: String = OnCommand::class.java.name
    val ON_SOURCING_ANNOTATION: String = OnSourcing::class.java.name
    val AFTER_COMMAND_ANNOTATION: String = AfterCommand::class.java.name
    const val ANY = "kotlin.Any"
    val ANY_TYPES = setOf(ANY, "java.lang.Object")

    /** The system events every aggregate may commit (lifecycle and schedule), by Kotlin name. */
    val SYSTEM_EVENTS: Set<String> =
        (Lifecycle.EVENTS.values + Schedules.EVENTS.values).map { it.canonicalName }.toSet()

    /** The lifecycle commands, by Kotlin name: an after hook may include them. */
    val LIFECYCLE_COMMANDS: Set<String> = Lifecycle.COMMANDS.values.map { it.canonicalName }.toSet()

    /**
     * The system commands every aggregate decides (lifecycle and schedule), by Kotlin name. The compiler sees no
     * `:spi`, so it names them from `:api`'s registries; `ModelNamesTest` pins them to
     * `SystemCommandGroups.DECIDED_BY_EVERY_AGGREGATE`.
     */
    val SYSTEM_COMMANDS: Set<String> = LIFECYCLE_COMMANDS + Schedules.COMMANDS.values.map { it.canonicalName }
    const val ON_COMMAND = "onCommand"
    const val AFTER_COMMAND = "afterCommand"
    const val ON_SOURCING = "onSourcing"
    const val STRING = "kotlin.String"
    const val DECIDE_SCOPE = "me.ahoo.wow.api.decide.DecideScope"
    const val COMMAND = "me.ahoo.wow.api.decide.Command"

    /** The commit of an event, a sourcing function's optional second parameter. */
    const val EVENT_STREAM = "me.ahoo.wow.api.read.EventStream"

    /** Packages of 9.x framework types; Wow's own platform domains live under `me.ahoo.wow` too. */
    val FRAMEWORK_PACKAGES = listOf(
        "me.ahoo.wow.api.",
        "me.ahoo.wow.command.",
        "me.ahoo.wow.event.",
        "me.ahoo.wow.eventsourcing.",
        "me.ahoo.wow.messaging.",
        "me.ahoo.wow.modeling.",
        "me.ahoo.wow.infra.",
        "me.ahoo.wow.ioc.",
        "me.ahoo.wow.saga.",
    )

    /**
     * The Wow types a function may take after its command, as it takes a domain service: the node's read API and its
     * command client, which every host binds. An allow-list, not the 9.x packages subtracted from Wow's: another Wow 10
     * type (a ref, a caller) is no service, and no host would pass one.
     */
    val SERVICES = setOf(
        "me.ahoo.wow.api.read.QueryApi",
        "me.ahoo.wow.api.read.NodeQueryApi",
        "me.ahoo.wow.api.client.CommandClient",
    )

    /**
     * The packages and types only 9.x has, a function taking one refused as code still written for 9.x; the other
     * types under [FRAMEWORK_PACKAGES] are Wow 10's own, or of packages both share.
     */
    val NINE_X_ONLY = listOf(
        "me.ahoo.wow.api.command.",
        "me.ahoo.wow.api.event.",
        "me.ahoo.wow.api.exception.",
        "me.ahoo.wow.api.messaging.",
        "me.ahoo.wow.api.modeling.",
        "me.ahoo.wow.api.Identifier",
    ) + FRAMEWORK_PACKAGES.filterNot { it == "me.ahoo.wow.api." }
    val REACTOR_TYPES = setOf(
        "reactor.core.publisher.Mono",
        "reactor.core.publisher.Flux",
        "org.reactivestreams.Publisher",
    )
}

/**
 * Whether [function], or one it overrides (an annotation is not inherited by an override), is `@Blocking`: the
 * kernel runs it on a virtual thread. On a function returning a Reactor publisher it is a
 * [warnings] entry: the publisher is subscribed on the virtual thread, but a publisher should not block.
 */
internal fun blocking(function: KSFunctionDeclaration, reactor: Boolean, warnings: MutableList<String>): Boolean {
    val blocking = function.annotatedIn(ModelNames.BLOCKING) != null
    if (blocking && reactor) {
        warnings += "${function.simpleName.asString()} is annotated @Blocking and returns a Reactor publisher: " +
            "it is called on a virtual thread, but a publisher should not block; make it a plain function"
    }
    return blocking
}

/** The Reactor publisher type [function] returns, or null when it returns none. */
internal fun reactorReturn(function: KSFunctionDeclaration): String? =
    function.declaredReturn()?.declaration?.qualifiedName?.asString()
        ?.takeIf { it in ModelNames.REACTOR_TYPES }

/**
 * The Kotlin expression of this type's full Java type, built without reflection by the kernel's `Types`: null for a
 * type without type arguments, which is found by its class alone. A type argument is its class
 * (`X::class.javaObjectType`), or its own full type when it has arguments; `out T` is `? extends T`, `in T`
 * `? super T`, and a star projection `?`.
 */
internal fun KSType.javaTypeOf(): String? {
    if (arguments.isEmpty()) {
        return null
    }
    val raw = "${declaration.sourceName()!!}::class.java"
    val arguments = arguments.joinToString(", ") { argument ->
        // Only a star projection has no type.
        fun type(): String = argument.type!!.resolve().argumentOf()
        when (argument.variance) {
            Variance.STAR -> "$TYPES.unbounded()"
            Variance.COVARIANT -> "$TYPES.subtypeOf(${type()})"
            Variance.CONTRAVARIANT -> "$TYPES.supertypeOf(${type()})"
            Variance.INVARIANT -> type()
        }
    }
    return "$TYPES.parameterized($raw, $arguments)"
}

/** This type as a type argument: its full type, or its class. */
private fun KSType.argumentOf(): String = javaTypeOf() ?: "${declaration.sourceName()!!}::class.javaObjectType"

private const val TYPES = "me.ahoo.wow.kernel.Types"

/**
 * This declaration's qualified name as Kotlin source (#6388): KSP gives each segment of its package and of its
 * classes' names without the backticks it was declared in, so each is quoted again where Kotlin reads it only so
 * ([KotlinNames.qualified]); null for a declaration without a qualified name, a local one. The JVM binary name,
 * which the Manifest keys by, is [binaryName].
 */
internal fun KSDeclaration.sourceName(): String? = qualifiedName?.let { KotlinNames.qualified(it.asString()) }

/**
 * This type as Kotlin source, its own nullability aside (a caller that names a class drops it; [renderInFull] keeps
 * it): its [sourceName], with its type arguments each in full (#6389), its variance (`out`, `in`, `*`) and its
 * nullability kept at every depth, so an invariant `Box<String?>` is not written `Box<String>`. A type that does not
 * resolve has no qualified name, and is the name the code wrote, which KSP gives as `<ERROR TYPE: Name>`.
 */
internal fun KSType.render(): String {
    val name = declaration.sourceName()
        ?: declaration.simpleName.asString().removeSurrounding("<ERROR TYPE: ", ">")
    if (arguments.isEmpty()) {
        return name
    }
    return name + arguments.joinToString(", ", "<", ">") { it.render() }
}

/**
 * This type's qualified name, which a check compares and a problem names; a type that does not resolve has none, and
 * is named as its source writes it ([render]).
 */
internal fun KSType.nameAsWritten(): String = declaration.qualifiedName?.asString() ?: render()

/** This type as Kotlin source in full: [render], then its own `?` when it is nullable. */
internal fun KSType.renderInFull(): String = render() + if (isMarkedNullable) "?" else ""

/** A type argument as Kotlin source: its variance, and its type in full; a star projection, `*`, has no type. */
private fun KSTypeArgument.render(): String {
    val type = type?.resolve()?.renderInFull() ?: return "*"
    return when (variance) {
        Variance.COVARIANT -> "out $type"
        Variance.CONTRAVARIANT -> "in $type"
        else -> type
    }
}
