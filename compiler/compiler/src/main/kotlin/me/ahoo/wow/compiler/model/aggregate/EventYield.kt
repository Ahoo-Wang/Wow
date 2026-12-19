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
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.Modifier
import me.ahoo.wow.compiler.model.symbol.aliased
import me.ahoo.wow.compiler.model.symbol.allSuperTypesExpanded
import me.ahoo.wow.compiler.model.symbol.iteratedElement
import me.ahoo.wow.compiler.model.symbol.render
import me.ahoo.wow.compiler.model.symbol.sourceName

/**
 * What a decide function or an after hook can produce, read from its return type for the Manifest's `produces`:
 * the qualified names of the classes it yields as events. `Unit` yields none; a collection, array or
 * Reactor publisher yields what its element type yields; a sealed type yields what its subclasses yield; any other
 * class yields itself. A type that does not say what it holds (`Any`, `Decision`, a star projection, a type
 * parameter) gives null. A type alias yields what the type it names yields.
 *
 * An interface or abstract class that is not sealed yields no event by itself: what the function returns is one of
 * its implementations, which the type does not list. [openEvent] finds it, and the function is refused.
 */
internal object EventYield {
    private const val DECISION = "me.ahoo.wow.api.decide.Decision"
    private val NOTHING = setOf(
        "kotlin.Unit",
        "kotlin.Nothing",
        "java.lang.Void",
        "$DECISION.NoOp",
    )
    private val UNKNOWN = setOf("kotlin.Any", "java.lang.Object")
    private val CONTAINERS = setOf(
        "kotlin.collections.List",
        "kotlin.collections.MutableList",
        "kotlin.collections.Collection",
        "kotlin.collections.MutableCollection",
        "kotlin.collections.Iterable",
        "kotlin.collections.MutableIterable",
        "kotlin.collections.Set",
        "kotlin.collections.MutableSet",
        "kotlin.Array",
        "reactor.core.publisher.Mono",
        "reactor.core.publisher.Flux",
        "org.reactivestreams.Publisher",
    )

    /** What [type] yields; null for a star projection, as for any type that does not say. */
    fun of(type: KSType?): List<String>? {
        val declaration = (type ?: return null).declaration
        if (declaration is KSTypeAlias) {
            return of(type.aliased(declaration))
        }
        if (declaration is KSTypeParameter) {
            return null
        }
        val name = declaration.qualifiedName?.asString() ?: return null
        return when {
            name in NOTHING -> emptyList()
            name in UNKNOWN -> null
            name in CONTAINERS -> of(type.arguments.singleOrNull()?.type?.resolve())
            declaration is KSClassDeclaration -> ofClass(type, declaration)
            else -> listOf(declaration.sourceName()!!)
        }
    }

    private fun ofClass(type: KSType, declaration: KSClassDeclaration): List<String>? = when {
        declaration.isDecision() -> null
        // Any Iterable is a container, as the kernel's eventsOf takes it: an ArrayList, a Set, a class of its own.
        declaration.isIterable() -> of(type.iteratedElement(declaration))
        Modifier.SEALED in declaration.modifiers -> sealed(declaration)
        else -> listOf(declaration.sourceName()!!)
    }

    /**
     * The interface or abstract class that is not sealed where [type] yields an event: itself, the type an alias
     * names, its element type, or a subclass of its sealed type; null when there is none. `Unit`, `Any` and the like
     * are concrete classes, and `Decision` is sealed over concrete ones, so none of them is open. A type parameter
     * says nothing of the events, as `Any` does: it is no open type.
     */
    fun openEvent(type: KSType?): KSClassDeclaration? {
        val declaration = (type ?: return null).declaration
        return when {
            declaration is KSTypeAlias -> openEvent(type.aliased(declaration))
            declaration !is KSClassDeclaration -> null
            declaration.topLevelName() in CONTAINERS -> openEvent(type.arguments.singleOrNull()?.type?.resolve())
            declaration.isIterable() -> openEvent(type.iteratedElement(declaration))
            Modifier.SEALED in declaration.modifiers ->
                declaration.getSealedSubclasses().firstNotNullOfOrNull { openEvent(it.asStarProjectedType()) }

            declaration.classKind == ClassKind.INTERFACE || Modifier.ABSTRACT in declaration.modifiers -> declaration
            else -> null
        }
    }

    /**
     * Why [function], whose return type yields the [open] interface or abstract class, is refused, and how its events
     * are listed instead; a [hook] cannot return a decision.
     */
    fun openProblem(function: String, open: KSClassDeclaration, hook: Boolean = false): String {
        val kind = if (open.classKind == ClassKind.INTERFACE) "an interface" else "an abstract class"
        val type = open.asStarProjectedType().render()
        val decision = if (hook) "" else ", or return a Decision and list them in @OnCommand(produces = [...])"
        return "$function returns $type, $kind that is not sealed, so the events it produces are not listed: make " +
            "it a sealed interface whose subclasses are the events, return the event classes themselves (one, or a " +
            "List or Flux of them)$decision"
    }

    /** This class's name as a top-level class's, `package.Simple`: every container's is. */
    private fun KSClassDeclaration.topLevelName(): String = "${packageName.asString()}.${simpleName.asString()}"

    /**
     * Whether this class reaches Kotlin's `Iterable` among its supertypes (#6837): `Iterable` itself is one of the
     * [CONTAINERS], and KSP shows a Java `Iterable` as Kotlin's.
     */
    private fun KSClassDeclaration.isIterable(): Boolean = allSuperTypesExpanded().any {
        it.declaration.sourceName() == ITERABLE
    }

    /** Whether this class is `Decision` or any concrete/sealed subtype of it (`Decision.Events`, `Decision.Rejected`). */
    private fun KSClassDeclaration.isDecision(): Boolean =
        sourceName() == DECISION || allSuperTypesExpanded().any { it.declaration.sourceName() == DECISION }

    private const val ITERABLE = "kotlin.collections.Iterable"

    private fun sealed(declaration: KSClassDeclaration): List<String>? {
        val yielded = declaration.getSealedSubclasses().map { of(it.asStarProjectedType()) }.toList()
        return if (null in yielded) null else yielded.flatMap { it.orEmpty() }.distinct()
    }
}
