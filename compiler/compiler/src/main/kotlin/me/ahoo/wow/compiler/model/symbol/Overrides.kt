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
import com.google.devtools.ksp.isConstructor
import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin

/**
 * This property and every declaration it overrides across its supertypes (classes and interfaces, diamond hierarchies
 * included), nearest first and each once: where its annotations are written, which every reader of a property's
 * annotations asks. An annotation is not inherited by an override, so an override that leaves one out still means what
 * any supertype's declaration says, regardless of supertype order. And a property a class inherits with its type
 * substituted (a supertype's `List<T>` as `List<String>`) is a member KSP gives as the class's own: it keeps its
 * property- and getter-targeted annotations but none of its field-targeted ones (`@field:`) or its constructor
 * parameter's, which the supertype's declaration it overrides has, in the module's sources or a library alike.
 */
internal fun KSPropertyDeclaration.declarations(): Sequence<KSPropertyDeclaration> =
    declarations(owner = null)

/**
 * This property and every declaration it overrides when read as a member of [owner], nearest first and each once.
 * When [owner] inherits this property from a superclass without redeclaring it while also implementing an interface
 * that declares the same property, [owner]'s supertypes are walked too so annotations on that interface are found.
 */
internal fun KSPropertyDeclaration.declarationsIn(owner: KSClassDeclaration): Sequence<KSPropertyDeclaration> =
    declarations(owner = owner)

private fun KSPropertyDeclaration.declarations(owner: KSClassDeclaration?): Sequence<KSPropertyDeclaration> = sequence {
    val visited = LinkedHashSet<KSPropertyDeclaration>()
    val queue = ArrayDeque<KSPropertyDeclaration>()
    fun enqueue(property: KSPropertyDeclaration) {
        if (visited.add(property)) queue.addLast(property)
    }
    enqueue(this@declarations)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        yield(current)
        val overridee = current.findOverridee()
        if (overridee != null) {
            enqueue(overridee)
        }
        if (overridee != null || Modifier.OVERRIDE in current.modifiers) {
            current.directOverriddenProperties().forEach(::enqueue)
        }
        if (shouldWalkOwnerSupertypes(current, this@declarations, owner)) {
            current.overriddenPropertiesIn(owner!!).forEach(::enqueue)
        }
    }
}

/**
 * This function and every function it overrides across its supertypes (classes and interfaces, diamond hierarchies
 * included), nearest first and each once.
 */
internal fun KSFunctionDeclaration.declarations(): Sequence<KSFunctionDeclaration> =
    declarations(owner = null)

/**
 * This function and every function it overrides when read as a member of [owner], nearest first and each once.
 */
internal fun KSFunctionDeclaration.declarationsIn(owner: KSClassDeclaration): Sequence<KSFunctionDeclaration> =
    declarations(owner = owner)

private fun KSFunctionDeclaration.declarations(owner: KSClassDeclaration?): Sequence<KSFunctionDeclaration> = sequence {
    val visited = LinkedHashSet<KSFunctionDeclaration>()
    val queue = ArrayDeque<KSFunctionDeclaration>()
    fun enqueue(function: KSFunctionDeclaration) {
        if (visited.add(function)) queue.addLast(function)
    }
    enqueue(this@declarations)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        yield(current)
        val overridee = current.findOverridee() as? KSFunctionDeclaration
        if (overridee != null) {
            enqueue(overridee)
        }
        if (overridee != null || Modifier.OVERRIDE in current.modifiers) {
            current.directOverriddenFunctions().forEach(::enqueue)
        }
        if (shouldWalkOwnerSupertypes(current, this@declarations, owner)) {
            current.overriddenFunctionsIn(owner!!).forEach(::enqueue)
        }
    }
}

/**
 * The function that carries [annotation]: this one, or the nearest one it overrides across all supertypes. An
 * annotation is not inherited by an override, so an override that leaves it out still is the handler its supertype
 * declared, with that declaration's annotation arguments. Null when none of them carries it.
 */
internal fun KSFunctionDeclaration.annotatedIn(annotation: String): KSFunctionDeclaration? =
    declarations().firstOrNull { function ->
        function.annotations.any { it.isOf(annotation) }
    }

/** Whether this function, or one it overrides, carries [annotation] ([annotatedIn]). */
internal fun KSFunctionDeclaration.isHandler(annotation: String): Boolean = annotatedIn(annotation) != null

