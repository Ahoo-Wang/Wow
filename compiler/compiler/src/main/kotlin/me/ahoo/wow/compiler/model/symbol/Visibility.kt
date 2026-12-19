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

import com.google.devtools.ksp.getVisibility
import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin
import com.google.devtools.ksp.symbol.Visibility

/**
 * Whether this declaration, or one it is nested in, is `internal`: visible in its module alone. A generated
 * declaration that names it is `internal` too, and the module's own code still sees it.
 */
internal fun KSDeclaration.isModuleInternal(): Boolean =
    generateSequence(this) { it.parentDeclaration }.any { Modifier.INTERNAL in it.modifiers }

/**
 * Whether this is a Kotlin `protected` declaration: out of reach of the generated code, which calls it from outside its
 * class. A Java `protected` member is visible in its package, where the generated code is.
 */
internal fun KSDeclaration.isKotlinProtected(): Boolean =
    Modifier.PROTECTED in modifiers && origin != Origin.JAVA && origin != Origin.JAVA_LIB

/**
 * The first declaration in this declaration's nesting chain (itself, or an enclosing declaration) that generated code
 * cannot reach because it is `private` or Kotlin `protected`, or, for generated code in [generatedPackage], a Java
 * declaration visible in another package only ([javaPackageReason]); null when every declaration in the chain is
 * reachable.
 */
internal fun KSDeclaration.unreachableDeclaration(generatedPackage: String? = null): KSDeclaration? =
    firstUnreachable(generatedPackage)?.first

/** The first declaration of this declaration's nesting chain out of reach ([unreachableDeclaration]), and why. */
private fun KSDeclaration.firstUnreachable(generatedPackage: String?): Pair<KSDeclaration, Pair<String, String>>? =
    generateSequence(this) { it.parentDeclaration }
        .mapNotNull { declaration -> declaration.ownVisibility(generatedPackage)?.let { declaration to it } }
        .firstOrNull()

/**
 * Why this declaration is unreachable from generated code in [generatedPackage] (`"is private"`, `"is protected"`,
 * `"is declared in private Outer"`, `"is package-private in package other"`, `"is declared in Outer, package-private
 * in package other"`), or null when every declaration in its nesting chain is reachable.
 */
internal fun KSDeclaration.unreachableReason(generatedPackage: String? = null): String? {
    val (unreachable, reason) = firstUnreachable(generatedPackage) ?: return null
    val (visibility, where) = reason
    val outer = unreachable.simpleName.asString()
    return when {
        unreachable == this -> "is $visibility$where"
        where.isEmpty() -> "is declared in $visibility $outer"
        else -> "is declared in $outer, $visibility$where"
    }
}

/**
 * The visibility that puts this declaration itself out of reach of generated code in [generatedPackage], with the
 * package it is visible in when that is the reason (`"private" to ""`, `"package-private" to " in package other"`);
 * null when it is reachable.
 */
private fun KSDeclaration.ownVisibility(generatedPackage: String?): Pair<String, String>? = when {
    isPrivate() -> "private" to ""
    isKotlinProtected() -> "protected" to ""
    generatedPackage == null -> null
    else -> javaPackageVisibility(generatedPackage)
}

/**
 * Why this Java declaration is out of reach of generated code in [generatedPackage], as
 * `"is package-private in package other"`; null when generated code there can reach it ([javaPackageVisibility]).
 */
internal fun KSDeclaration.javaPackageReason(generatedPackage: String): String? =
    javaPackageVisibility(generatedPackage)?.let { (visibility, where) -> "is $visibility$where" }

/**
 * The visibility of this Java declaration when it puts it out of reach of generated code in [generatedPackage]:
 * package-private or `protected`, which Java makes visible in its own package (and to subclasses), when its package is
 * another (`"package-private" to " in package other"`); null when generated code there can reach it. A Kotlin
 * declaration has no package scope.
 */
private fun KSDeclaration.javaPackageVisibility(generatedPackage: String): Pair<String, String>? {
    val own = packageName.asString()
    if (origin != Origin.JAVA && origin != Origin.JAVA_LIB || own == generatedPackage) return null
    val visibility = when {
        Modifier.PROTECTED in modifiers -> "protected"
        getVisibility() == Visibility.JAVA_PACKAGE -> "package-private"
        else -> return null
    }
    return visibility to " in package $own"
}

/**
 * Why this class cannot be built without an instance of the class around it: it is an inner class, a Kotlin `inner
 * class` or a Java nested class that is not `static` (`"is an inner class"`); null otherwise. Neither the generated
 * code nor Jackson has such an instance. A class nested in an inner class is not inner itself unless it is declared so:
 * Java allows a static class or a record there.
 */
internal fun KSDeclaration.innerReason(): String? = "is an inner class".takeIf { isInner() }

/**
 * Whether this is an inner class. KSP marks a Kotlin one `inner`, not a Java one: a Java class nested in a class is
 * inner unless it is `static` or a record, and one nested in an interface is static. KSP gives a Java class read from
 * the class path no `static`, so only a source one is judged by it; one read from the class path is inner only when
 * KSP marks it so.
 */
private fun KSDeclaration.isInner(): Boolean {
    if (Modifier.INNER in modifiers) return true
    if (this !is KSClassDeclaration || origin != Origin.JAVA) return false
    val outer = parentDeclaration as? KSClassDeclaration ?: return false
    return classKind == ClassKind.CLASS && Modifier.JAVA_STATIC !in modifiers && outer.classKind != ClassKind.INTERFACE &&
        !JavaRecords.isRecord(this)
}

/** Whether this type, or one of its type arguments, names a declaration that is internal to its module. */
internal fun KSType.namesModuleInternal(): Boolean =
    declaration.isModuleInternal() || arguments.any { it.type?.resolve()?.namesModuleInternal() == true }
