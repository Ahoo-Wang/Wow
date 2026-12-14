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

import com.fasterxml.jackson.annotation.JsonGetter
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.JsonValue
import com.google.devtools.ksp.getVisibility
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSPropertyAccessor
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin
import com.google.devtools.ksp.symbol.Visibility
import me.ahoo.wow.compiler.model.symbol.AnnotationArguments
import me.ahoo.wow.compiler.model.symbol.JacksonLeafTypes
import me.ahoo.wow.compiler.model.symbol.ModelNames
import me.ahoo.wow.compiler.model.symbol.QueryBeans
import me.ahoo.wow.compiler.model.symbol.aliased
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.binaryName
import me.ahoo.wow.compiler.model.symbol.declarations
import me.ahoo.wow.compiler.model.symbol.explicitJsonPropertyName
import me.ahoo.wow.compiler.model.symbol.hierarchyProperties
import me.ahoo.wow.compiler.model.symbol.isOf
import me.ahoo.wow.compiler.model.symbol.jsonIgnored
import me.ahoo.wow.compiler.model.symbol.jsonIgnoredAt
import me.ahoo.wow.compiler.model.symbol.jsonIgnoredProperties
import me.ahoo.wow.compiler.model.symbol.suppresses

/**
 * The `@Suppress` name that silences the warning for Kotlin `internal` properties on aggregate states, events or
 * commands whose JVM accessors carry Kotlin `$module` mangling (#9484).
 */
internal const val INTERNAL_SERIALIZED_PROPERTY = "InternalSerializedProperty"

/**
 * Warns when an aggregate's state, event, command, or a nested Kotlin class they serialize declares a backing-field
 * `internal var`, `internal val`, or `internal set` property whose public JVM getter/setter carries Kotlin `$module`
 * mangling (e.g. `getLimit$my_module`), causing Jackson to persist and read the Gradle module name as part of the
 * JSON property key (#9484).
 *
 * Excludes non-persisted computed properties without a backing field (`!hasBackingField`), `@JvmField` properties
 * (compiled as plain fields without mangled accessors), accessor-targeted `@get:JsonIgnore` / `@set:JsonIgnore` /
 * `java.beans.Transient` / `@JvmSynthetic` / `@JvmName` marks, properties whose mangled accessors carry an explicit
 * non-empty `@get:JsonProperty` / `@set:JsonProperty` / `@get:JsonGetter` / `@set:JsonSetter` stable wire name, value
 * classes, enums, objects, `@JsonValue` types, and declarations silenced via `@Suppress("InternalSerializedProperty")`
 * on the property, its declaring class, the owning state/event/command, or the `@AggregateRoot`.
 *
 * Plain `@JsonIgnore`, `@JsonProperty("name")`, and `@JsonIgnoreProperties("name")` target the private field or the
 * unmangled name and do NOT prevent Jackson from serializing or deserializing the `$module`-mangled JVM accessors, so
 * they still warn.
 */
internal object InternalSerializedProperties {
    private val KOTLIN_ORIGINS: Set<Origin> = setOf(Origin.KOTLIN, Origin.KOTLIN_LIB)
    private val UNWALKED_PACKAGES: List<String> = JacksonLeafTypes.UNWALKED_PACKAGES + ModelNames.FRAMEWORK_PACKAGES
    private val JVM_FIELD: String = JvmField::class.java.name
    private val JVM_NAME: String = JvmName::class.java.name
    private val JVM_SYNTHETIC: String = JvmSynthetic::class.java.name
    private val JSON_VALUE: String = JsonValue::class.java.name
    private const val BEANS_TRANSIENT: String = "java.beans.Transient"
    private const val VALUE: String = AnnotationArguments.VALUE

    fun warnings(
        root: KSClassDeclaration,
        state: KSClassDeclaration,
        commands: List<KSClassDeclaration>,
        events: List<KSClassDeclaration>,
        problems: MutableList<String>,
    ): List<String> {
        if (root.suppresses(INTERNAL_SERIALIZED_PROPERTY, problems)) {
            return emptyList()
        }
        val warnings = mutableListOf<String>()
        val visited = hashSetOf<String>()
        inspect(state, "state", visited, warnings, problems)
        events.distinctBy { it.binaryName() }
            .filterNot { it.isUnwalked() }
            .forEach { inspect(it, "event", visited, warnings, problems) }
        commands.distinctBy { it.binaryName() }
            .filterNot { it.isUnwalked() }
            .forEach { inspect(it, "command", visited, warnings, problems) }
        return warnings
    }

