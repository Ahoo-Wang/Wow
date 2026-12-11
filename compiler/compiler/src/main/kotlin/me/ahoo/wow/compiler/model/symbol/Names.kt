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

import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin
import me.ahoo.wow.api.annotation.DependencyName
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.naming.TypeNames

/**
 * The aggregate's name: its `@Name`, else its simple name in `snake_case` ([TypeNames.aggregateName]). A `@Name` with
 * no value is one of [problems] ([declaredName]), and so is a name that is none ([ModelNameCheck]).
 */
internal fun KSClassDeclaration.toName(problems: MutableList<String>): String {
    val declared = declaredName(problems)
    val derived = TypeNames.aggregateName(simpleName.asString(), null)
    val subject = "aggregate ${simpleName.asString()}"
    ModelNameCheck.problem(subject, declared, derived)?.let { problems += it }
    ModelNameCheck.reservedAggregateProblem(subject, declared, derived)?.let { problems += it }
    ModelNameCheck.aggregateNameProblem(subject, declared, derived)?.let { problems += it }
    return declared ?: derived
}

/**
 * The value of this declaration's `@Name`; null without one, or, one of [problems], when KSP evaluated no value for it
 * ([argumentsOf]).
 */
internal fun KSAnnotated.declaredName(problems: MutableList<String>): String? =
    argumentsOf(Name::class, problems)?.string(AnnotationArguments.VALUE)

/**
 * The value of this parameter's `@DependencyName`, the dependency it takes; null without one, or, one of [problems],
 * when KSP evaluated no value for it ([argumentsOf]).
 */
internal fun KSAnnotated.dependencyName(problems: MutableList<String>): String? =
    argumentsOf(DependencyName::class, problems)?.string(AnnotationArguments.VALUE)

/** The JVM binary name of the class (`sample.Commands$Clear`), which keys its schema in the Manifest fragment. */
internal fun KSDeclaration.binaryName(): String {
    val names = generateSequence(this) { it.parentDeclaration }.map { it.simpleName.asString() }
    val packageName = packageName.asString()
    return (if (packageName.isEmpty()) "" else "$packageName.") + names.toList().asReversed().joinToString("$")
}

/** This declaration's class, a type alias read through to the class it names; null for anything else. */
internal fun KSDeclaration.classOf(): KSClassDeclaration? = when (this) {
    is KSClassDeclaration -> this
    is KSTypeAlias -> type.resolve().declaration.classOf()
    else -> null
}

/**
 * [declaration] when it is a concrete class or an object, the concrete classes among its sealed subclasses
 * (`getSealedSubclasses`, which reads a library's classes too) when it is sealed, and none otherwise.
 */
internal fun concreteClasses(declaration: KSClassDeclaration): List<KSClassDeclaration> = when {
    Modifier.SEALED in declaration.modifiers ->
        declaration.getSealedSubclasses().flatMap { concreteClasses(it) }.distinct().toList()

    declaration.classKind == ClassKind.OBJECT -> listOf(declaration)
    declaration.classKind == ClassKind.CLASS && Modifier.ABSTRACT !in declaration.modifiers -> listOf(declaration)
    else -> emptyList()
}

/**
 * The command classes [type] names, as an annotation's class list declares them: a class or an object names itself, a
 * sealed type its concrete subclasses, transitively. `Any`, and an interface or an abstract class that is not sealed,
 * name none.
 */
internal fun commandClassesOf(type: KSType): List<KSClassDeclaration> =
    type.declaration.classOf()?.takeUnless { it.qualifiedName?.asString() in ModelNames.ANY_TYPES }
        ?.let(::concreteClasses).orEmpty()

/**
 * Whether this concrete class can be subclassed at run time (non-final on the JVM): a Kotlin `open class`, a Java
 * class that is neither `final` nor a `record`, or a source `enum` with a constant body (whose constants are anonymous
 * subclasses, so `value.javaClass != Enum::class.java`). Interfaces, sealed and abstract classes are checked before
 * calling this. Compiled-library bodied enums (`KOTLIN_LIB` / `JAVA_LIB`) are reported `FINAL` with empty entry
 * declarations by KSP2 and are refused by `SchemaIntrospector` during Manifest generation and by `AggregateModel`.
 */
internal fun KSClassDeclaration.isOpenConcrete(): Boolean = when (classKind) {
    ClassKind.CLASS -> if (origin in JavaRecords.JAVA) {
        !JavaRecords.isRecord(this) && Modifier.FINAL !in modifiers
    } else {
        Modifier.OPEN in modifiers
    }

    ClassKind.ENUM_CLASS -> if (origin in JavaRecords.JAVA) {
        Modifier.FINAL !in modifiers
    } else {
        hasBodiedEnumEntry()
    }

    else -> false
}

/**
 * Whether any constant of this Kotlin source enum declares a non-synthetic member (function or property) in a
 * constant body, causing `kotlinc` to emit an anonymous subclass per entry. Plain entries with constructor arguments
 * (and empty `{}` bodies, which `kotlinc` compiles as `final`) hold only a synthetic `<init>`.
 */
private fun KSClassDeclaration.hasBodiedEnumEntry(): Boolean =
    declarations.filterIsInstance<KSClassDeclaration>()
        .filter { it.classKind == ClassKind.ENUM_ENTRY }
        .any { entry ->
            entry.getAllFunctions().any { it.origin != Origin.SYNTHETIC } ||
                entry.getAllProperties().any { it.origin != Origin.SYNTHETIC }
        }
