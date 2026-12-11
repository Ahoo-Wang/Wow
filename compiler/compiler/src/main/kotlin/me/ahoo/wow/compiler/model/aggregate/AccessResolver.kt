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

import com.fasterxml.jackson.annotation.JsonValue
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.isConstructor
import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin
import me.ahoo.wow.api.annotation.Access
import me.ahoo.wow.api.annotation.Blocking
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.compiler.model.KotlinNames
import me.ahoo.wow.compiler.model.symbol.AnnotationArguments
import me.ahoo.wow.compiler.model.symbol.allSupertypesBfs
import me.ahoo.wow.compiler.model.symbol.annotatedIn
import me.ahoo.wow.compiler.model.symbol.annotationClass
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.declarationsIn
import me.ahoo.wow.compiler.model.symbol.directSuperClassesAndInterfaces
import me.ahoo.wow.compiler.model.symbol.isKotlinProtected
import me.ahoo.wow.compiler.model.symbol.isModuleInternal
import me.ahoo.wow.compiler.model.symbol.isOf
import me.ahoo.wow.compiler.model.symbol.jsonPropertiesIn
import me.ahoo.wow.compiler.model.symbol.jsonWriteOnlyIn
import me.ahoo.wow.compiler.model.symbol.sourceName
import me.ahoo.wow.manifest.AccessAttributeName
import me.ahoo.wow.manifest.QueryFieldNames

/**
 * An access attribute of an aggregate, a state member marked `@Access`: the generated model reads it in
 * `access(<State>Access.<constant>) { state -> … }`. [member] is the member's name and [property] whether it is a
 * property, read without a call; [name] the attribute's published name; [valueType] the Kotlin class of each value
 * (`kotlin.String`, an enum's qualified name); [type] its Manifest type (`STRING`, `INTEGER`, `BOOLEAN`); [multiple]
 * whether it holds several values and [nullable] whether a single one may be absent; [internalValue] whether the class
 * of its values is internal, so its reference is. A member whose values are a value class wrapping one of those
 * (`@JvmInline value class DepartmentId(val value: String)`) publishes the wrapped value, which [unwrap], the value
 * class's property, reads.
 */
internal data class AccessBinding(
    val member: String,
    val property: Boolean,
    val name: String,
    val valueType: String,
    val type: String,
    val multiple: Boolean,
    val internalValue: Boolean = false,
    val nullable: Boolean = false,
    val unwrap: String? = null,
) {
    /** The constant of `<State>Access` that holds its reference: [name] in upper snake case, as a query field's. */
    val constant: String get() = QueryFieldNames.upperSnake(name)

    /** How the generated model reads the attribute's value from `state`: the member, its value classes unwrapped. */
    val read: String
        get() {
            val member = KotlinNames.quoted(member).let { if (property) "state.$it" else "state.$it()" }
            val unwrap = unwrap?.let(KotlinNames::quoted)
            return when {
                unwrap == null -> member
                multiple -> "$member.map { it.$unwrap }"
                nullable -> "$member?.$unwrap"
                else -> "$member.$unwrap"
            }
        }
}

/**
 * Finds and checks the `@Access` members of an aggregate's state, its own and inherited ones: properties and functions
 * without parameters, neither private, extension, suspending nor `@Blocking`, of a value type an access attribute
 * takes ([valueOf]), each named as `@Access` says, by the rule of [AccessAttributeName], the names unique ignoring
 * case. That the member is pure and cheap (no clock, no randomness) the compiler cannot see: `@Access` says so.
 *
 * An attribute never holds a sensitive value: an access attribute is answered raw as
 * `access.<name>` by every read of the state and on its published stream, and a query compares and groups it. So a
 * member that is `@Sensitive`, or overrides one that is, or is the getter Jackson joins to a `@Sensitive` property
 * ([jsonPropertiesIn]: `getPhone()` or `@JsonProperty("phone") fun mobile()` of a field `phone`), or whose
 * values are of a `@Sensitive` type (a value class or an enum, including one sensitive through its `@JsonValue` member,
 * or one wrapping a `@Sensitive` property), is refused.
 * What any other function computes from a sensitive field the compiler cannot see: deriving an attribute from one is
 * the author's to avoid.
 *
 * Nor a write-only value (#7828), which no read answers and no published stream carries: a member marked write-only
 * ([jsonWriteOnlyIn], which reads the marks alone: `@JsonProperty(access = WRITE_ONLY)` on its field, getter, setter
 * or the state's primary constructor's parameter, or in an annotation that bundles one, a function's being the
 * getter's and those of the property Jackson joins it to), or that overrides one so marked, is refused with the same
 * way out. No type makes
 * a value write-only: Jackson writes a value class by its value, a mark on the property it wraps unread, and a
 * write-only mark stands on no class. What no mark on the member shows, a member whose value Wow's JSON reads and
 * writes under none of its names (an ignored getter beside a named setter, a secondary `@JsonCreator`'s `WRITE_ONLY`
 * parameter), generating the Manifest refuses, as Jackson reads the compiled class (`WriteOnlyAttributes`, #7849).
 */