/**
 * The name this subscription handler goes by in its subscription, `processor.name`: its `@Name` (or the one of the
 * function it overrides), else its own name. A blank `@Name`, one without a value, or a name that is none
 * ([ModelNameCheck]) is one of [problems], described as [where].
 */
internal fun KSFunctionDeclaration.handlerName(where: String, problems: MutableList<String>): String {
    val named = annotatedIn(NAME)?.declaredName(problems)
    if (named != null && named.isBlank()) {
        problems += "$where has a blank @Name: a handler's @Name names its subscription"
        return simpleName.asString()
    }
    ModelNameCheck.problem(where, named, simpleName.asString(), ModelNameCheck.FUNCTION)?.let { problems += it }
    return named ?: simpleName.asString()
}

private const val NAME = "me.ahoo.wow.api.annotation.Name"

/**
 * The annotation class this annotation is of, a type alias it is written through (`typealias Platform =
 * InternalCommand`, `@Platform`) followed to the class it names, at any depth. The class file holds the class's
 * annotation whichever name the source writes, and the node reads that, so [isOf] and the resolvers' `hasAnnotation`
 * read an annotation by its class through this.
 */
internal fun KSAnnotation.annotationClass(): KSDeclaration {
    var declaration = annotationType.resolve().declaration
    while (declaration is KSTypeAlias) {
        declaration = declaration.type.resolve().declaration
    }
    return declaration
}

/** Whether this annotation is of the annotation class [qualifiedName], written by its name or through a type alias. */
internal fun KSAnnotation.isOf(qualifiedName: String): Boolean =
    annotationClass().qualifiedName?.asString() == qualifiedName

private fun shouldWalkOwnerSupertypes(
    current: KSDeclaration,
    root: KSDeclaration,
    owner: KSClassDeclaration?,
): Boolean = current === root && owner != null && !current.isPrivate() && current.parentDeclaration != owner

private val SOURCE_ORIGINS: Set<Origin> = setOf(Origin.KOTLIN, Origin.JAVA)
private val JAVA_ORIGINS: Set<Origin> = setOf(Origin.JAVA, Origin.JAVA_LIB)
private val ROOT_OBJECTS: Set<String> = setOf("kotlin.Any", "java.lang.Object")

/** Direct supertypes of this class, superclass before interfaces, type aliases resolved, `Any`/`Object` omitted. */
internal fun KSClassDeclaration.directSuperClassesAndInterfaces(): List<KSClassDeclaration> {
    val direct = superTypes.mapNotNull { it.resolve().declaration.classOf() }
        .filter { it.qualifiedName?.asString() !in ROOT_OBJECTS }
        .toList()
    val (classes, interfaces) = direct.partition { it.classKind != ClassKind.INTERFACE }
    return classes + interfaces
}

/** All supertypes of this class in BFS order (nearest first, superclass before interfaces), each once; `Any` omitted. */
internal fun KSClassDeclaration.allSupertypesBfs(): List<KSClassDeclaration> {
    val seen = LinkedHashMap<String, KSClassDeclaration>()
    val queue = ArrayDeque<KSClassDeclaration>()
    val selfKey = binaryName()
    directSuperClassesAndInterfaces().forEach { supertype ->
        val key = supertype.binaryName()
        if (key != selfKey && seen.putIfAbsent(key, supertype) == null) queue.addLast(supertype)
    }
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        current.directSuperClassesAndInterfaces().forEach { next ->
            val key = next.binaryName()
            if (key != selfKey && seen.putIfAbsent(key, next) == null) queue.addLast(next)
        }
    }
    return seen.values.toList()
}

private fun KSPropertyDeclaration.directOverriddenProperties(): List<KSPropertyDeclaration> {
    val owner = parentDeclaration as? KSClassDeclaration ?: return emptyList()
    return overriddenPropertiesIn(owner)
}