    private fun inspect(
        owner: KSClassDeclaration,
        role: String,
        visited: MutableSet<String>,
        warnings: MutableList<String>,
        problems: MutableList<String>,
    ) {
        if (!visited.add(owner.binaryName()) || !isInspectable(owner) || owner.suppresses(INTERNAL_SERIALIZED_PROPERTY, problems)) {
            return
        }
        val ignoredProperties = owner.jsonIgnoredProperties(problems)
        val ownerName = owner.simpleName.asString()
        owner.hierarchyProperties()
            .distinctBy { it.simpleName.asString() }
            .forEach { property ->
                if (property.extensionReceiver != null) return@forEach
                val name = property.simpleName.asString()
                checkProperty(owner, ownerName, role, property, name, warnings, problems)
                if (property.hasBackingField && name !in ignoredProperties && !property.jsonIgnored(problems)) {
                    walkNestedTypes(property.type.resolve(), visited, warnings, problems)
                }
            }
    }

    private fun checkProperty(
        owner: KSClassDeclaration,
        ownerName: String,
        role: String,
        property: KSPropertyDeclaration,
        name: String,
        warnings: MutableList<String>,
        problems: MutableList<String>,
    ) {
        if (isSkipped(owner, property, problems)) return
        val propertyInternal = property.getVisibility() == Visibility.INTERNAL
        val setterInternal = property.isMutable && property.setter.isInternal(propertyInternal)
        val getterMangled = propertyInternal && !getterHandled(property, problems)
        val setterMangled = setterInternal && !setterHandled(property, problems)
        if (getterMangled || setterMangled) {
            warnings += formatWarning(role, ownerName, name, property.isMutable, getterMangled, setterMangled)
        }
    }

    private fun isSkipped(
        owner: KSClassDeclaration,
        property: KSPropertyDeclaration,
        problems: MutableList<String>,
    ): Boolean {
        if (property.origin !in KOTLIN_ORIGINS || !property.hasBackingField || property.hasAnnotation(JVM_FIELD)) {
            return true
        }
        val declaring = property.parentDeclaration as? KSClassDeclaration
        if (declaring != null && declaring.isUnwalked()) return true
        return property.suppresses(INTERNAL_SERIALIZED_PROPERTY, problems) ||
            (declaring != null && declaring != owner && declaring.suppresses(INTERNAL_SERIALIZED_PROPERTY, problems))
    }

    private fun walkNestedTypes(
        type: KSType,
        visited: MutableSet<String>,
        warnings: MutableList<String>,
        problems: MutableList<String>,
    ) {
        if (type.isError) return
        val unwrapped = (type.declaration as? KSTypeAlias)?.let { type.aliased(it) } ?: type
        if (QueryBeans.ignoredType(unwrapped)) return
        val declaration = unwrapped.declaration as? KSClassDeclaration
        if (declaration != null && declaration.origin == Origin.KOTLIN && !declaration.isUnwalked()) {
            inspect(declaration, "nested class", visited, warnings, problems)
        }
        unwrapped.arguments.forEach { argument ->
            argument.type?.resolve()?.let { walkNestedTypes(it, visited, warnings, problems) }
        }
    }

    private fun isInspectable(type: KSClassDeclaration): Boolean {
        if (type.classKind != ClassKind.CLASS && type.classKind != ClassKind.INTERFACE) return false
        if (Modifier.VALUE in type.modifiers || Modifier.INLINE in type.modifiers) return false
        if (type.hasJsonValue()) return false
        return true
    }

    private fun KSClassDeclaration.hasJsonValue(): Boolean = declarations.any { member ->
        member.hasAnnotation(JSON_VALUE) ||
            (member is KSPropertyDeclaration && member.getter?.hasAnnotation(JSON_VALUE) == true)
    }

    private fun KSClassDeclaration.isUnwalked(): Boolean {
        val qualified = qualifiedName?.asString().orEmpty()
        return qualified.isEmpty() || UNWALKED_PACKAGES.any { qualified.startsWith(it) }
    }