internal object AccessResolver {
    private val BLOCKING = Blocking::class.java.name
    private val ACCESS = Access::class.java.name
    private val SENSITIVE = Sensitive::class.java.name
    private const val SENSITIVE_MARK = "@Sensitive"
    private const val WRITE_ONLY = "write-only"
    private const val SENSITIVE_FIX = "an access attribute is answered raw on every read and published stream, " +
        "and queries compare and group it, so it holds no sensitive value: remove @Access, or derive the " +
        "attribute from a value that is not sensitive"
    private const val WRITE_ONLY_FIX = "an access attribute is answered raw on every read and published stream, " +
        "and queries compare and group it, so it holds no write-only value: remove @Access, or derive the " +
        "attribute from a value that is not write-only"
    private const val WHERE = "@Access"

    /** The value types by qualified name, Kotlin's and Java's, to the Kotlin class and the Manifest type. */
    private val SCALARS: Map<String, Pair<String, String>> = mapOf(
        "kotlin.String" to ("kotlin.String" to "STRING"),
        "java.lang.String" to ("kotlin.String" to "STRING"),
        "kotlin.Int" to ("kotlin.Int" to "INTEGER"),
        "java.lang.Integer" to ("kotlin.Int" to "INTEGER"),
        "kotlin.Long" to ("kotlin.Long" to "INTEGER"),
        "java.lang.Long" to ("kotlin.Long" to "INTEGER"),
        "kotlin.Boolean" to ("kotlin.Boolean" to "BOOLEAN"),
        "java.lang.Boolean" to ("kotlin.Boolean" to "BOOLEAN"),
    )
    private val COLLECTIONS = setOf(
        "kotlin.collections.List",
        "kotlin.collections.MutableList",
        "kotlin.collections.Set",
        "kotlin.collections.MutableSet",
        "kotlin.collections.Collection",
        "kotlin.collections.MutableCollection",
        "java.util.List",
        "java.util.Set",
        "java.util.Collection",
    )
    private val VALUE_CONTAINERS = COLLECTIONS + setOf(
        "kotlin.collections.Iterable",
        "kotlin.collections.MutableIterable",
        "kotlin.sequences.Sequence",
        "java.lang.Iterable",
        "java.util.Optional",
        "java.util.concurrent.atomic.AtomicReference",
        "java.util.concurrent.atomic.AtomicStampedReference",
        "java.util.concurrent.atomic.AtomicMarkableReference",
    )
    private val MAPS = setOf(
        "kotlin.collections.Map",
        "kotlin.collections.MutableMap",
        "java.util.Map",
    )
    private val PLATFORM_PACKAGES = listOf("java.", "javax.", "jakarta.", "kotlin.", "sun.", "com.sun.", "jdk.")
    private const val RETURNS = "a String, Int, Long, Boolean or enum, a value class wrapping one, or a List, Set or " +
        "Collection of them"
    private val SOURCE: Set<Origin> = setOf(Origin.KOTLIN, Origin.JAVA)

