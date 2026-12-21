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

import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.getVisibility
import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin
import com.google.devtools.ksp.symbol.Visibility
import me.ahoo.wow.api.annotation.Blocking
import me.ahoo.wow.api.annotation.Upgrade
import me.ahoo.wow.compiler.model.symbol.AnnotationSet
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.declaredReturn
import me.ahoo.wow.compiler.model.symbol.isKotlinProtected
import me.ahoo.wow.compiler.model.symbol.isOf
import me.ahoo.wow.compiler.model.symbol.resolveExpanded
import me.ahoo.wow.compiler.model.symbol.sourceName
import me.ahoo.wow.compiler.model.symbol.unreachableDeclaration
import me.ahoo.wow.compiler.model.symbol.unreachableReason

/**
 * An `@Upgrade` function as the model processor read it: the event it upgrades, by its qualified name
 * (null when the annotation does not resolve), the revision it upgrades from, and what is wrong with its signature.
 */
internal class UpgradeFunction(
    val declaration: KSFunctionDeclaration,
    val event: String?,
    val from: Int,
    val binding: UpgradeBinding,
    val problems: List<String>,
    val travelling: Boolean = false,
) {
    /** How messages name the function. */
    val name: String get() = binding.function
}

/** An upgrade the generated model registers: `upgrade<event>(from) { function(node) }`. */
internal data class UpgradeBinding(
    val event: String,
    val from: Int,
    /** The function's qualified name, which the generated model calls with no instance. */
    val function: String,
    /** Whether the function takes an `ObjectNode`, to which the generated model casts the payload. */
    val objectNode: Boolean,
)

/**
 * Reads `@Upgrade` functions and checks the chains they form: an event at revision `n` needs exactly
 * one upgrade from each of the revisions 1 to `n - 1`.
 */
internal object UpgradeResolver {
    val UPGRADE: String = Upgrade::class.java.name
    private val BLOCKING = Blocking::class.java.name
    private const val JSON_NODE = "tools.jackson.databind.JsonNode"
    private const val OBJECT_NODE = "tools.jackson.databind.node.ObjectNode"
    private val NODES = setOf(JSON_NODE, OBJECT_NODE)
    private const val EVENT = "event"
    private const val FROM = "from"

    /**
     * The upgrade [function], annotated `@Upgrade`; one whose `@Upgrade` has an argument without a value upgrades no
     * event, with that problem.
     */
    fun read(function: KSFunctionDeclaration, travelling: Boolean = false): UpgradeFunction {
        val name = function.qualifiedName?.asString() ?: function.simpleName.asString()
        val unread = mutableListOf<String>()
        val upgrade = function.argumentsOf(Upgrade::class, unread)
        val event = upgrade?.type(EVENT)?.declaration?.sourceName()
        val from = upgrade?.int(FROM) ?: 0
        val parameter = function.parameters.singleOrNull()?.type?.resolveExpanded()
        val returned = function.declaredReturn()
        val takesNode = function.extensionReceiver == null && parameter?.qualifiedName() in NODES
        val returnsNode = returned?.qualifiedName() in NODES && returned?.isMarkedNullable == false
        val problems = buildList {
            addAll(unread)
            addAll(AnnotationSet.nameProblems(function, "upgrade $name", AnnotationSet.NameSites.UPGRADE))
            if (!takesNode || !returnsNode) {
                add(
                    "upgrade $name must take one JsonNode or ObjectNode (tools.jackson.databind) and return " +
                        "a non-null one",
                )
            }
            if (Modifier.SUSPEND in function.modifiers) {
                add("upgrade $name suspends: an upgrade does no I/O")
            }
            if (function.annotations.any { it.isOf(BLOCKING) }) {
                add("upgrade $name is annotated @Blocking: an upgrade does no I/O")
            }
            addAll(placeProblems(function, name, travelling))
        }
        val binding = UpgradeBinding(
            event = event.orEmpty(),
            from = from,
            function = name,
            objectNode = parameter?.qualifiedName() == OBJECT_NODE,
        )
        return UpgradeFunction(function, event, from, binding, problems, travelling)
    }

    /**
     * Whether [event]'s class comes from a dependency, its api module, and not from this module's sources: a consumer
     * of another context that depends on that module takes the class too.
     */
    fun fromDependency(event: KSClassDeclaration): Boolean =
        event.origin == Origin.KOTLIN_LIB || event.origin == Origin.JAVA_LIB

    /**
     * The `@Upgrade` functions written on [event]'s own class when the class comes from a dependency, its api module:
     * in its companion object, in the class itself when it is an `object`, or as a static method of a Java class.
     * They travel with the event to every module that reads it, so each is public and upgrades [event] itself; one in
     * a class of this module is read with the module's other upgrades.
     */
    fun travelling(event: KSClassDeclaration): List<UpgradeFunction> {
        if (!fromDependency(event)) return emptyList()
        val eventName = event.sourceName()
        val simpleName = event.simpleName.asString()
        val owners = sequenceOf(event) + event.declarations.filterIsInstance<KSClassDeclaration>()
            .filter { it.isCompanionObject }
        return owners.flatMap { it.getDeclaredFunctions() }
            .filter { function -> function.annotations.any { it.isOf(UPGRADE) } }
            .map { function ->
                val upgrade = read(function, travelling = true)
                val travelling = buildList {
                    hidden(function)?.let { (declaration, visibility) ->
                        val where = if (declaration == function) "" else " in ${declaration.simpleName.asString()}"
                        add(
                            "upgrade ${upgrade.name} is $visibility$where, in the module of $simpleName: the model " +
                                "of each module that reads $simpleName calls it, so it is public",
                        )
                    }
                    if (upgrade.event != null && upgrade.event != eventName) {
                        add(
                            "upgrade ${upgrade.name} upgrades ${upgrade.event} but is declared in $simpleName: put it " +
                                "on ${upgrade.event} itself, in its companion object (a static method of a Java class)",
                        )
                    }
                }
                UpgradeFunction(
                    function,
                    upgrade.event,
                    upgrade.from,
                    upgrade.binding,
                    upgrade.problems + travelling,
                    travelling = true,
                )
            }
            .toList()
    }