private fun KSPropertyDeclaration.overriddenPropertiesIn(owner: KSClassDeclaration): List<KSPropertyDeclaration> {
    val name = simpleName.asString()
    val result = mutableListOf<KSPropertyDeclaration>()
    val seenTypes = HashSet<String>()
    val queue = ArrayDeque<KSClassDeclaration>()
    seenTypes.add(owner.binaryName())
    owner.directSuperClassesAndInterfaces().forEach { supertype ->
        if (seenTypes.add(supertype.binaryName())) queue.addLast(supertype)
    }
    while (queue.isNotEmpty()) {
        val supertype = queue.removeFirst()
        val match = supertype.getDeclaredProperties().firstOrNull { candidate ->
            candidate.simpleName.asString() == name && candidate.isOverridableBy(this, supertype)
        }
        if (match != null) {
            result += match
        } else {
            supertype.directSuperClassesAndInterfaces().forEach { next ->
                if (seenTypes.add(next.binaryName())) queue.addLast(next)
            }
        }
    }
    return result
}

private fun KSPropertyDeclaration.isOverridableBy(
    child: KSPropertyDeclaration,
    supertype: KSClassDeclaration,
): Boolean {
    if (isPrivate()) return false
    if (isModuleInternal() && child.origin in SOURCE_ORIGINS && origin !in SOURCE_ORIGINS) return false
    if (!typesMatch(extensionReceiver?.resolve(), child.extensionReceiver?.resolve())) return false
    return Modifier.FINAL !in modifiers && (
        supertype.classKind == ClassKind.INTERFACE ||
            Modifier.OPEN in modifiers ||
            Modifier.ABSTRACT in modifiers ||
            Modifier.OVERRIDE in modifiers
        )
}

private fun KSFunctionDeclaration.directOverriddenFunctions(): List<KSFunctionDeclaration> {
    val owner = parentDeclaration as? KSClassDeclaration ?: return emptyList()
    return overriddenFunctionsIn(owner)
}

private fun KSFunctionDeclaration.overriddenFunctionsIn(owner: KSClassDeclaration): List<KSFunctionDeclaration> {
    val name = simpleName.asString()
    val result = mutableListOf<KSFunctionDeclaration>()
    val seenTypes = HashSet<String>()
    val queue = ArrayDeque<KSClassDeclaration>()
    seenTypes.add(owner.binaryName())
    owner.directSuperClassesAndInterfaces().forEach { supertype ->
        if (seenTypes.add(supertype.binaryName())) queue.addLast(supertype)
    }
    while (queue.isNotEmpty()) {
        val supertype = queue.removeFirst()
        val match = supertype.getDeclaredFunctions().firstOrNull { candidate ->
            !candidate.isConstructor() &&
                candidate.simpleName.asString() == name &&
                candidate.isOverridableBy(this, supertype)
        }
        if (match != null) {
            result += match
        } else {
            supertype.directSuperClassesAndInterfaces().forEach { next ->
                if (seenTypes.add(next.binaryName())) queue.addLast(next)
            }
        }
    }
    return result
}

private fun KSFunctionDeclaration.isOverridableBy(
    child: KSFunctionDeclaration,
    supertype: KSClassDeclaration,
): Boolean {
    if (isPrivate() || Modifier.JAVA_STATIC in modifiers) return false
    if (isModuleInternal() && child.origin in SOURCE_ORIGINS && origin !in SOURCE_ORIGINS) return false
    if (parameters.size != child.parameters.size) return false
    if (!typesMatch(extensionReceiver?.resolve(), child.extensionReceiver?.resolve())) return false
    val overridable = Modifier.FINAL !in modifiers && (
        supertype.classKind == ClassKind.INTERFACE ||
            supertype.origin in JAVA_ORIGINS ||
            Modifier.OPEN in modifiers ||
            Modifier.ABSTRACT in modifiers ||
            Modifier.OVERRIDE in modifiers
        )
    if (!overridable) return false
    return parameters.indices.all { i ->
        typesMatch(parameters[i].type.resolve(), child.parameters[i].type.resolve())
    }
}

private fun typesMatch(superType: KSType?, subType: KSType?): Boolean {
    if (superType == null && subType == null) return true
    if (superType == null || subType == null) return false
    val superDecl = superType.unaliasedDeclaration()
    if (superDecl is KSTypeParameter) return true
    val subDecl = subType.unaliasedDeclaration()
    return superDecl.qualifiedName?.asString() == subDecl.qualifiedName?.asString()
}

private fun KSType.unaliasedDeclaration(): KSDeclaration {
    var decl = declaration
    while (decl is KSTypeAlias) {
        decl = decl.type.resolve().declaration
    }
    return decl
}