    /** The access attributes of [state], properties before functions, each in declaration order; problems to [problems]. */
    fun of(state: KSClassDeclaration, problems: MutableList<String>): List<AccessBinding> {
        // A property is an attribute by the @Access of the declaration that carries it, an override's own or its
        // supertype's ([declarationsIn]); its type is the property's, a supertype's `T` substituted.
        val properties = state.getAllProperties().mapNotNull { property ->
            property.declarationsIn(
                state
            ).firstOrNull { it.isAccess() }?.let { property(state, property, it, problems) }
        }
        // A function too, by the function that carries it, its own or one it overrides ([declarationsIn]).
        val functions = state.getAllFunctions().mapNotNull { function ->
            function.declarationsIn(
                state
            ).firstOrNull { it.isAccess() }?.let { function(state, function, it, problems) }
        }
        val bindings = (properties + functions).toList()
        bindings.groupBy { it.name.lowercase() }.values.filter { it.size > 1 }.forEach { same ->
            problems += "the state ${state.simpleName.asString()} declares the access attributes " +
                "${same.joinToString { it.name }}, whose names differ only in case: a name is unique ignoring case"
        }
        return bindings
    }

    private fun property(
        state: KSClassDeclaration,
        property: KSPropertyDeclaration,
        annotated: KSPropertyDeclaration,
        problems: MutableList<String>,
    ): AccessBinding? {
        val member = property.simpleName.asString()
        val where = "$WHERE property $member"
        val writeOnly = said(property, property.jsonWriteOnlyIn(state, problems), WRITE_ONLY)
        val found = listOfNotNull(
            "$where is an extension: it is a member of the state".takeIf { property.extensionReceiver != null },
            "$where is private: the generated model reads it".takeIf { property.isPrivate() },
            "$where is protected: the generated model reads it from outside the state, so it is public or internal"
                .takeIf { property.isKotlinProtected() },
            sensitivityOf(state, property)?.let { "$where $it: $SENSITIVE_FIX" },
            writeOnly?.let { "$where $it: $WRITE_ONLY_FIX" },
        )
        problems += found
        return binding(annotated, member, true, where, property.type.resolve(), problems).takeIf { found.isEmpty() }
    }

    private fun function(
        state: KSClassDeclaration,
        function: KSFunctionDeclaration,
        annotated: KSFunctionDeclaration,
        problems: MutableList<String>,
    ): AccessBinding? {
        val member = function.simpleName.asString()
        val where = "$WHERE function $member"
        val writeOnly = said(function, function.jsonWriteOnlyIn(state, problems), WRITE_ONLY)
        val found = listOfNotNull(
            "$where takes parameters: it reads the state only".takeIf { function.parameters.isNotEmpty() },
            "$where is an extension: it is a member of the state".takeIf { function.extensionReceiver != null },
            "$where suspends: deriving an access attribute does no I/O".takeIf { Modifier.SUSPEND in function.modifiers },
            "$where is annotated @Blocking: deriving an access attribute does no I/O".takeIf {
                function.annotatedIn(BLOCKING) != null
            },
            "$where is private: the generated model calls it".takeIf { function.isPrivate() },
            "$where is protected: the generated model calls it from outside the state, so it is public or internal"
                .takeIf { function.isKotlinProtected() },
            sensitivityOf(state, function, problems)?.let { "$where $it: $SENSITIVE_FIX" },
            writeOnly?.let { "$where $it: $WRITE_ONLY_FIX" },
        )
        problems += found
        val returned = function.returnType?.resolve()
        if (returned == null) {
            problems += "$where returns nothing, not $RETURNS"
            return null
        }
        return binding(annotated, member, false, where, returned, problems).takeIf { found.isEmpty() }
    }

    /**
     * The binding of [member], named as the `@Access` of [declaration], the declaration that carries it, says, else
     * [member]; null, told, when it has a problem.
     */
    private fun binding(
        declaration: KSDeclaration,
        member: String,
        property: Boolean,
        where: String,
        returned: KSType,
        problems: MutableList<String>,
    ): AccessBinding? {
        val arguments = declaration.argumentsOf(Access::class, problems) ?: return null
        val name = arguments.string("name").ifEmpty { member }
        val nameProblem = AccessAttributeName.problem(name)?.let { "$where: $it; give another with @Access(\"name\")" }
        val value = valueOf(returned, problems)
        val typeProblem = "$where returns ${returned.render()}, not $RETURNS".takeIf { value == null }
        val sensitiveType = value?.scalar?.sensitive?.let {
            "$where returns ${returned.render()}, whose values are @Sensitive ($it): $SENSITIVE_FIX"
        }
        problems += listOfNotNull(nameProblem, typeProblem, sensitiveType)
        if (nameProblem != null || value == null || sensitiveType != null) {
            return null
        }
        return AccessBinding(
            member,
            property,
            name,
            value.scalar.kotlinType,
            value.scalar.type,
            value.multiple,
            value.scalar.internal,
            value.nullable,
            value.scalar.unwrap,
        )
    }