    private fun KSPropertyAccessor?.isInternal(propertyInternal: Boolean): Boolean {
        val modifiers = this?.modifiers.orEmpty()
        return when {
            Modifier.PRIVATE in modifiers || Modifier.PROTECTED in modifiers -> false
            Modifier.INTERNAL in modifiers -> true
            else -> propertyInternal
        }
    }

    private fun getterHandled(property: KSPropertyDeclaration, problems: MutableList<String>): Boolean {
        val getters = property.declarations().mapNotNull { it.getter }.toList()
        if (getters.isEmpty()) return false
        if (getters.any { it.hasAnnotation(JVM_SYNTHETIC) || it.hasAnnotation(JVM_NAME) || it.isBeansTransient() }) {
            return true
        }
        if (jsonIgnoredAt(getters, problems)) {
            return true
        }
        return getters.any { it.hasExplicitGetterName(problems) }
    }

    private fun setterHandled(property: KSPropertyDeclaration, problems: MutableList<String>): Boolean {
        val setter = property.setter ?: return false
        if (setter.hasAnnotation(JVM_SYNTHETIC) || setter.hasAnnotation(JVM_NAME) || setter.isBeansTransient()) {
            return true
        }
        if (jsonIgnoredAt(listOf(setter), problems)) {
            return true
        }
        return setter.hasExplicitSetterName(problems)
    }

    private fun KSAnnotated.hasExplicitGetterName(problems: MutableList<String>): Boolean =
        explicitJsonPropertyName(problems) != null ||
            argumentsOf(JsonGetter::class, problems)?.string(VALUE)?.isNotEmpty() == true

    private fun KSAnnotated.hasExplicitSetterName(problems: MutableList<String>): Boolean =
        explicitJsonPropertyName(problems) != null ||
            argumentsOf(JsonSetter::class, problems)?.string(VALUE)?.isNotEmpty() == true

    private fun KSAnnotated.isBeansTransient(): Boolean {
        val annotation = annotations.firstOrNull { it.isOf(BEANS_TRANSIENT) } ?: return false
        val value = (annotation.arguments + annotation.defaultArguments)
            .firstOrNull { it.name?.asString() == VALUE }?.value
        return value != false
    }

    private fun KSAnnotated.hasAnnotation(qualifiedName: String): Boolean = annotations.any { it.isOf(qualifiedName) }

    private fun formatWarning(
        role: String,
        ownerName: String,
        name: String,
        mutable: Boolean,
        getterMangled: Boolean,
        setterMangled: Boolean,
    ): String = when {
        getterMangled && setterMangled ->
            "$role $ownerName's internal var $name compiles to public JVM getter/setter accessors with Kotlin " +
                "\$module mangling, so Jackson persists it under a JSON key containing the Gradle module name " +
                "(breaking snapshot/payload deserialization if the module is renamed): use `var $name ... private " +
                "set`, bind a stable wire name with `@get:JsonProperty(\"$name\") @set:JsonProperty(\"$name\")`, " +
                "mark it `@get:JsonIgnore @set:JsonIgnore` if not persisted, or silence with " +
                "@Suppress(\"$INTERNAL_SERIALIZED_PROPERTY\")"
        getterMangled -> {
            val kind = if (mutable) "internal var" else "internal val"
            "$role $ownerName's $kind $name compiles to a public JVM getter with Kotlin \$module mangling, so " +
                "Jackson persists it under a JSON key containing the Gradle module name (breaking snapshot/payload " +
                "deserialization if the module is renamed): make it public, bind a stable wire name with " +
                "`@get:JsonProperty(\"$name\")`, mark it `@get:JsonIgnore` if not persisted, or silence with " +
                "@Suppress(\"$INTERNAL_SERIALIZED_PROPERTY\")"
        }
        else ->
            "$role $ownerName's var $name has an internal setter that compiles to a public JVM setter with Kotlin " +
                "\$module mangling, leaking the Gradle module name into Jackson's schema and deserializer: use " +
                "`private set`, bind a stable wire name with `@set:JsonProperty(\"$name\")`, mark the setter " +
                "`@set:JsonIgnore`, or silence with @Suppress(\"$INTERNAL_SERIALIZED_PROPERTY\")"
    }
}