    /**
     * Why the generated model cannot call [function], named [name]: private, protected (left to [hidden] for a
     * [travelling] one), declared in a class it cannot reach, or a member of a class.
     */
    private fun placeProblems(function: KSFunctionDeclaration, name: String, travelling: Boolean): List<String> =
        buildList {
            if (function.isPrivate()) {
                add("upgrade $name is private: the generated model calls it")
            }
            if (function.isKotlinProtected() && !travelling) {
                add(
                    "upgrade $name is protected: the generated model calls it from outside the class, " +
                        "so it is public or internal",
                )
            }
            function.parentDeclaration?.unreachableDeclaration()?.let { unreachableOwner ->
                val visibility = if (unreachableOwner.isPrivate()) "private" else "protected"
                add(
                    "upgrade $name is declared in $visibility ${unreachableOwner.simpleName.asString()}: " +
                        "the generated model names it",
                )
            }
            if (!isStatic(function)) {
                add(
                    "upgrade $name is a member of a class: it must be a top-level function, a member of an object " +
                        "(a companion object included) or a Java static method, since the model calls it with no " +
                        "instance",
                )
            }
        }

    /**
     * The first declaration of [function]'s nesting chain, itself included, that another module's generated code
     * cannot call, with its visibility in words; `private` is left to [read], which reports it.
     */
    private fun hidden(function: KSFunctionDeclaration): Pair<KSDeclaration, String>? =
        generateSequence<KSDeclaration>(function) { it.parentDeclaration }
            .map { it to it.getVisibility() }
            .firstOrNull { (_, visibility) -> visibility != Visibility.PUBLIC && visibility != Visibility.PRIVATE }
            ?.let { (declaration, visibility) ->
                declaration to when (visibility) {
                    Visibility.INTERNAL -> "internal"
                    Visibility.JAVA_PACKAGE -> "package-private"
                    else -> "protected"
                }
            }

    private fun isStatic(function: KSFunctionDeclaration): Boolean {
        val parent = function.parentDeclaration ?: return true
        return Modifier.JAVA_STATIC in function.modifiers ||
            (parent as? KSClassDeclaration)?.classKind == ClassKind.OBJECT
    }

    private fun KSType.qualifiedName(): String? = declaration.qualifiedName?.asString()

    /**
     * The problems of the upgrades of an event, [simpleName] at [revision], declared by [upgrades]: their signatures,
     * a revision out of range, two from one revision, and a revision with none. An event above revision 1 with no
     * upgrade at all is a problem like a gap: the log may hold its earlier revisions, and nothing would upgrade them.
     */
    fun chainProblems(
        simpleName: String,
        revision: Int,
        upgrades: List<UpgradeFunction>,
        generatedPackage: String? = null,
    ): List<String> {
        if (upgrades.isEmpty()) {
            return if (revision > 1) {
                val from = if (revision == 2) "revision 1" else "each of the revisions ${(1 until revision).joinToString()}"
                listOf(
                    "event $simpleName is at revision $revision but has no @Upgrade: declare one from $from, as " +
                        "@Upgrade(event = $simpleName::class, from = 1) on a function from JsonNode to JsonNode, in " +
                        "$simpleName's companion object (a static method of a Java class), where it travels with " +
                        "the event to the modules that read it, or in this module",
                )
            } else {
                emptyList()
            }
        }
        val range = if (revision > 1) "so its upgrades go from revision 1 to ${revision - 1}" else "which needs none"
        val outOfRange = upgrades.filter { it.from !in 1 until revision }.map {
            "upgrade ${it.name} of $simpleName from revision ${it.from}: $simpleName is at revision $revision, $range"
        }
        val duplicates = upgrades.groupBy { it.from }.filterValues { it.size > 1 }.map { (from, twice) ->
            "two upgrades of $simpleName from revision $from: ${twice.joinToString { it.name }}"
        }
        val missing = (1 until revision) - upgrades.map { it.from }.toSet()
        val gaps = if (missing.isEmpty()) {
            emptyList()
        } else {
            listOf(
                "event $simpleName is at revision $revision but has no upgrade from revision ${missing.joinToString()}"
            )
        }
        val reachability = generatedPackage?.let { pkg ->
            upgrades.mapNotNull { upgrade -> packageProblem(upgrade, pkg) }
        }.orEmpty()
        return upgrades.flatMap { it.problems } + reachability + outOfRange + duplicates + gaps
    }

    /**
     * Why the generated model in [generatedPackage] cannot call [upgrade] across Java package boundaries; null when
     * it is reachable, travelling (already checked for public visibility), or already reported as private/protected.
     */
    private fun packageProblem(upgrade: UpgradeFunction, generatedPackage: String): String? {
        if (upgrade.travelling || upgrade.declaration.unreachableDeclaration(null) != null) return null
        if (upgrade.declaration.unreachableDeclaration(generatedPackage) == null) return null
        val reason = upgrade.declaration.unreachableReason(generatedPackage) ?: return null
        return "upgrade ${upgrade.name} $reason: the generated model, in package $generatedPackage, calls it, so it " +
            "is public"
    }
}