    /** What an attribute holds, when its type is a value type it takes: its [scalar], one or several. */
    private class Value(val scalar: Scalar, val multiple: Boolean, val nullable: Boolean)

    /**
     * A scalar an attribute takes: the [kotlinType] of its published values, their Manifest [type], whether the class
     * is [internal], and, for a value class wrapping one, the property that [unwrap]s it; [sensitive] names what makes
     * its values `@Sensitive`, null when nothing does.
     */
    private data class Scalar(
        val kotlinType: String,
        val type: String,
        val internal: Boolean = false,
        val unwrap: String? = null,
        val sensitive: String? = null,
    )

    /**
     * The value of an attribute of [type]: a scalar ([scalarOf]), nullable for none, or a collection of
     * non-null scalars, itself not nullable; null for any other type.
     */
    private fun valueOf(type: KSType, problems: MutableList<String>): Value? {
        val resolved = type.expanded()
        if (resolved.qualifiedName !in COLLECTIONS) {
            return scalarOf(
                resolved,
                problems
            )?.let { Value(it, multiple = false, nullable = resolved.isMarkedNullable) }
        }
        if (resolved.isMarkedNullable) {
            return null
        }
        val element = resolved.arguments.singleOrNull()?.type?.resolve()?.expanded() ?: return null
        if (element.isMarkedNullable) {
            return null
        }
        return scalarOf(element, problems)?.let { Value(it, multiple = true, nullable = false) }
    }

    /**
     * The scalar of [type]: a String, Int, Long or Boolean, an enum, or a value class wrapping one of those in a
     * property it does not hide ([wrappedBy]); null for another type.
     */
    private fun scalarOf(type: KSType, problems: MutableList<String>, wrapped: Boolean = false): Scalar? {
        SCALARS[type.qualifiedName]?.let { (kotlinType, manifestType) -> return Scalar(kotlinType, manifestType) }
        val declaration = type.declaration as? KSClassDeclaration ?: return null
        if (declaration.isPrivate() || declaration.isKotlinProtected()) {
            return null
        }
        if (declaration.classKind == ClassKind.ENUM_CLASS) {
            val sensitive = sensitiveValueTypeOf(declaration, problems)
            return Scalar(declaration.sourceName()!!, "STRING", declaration.isModuleInternal(), sensitive = sensitive)
        }
        return if (wrapped) null else wrappedBy(declaration, problems)
    }

    /**
     * The scalar the value class [declaration] wraps, read by the property of its one constructor parameter: one
     * neither nullable nor a value class itself, in a property visible to the generated model (not private, nor
     * internal to another module); null for any other class.
     */
    private fun wrappedBy(declaration: KSClassDeclaration, problems: MutableList<String>): Scalar? {
        if (Modifier.VALUE !in declaration.modifiers && Modifier.INLINE !in declaration.modifiers) {
            return null
        }
        val parameter = declaration.primaryConstructor?.parameters?.singleOrNull() ?: return null
        val property = declaration.getDeclaredProperties()
            .firstOrNull { it.simpleName.asString() == parameter.name?.asString() }
            ?.takeIf { it.isVisibleToModel() } ?: return null
        val wrapped = property.type.resolve().expanded().takeUnless { it.isMarkedNullable } ?: return null
        val name = declaration.simpleName.asString()
        val sensitive = when {
            declaration.isSensitive() -> name
            else -> jsonValueSensitivityOf(declaration, problems)
                ?: sensitivityOf(declaration, property)?.let { "$name.${property.simpleName.asString()}" }
        }
        return scalarOf(wrapped, problems, wrapped = true)?.let {
            it.copy(
                internal = it.internal || declaration.isModuleInternal(),
                unwrap = property.simpleName.asString(),
                sensitive = sensitive ?: it.sensitive,
            )
        }
    }

    /** Whether the generated model in this module can read this property. */
    private fun KSPropertyDeclaration.isVisibleToModel(): Boolean =
        !isPrivate() && (!isModuleInternal() || origin in SOURCE)

    /**
     * What makes [declaration] a sensitive value type (an enum or a value class, or any class written by a `@JsonValue`
     * member), matching the schema generator's `QueryKeywords.sensitiveValueType` and `ValueMember`: declared on the
     * class itself (directly or through a meta-annotation), on its `@JsonValue` member (a property, a function, or an
     * interface getter it implements, unless disabled by `@JsonValue(false)`) or its value class property (itself or
     * any member it overrides across all supertypes), or held by that member's value type through its containers.
     */
    private fun sensitiveValueTypeOf(
        declaration: KSClassDeclaration,
        problems: MutableList<String>,
        within: Set<String> = emptySet(),
    ): String? {
        val key = declaration.qualifiedName?.asString() ?: declaration.simpleName.asString()
        if (key in within || PLATFORM_PACKAGES.any { key.startsWith(it) }) return null
        if (declaration.isSensitive()) return declaration.simpleName.asString()
        val member = jsonValueMemberOf(declaration, problems) ?: valueClassPropertyOf(declaration) ?: return null
        return memberSensitivityOf(declaration, member, problems, within + key)
    }

    /** What makes [declaration] sensitive through its `@JsonValue` member alone; null when it has none or is plain. */
    private fun jsonValueSensitivityOf(
        declaration: KSClassDeclaration,
        problems: MutableList<String>,
    ): String? {
        val member = jsonValueMemberOf(declaration, problems) ?: return null
        val key = declaration.qualifiedName?.asString() ?: declaration.simpleName.asString()
        return memberSensitivityOf(declaration, member, problems, setOf(key))
    }

    private fun memberSensitivityOf(
        owner: KSClassDeclaration,
        member: KSDeclaration,
        problems: MutableList<String>,
        within: Set<String>,
    ): String? {
        val memberSensitive = when (member) {
            is KSPropertyDeclaration -> member.declarationsIn(owner).any { it.isSensitive() }
            is KSFunctionDeclaration -> member.declarationsIn(owner).any { it.isSensitive() }
            else -> false
        }
        if (memberSensitive) return "${owner.simpleName.asString()}.${member.simpleName.asString()}"
        val memberType = when (member) {
            is KSPropertyDeclaration -> member.type.resolve()
            is KSFunctionDeclaration -> member.returnType?.resolve()
            else -> null
        } ?: return null
        val target = unwrapValueType(memberType)?.declaration as? KSClassDeclaration ?: return null
        return sensitiveValueTypeOf(target, problems, within)
    }

    /** The single constructor property a Kotlin value class wraps; null for any other class. */
    private fun valueClassPropertyOf(declaration: KSClassDeclaration): KSPropertyDeclaration? {
        if (Modifier.VALUE !in declaration.modifiers && Modifier.INLINE !in declaration.modifiers) return null
        val parameter = declaration.primaryConstructor?.parameters?.singleOrNull() ?: return null
        return declaration.getDeclaredProperties()
            .firstOrNull { it.simpleName.asString() == parameter.name?.asString() }
    }

    /**
     * The `@JsonValue` member of [declaration], matching `ValueMember.writtenMemberOf`: a getter, 0-arg method, or
     * field on [declaration] or a superclass (respecting `@JsonValue(false)` disabling a method or getter), else the
     * nearest interface's `@JsonValue` getter or 0-arg method (resolved to [declaration]'s implementing member when
     * present, unless disabled by `@JsonValue(false)`).
     */
    private fun jsonValueMemberOf(
        declaration: KSClassDeclaration,
        problems: MutableList<String>,
    ): KSDeclaration? {
        val classes = generateSequence(declaration) { owner ->
            owner.directSuperClassesAndInterfaces().firstOrNull { it.classKind != ClassKind.INTERFACE }
        }.toList()
        val disabled = HashSet<String>()
        for (owner in classes) {
            classJsonValueMemberOf(owner, disabled, problems)?.let { return it }
        }
        return interfaceJsonValueMemberOf(declaration, classes, disabled, problems)
    }

    private fun classJsonValueMemberOf(
        owner: KSClassDeclaration,
        disabled: MutableSet<String>,
        problems: MutableList<String>,
    ): KSDeclaration? {
        val properties = owner.getDeclaredProperties().filter { it.extensionReceiver == null }.toList()
        properties.firstOrNull { property ->
            val mark = property.getter?.jsonValueMark(problems) ?: return@firstOrNull false
            val key = property.jvmGetterKey()
            if (!mark) disabled += key
            mark && key !in disabled
        }?.let { return it }
        owner.zeroArgFunctions().firstOrNull { function ->
            val mark = function.jsonValueMark(problems) ?: return@firstOrNull false
            val key = function.simpleName.asString()
            if (!mark) disabled += key
            mark && key !in disabled
        }?.let { return it }
        return properties.firstOrNull { it.jsonValueMark(problems) == true }
    }

    private fun interfaceJsonValueMemberOf(
        declaration: KSClassDeclaration,
        classes: List<KSClassDeclaration>,
        disabled: Set<String>,
        problems: MutableList<String>,
    ): KSDeclaration? {
        val interfaces = declaration.allSupertypesBfs().filter { it.classKind == ClassKind.INTERFACE }
        for (iface in interfaces) {
            val property = iface.getDeclaredProperties().firstOrNull { candidate ->
                candidate.extensionReceiver == null &&
                    (candidate.getter?.jsonValueMark(problems) == true || candidate.jsonValueMark(problems) == true)
            }
            if (property != null) {
                val key = property.jvmGetterKey()
                if (key in disabled) return null
                return classes.firstNotNullOfOrNull { owner ->
                    owner.getDeclaredProperties().firstOrNull {
                        it.extensionReceiver == null && it.simpleName.asString() == property.simpleName.asString()
                    } ?: owner.zeroArgFunctions().firstOrNull { it.simpleName.asString() == key }
                } ?: property
            }
            val function = iface.zeroArgFunctions().firstOrNull { it.jsonValueMark(problems) == true }
            if (function != null) {
                val key = function.simpleName.asString()
                if (key in disabled) return null
                return classes.firstNotNullOfOrNull { owner ->
                    owner.zeroArgFunctions().firstOrNull { it.simpleName.asString() == key }
                        ?: owner.getDeclaredProperties().firstOrNull {
                            it.extensionReceiver == null && it.jvmGetterKey() == key
                        }
                } ?: function
            }
        }
        return null
    }

    private fun KSClassDeclaration.zeroArgFunctions(): List<KSFunctionDeclaration> =
        getDeclaredFunctions().filter {
            !it.isConstructor() &&
                it.parameters.isEmpty() &&
                it.extensionReceiver == null &&
                Modifier.JAVA_STATIC !in it.modifiers
        }.toList()

    private fun KSAnnotated.jsonValueMark(problems: MutableList<String>): Boolean? =
        argumentsOf(JsonValue::class, problems)?.boolean(AnnotationArguments.VALUE)

    /** The JVM getter name Kotlin generates for this property (`code` -> `getCode`, `isActive` -> `isActive`). */
    private fun KSPropertyDeclaration.jvmGetterKey(): String {
        val name = simpleName.asString()
        return if (name.startsWith("is") && (name.length == 2 || name[2] !in 'a'..'z')) {
            name
        } else {
            "get" + name.replaceFirstChar(Char::uppercaseChar)
        }
    }

    /**
     * Unwraps containers (`List`, `Set`, `Collection`, `Iterable`, `Sequence`, `Map` values, `Array`, `Optional`,
     * reference types), type aliases, and nullability to the underlying value type, cycle-guarded.
     */
    private fun unwrapValueType(type: KSType): KSType? {
        var current = type.expanded()
        val seen = HashSet<KSType>()
        while (seen.add(current)) {
            val qn = current.qualifiedName ?: return current
            val next = when {
                qn == "kotlin.Array" || qn in VALUE_CONTAINERS -> current.arguments.singleOrNull()?.type?.resolve()
                qn in MAPS -> current.arguments.lastOrNull()?.type?.resolve()
                else -> containerSubtypeElementOf(current)
            } ?: return current
            current = next.expanded()
        }
        return current
    }

    private fun containerSubtypeElementOf(type: KSType): KSType? {
        if (type.declaration !is KSClassDeclaration) return null
        val queue = ArrayDeque<KSType>()
        val seen = HashSet<String>()
        queue.addLast(type)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst().expanded()
            val qn = current.qualifiedName
            if (qn == "kotlin.collections.Collection" || qn == "java.util.Collection") {
                return current.arguments.singleOrNull()?.type?.resolve()
            }
            if (qn == "kotlin.collections.Map" || qn == "java.util.Map") {
                return current.arguments.lastOrNull()?.type?.resolve()
            }
            val cls = current.declaration as? KSClassDeclaration ?: continue
            cls.superTypes.map { it.resolve().expanded() }.forEach { superType ->
                val superKey = superType.qualifiedName ?: return@forEach
                if (seen.add(superKey)) queue.addLast(superType)
            }
        }
        return null
    }

    /**
     * What makes [property] of [owner] `@Sensitive`, said after its name (`is @Sensitive`, `overrides Base.phone,
     * which is @Sensitive`): its own annotation, on its field or its getter, or any of the members it overrides across
     * all supertypes; null when none is.
     */
    private fun sensitivityOf(owner: KSClassDeclaration, property: KSPropertyDeclaration): String? =
        said(property, property.declarationsIn(owner).firstOrNull { it.isSensitive() }, SENSITIVE_MARK)

    /**
     * What makes [function] `@Sensitive`, as [sensitivityOf] a property says it: its own annotation, a Java method's
     * (which `@Sensitive`'s getter target allows), or the one of any function it overrides across all supertypes; else,
     * when Jackson takes it as the getter of a property of [state] ([jsonPropertiesIn]: `getPin` or
     * `@JsonProperty("pin") fun mobile()` of a field `pin`), what makes that property `@Sensitive`. Null when none is.
     */
    private fun sensitivityOf(
        state: KSClassDeclaration,
        function: KSFunctionDeclaration,
        problems: MutableList<String>,
    ): String? = said(
        function,
        function.declarationsIn(state).firstOrNull { it.isSensitive() }
            ?: function.jsonPropertiesIn(state, problems).firstNotNullOfOrNull { property ->
                property.declarationsIn(state).firstOrNull { it.isSensitive() }
            },
        SENSITIVE_MARK,
    )

    /**
     * What makes [member] [what] (`@Sensitive`, write-only), said after its name, [marked] being itself, a member it
     * overrides, or, for a function Jackson takes as a property's getter, that property; null when nothing is.
     */
    private fun said(member: KSDeclaration, marked: KSDeclaration?, what: String): String? {
        if (marked == null) {
            return null
        }
        if (marked === member) {
            return "is $what"
        }
        val owner = marked.parentDeclaration?.simpleName?.asString()
        val named = listOfNotNull(owner, marked.simpleName.asString()).joinToString(".")
        val how = if (member is KSFunctionDeclaration && marked is KSPropertyDeclaration) "is the getter of" else "overrides"
        return "$how $named, which is $what"
    }

    /**
     * Whether this declaration carries `@Sensitive`, or an annotation that does (`@Sensitive` on an annotation class),
     * a property's on its field or its getter too.
     */
    private fun KSDeclaration.isSensitive(): Boolean {
        val getter = (this as? KSPropertyDeclaration)?.getter?.annotations.orEmpty()
        return (annotations + getter).any { annotation ->
            annotation.isOf(SENSITIVE) ||
                annotation.annotationClass().annotations.any { it.isOf(SENSITIVE) }
        }
    }

    /** This type with a type alias expanded, its nullability kept. */
    private fun KSType.expanded(): KSType {
        val alias = declaration as? KSTypeAlias ?: return this
        val target = alias.type.resolve().expanded()
        return if (isMarkedNullable) target.makeNullable() else target
    }

    private val KSType.qualifiedName: String? get() = declaration.qualifiedName?.asString()

    private fun KSType.render(): String {
        val name = declaration.simpleName.asString()
        val rendered = if (arguments.isEmpty()) {
            name
        } else {
            name + arguments.joinToString(", ", "<", ">") { it.type?.resolve()?.render() ?: "*" }
        }
        return if (isMarkedNullable) "$rendered?" else rendered
    }

    private fun KSDeclaration.isAccess(): Boolean = annotations.any { it.isOf(ACCESS) }
}
