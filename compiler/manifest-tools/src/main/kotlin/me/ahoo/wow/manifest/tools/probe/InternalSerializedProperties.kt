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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.introspect.AnnotatedMethod
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KProperty
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Warns during Manifest generation when a Kotlin `internal` property (or `internal set`) of a payload class or any
 * nested object it reaches is written or read by Jackson under its `$<module>`-mangled JVM accessor name (#10571).
 *
 * Unlike source-level guessing, this inspects the compiled [WrittenModel] that Jackson actually builds, so it only
 * warns on properties whose `$<module>`-mangled JVM getter or setter is actually serialized or deserialized without an
 * explicit wire name (`@get:JsonProperty` / `@set:JsonProperty` / `@get:JsonGetter` / `@set:JsonSetter`). Author-written
 * `$` names (such as a public `` `Shape$Pin` `` property, a polymorphic `WRAPPER_OBJECT` type id, an explicit
 * `@get:JsonProperty("Shape$Pin")`, or a Java member containing `$`) never trigger a warning.
 */
internal object InternalSerializedProperties {
    /** A Kotlin `internal` property [property] of [type] serialized/deserialized under the mangled name [wireName]. */
    data class Found(
        val type: Class<*>,
        val property: String,
        val wireName: String,
        val mutable: Boolean,
        val getterMangled: Boolean,
        val setterMangled: Boolean,
    ) {
        val where: String get() = "${type.name}#$property"

        fun formatWarning(): String = when {
            getterMangled && setterMangled ->
                "$where is serialized and deserialized by Jackson under the module-mangled JSON name '$wireName' " +
                    "(breaking deserialization if the Gradle module is renamed): make it public (with `private set` " +
                    "if needed), bind a stable wire name with `@get:JsonProperty(\"$property\") " +
                    "@set:JsonProperty(\"$property\")`, or mark it `@get:JsonIgnore @set:JsonIgnore` if not persisted."
            getterMangled -> {
                val kind = if (mutable) "internal var" else "internal val"
                "$where ($kind) is serialized by Jackson under the module-mangled JSON name '$wireName' (breaking " +
                    "deserialization if the Gradle module is renamed): make it public, bind a stable wire name with " +
                    "`@get:JsonProperty(\"$property\")`, or mark it `@get:JsonIgnore` if not persisted."
            }
            else ->
                "$where has an internal setter deserialized by Jackson under the module-mangled JSON name " +
                    "'$wireName' (leaking the Gradle module name into the schema and deserializer): use `private " +
                    "set`, bind a stable wire name with `@set:JsonProperty(\"$property\")`, or mark the setter " +
                    "`@set:JsonIgnore`."
        }
    }

    /** Emits one warning per affected `(type, property)` reachable from [roots] via [warn]. */
    fun warn(roots: Collection<Class<*>>, models: WrittenModels = WrittenModels(), warn: (String) -> Unit) {
        found(roots, models).forEach { warn(it.formatWarning()) }
    }

    /** Every Kotlin `internal` `$<module>`-mangled property reachable from [roots] in [models]. */
    fun found(roots: Collection<Class<*>>, models: WrittenModels = WrittenModels()): List<Found> =
        Walk().also { walk ->
            roots.distinct().forEach { root -> walk.walk(models.of(root, StateJson.mapper, StateJson.mapper)) }
        }.results()

    private class Walk {
        private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val hits = LinkedHashMap<String, Found>()

        fun walk(model: WrittenModel) = walkNode(model, model.root)

        fun results(): List<Found> = hits.values.toList()

        private fun walkNode(model: WrittenModel, node: Node) {
            when (node) {
                is Node.Bean -> walkObject(model, model.objectOf(node))
                is Node.Array -> walkNode(model, node.element)
                is Node.Map -> {
                    walkNode(model, node.key)
                    walkNode(model, node.value)
                }
                is Node.Reference -> walkNode(model, node.content)
                is Node.Union -> node.branches.forEach { walkNode(model, it.node) }
                is Node.Object, is Node.Declared, is Node.Scalar, is Node.Enum, is Node.Tree, is Node.Unknown -> Unit
            }
        }

        private fun walkObject(model: WrittenModel, owner: Node.Object) {
            if (!seenObjects.add(owner)) return
            val type = owner.type.rawClass
            if (!type.isEnum && !isUnwalked(type)) {
                owner.properties.forEach(::inspectProperty)
            }
            owner.properties.forEach { walkNode(model, it.node) }
            owner.anyGetterValue?.let { walkNode(model, model.laterAt(it)) }
            owner.anySetterValue?.let { walkNode(model, model.laterAt(it)) }
        }

        private fun inspectProperty(property: Node.Property) {
            if ('$' !in property.name || hasExplicitName(property)) return
            val getterHit = if (property.written) mangledAccessorOf(property, isSetter = false) else null
            val setterHit =
                if (property.read == Node.Read.SETTER) mangledAccessorOf(property, isSetter = true) else null
            val representative = getterHit ?: setterHit ?: return
            val key = "${representative.first.name}#${representative.second.name}"
            val found = Found(
                type = representative.first,
                property = representative.second.name,
                wireName = property.name,
                mutable = representative.second is KMutableProperty<*>,
                getterMangled = getterHit != null,
                setterMangled = setterHit != null,
            )
            hits.merge(key, found) { prev, next ->
                prev.copy(
                    getterMangled = prev.getterMangled || next.getterMangled,
                    setterMangled = prev.setterMangled || next.setterMangled,
                )
            }
        }
    }

    private fun hasExplicitName(property: Node.Property): Boolean {
        val serConfig = StateJson.mapper.serializationConfig()
        val deserConfig = StateJson.mapper.deserializationConfig()
        val introspector = serConfig.annotationIntrospector
        return property.members.any { member ->
            introspector.findNameForSerialization(serConfig, member)?.hasSimpleName() == true ||
                introspector.findNameForDeserialization(deserConfig, member)?.hasSimpleName() == true
        }
    }

    private fun mangledAccessorOf(property: Node.Property, isSetter: Boolean): Pair<Class<*>, KProperty<*>>? {
        val arity = if (isSetter) 1 else 0
        val annotated = property.members.filterIsInstance<AnnotatedMethod>().firstOrNull { it.parameterCount == arity }
            ?: return null
        val method = annotated.annotated
        val kprop = kotlinPropertyOf(method, isSetter) ?: return null
        val visible = if (isSetter) (kprop as KMutableProperty<*>).setter.visibility else kprop.visibility
        if (visible != KVisibility.INTERNAL) return null
        val base = if (isSetter) setterBase(kprop.name) else getterBase(kprop.name)
        val suffix = mangledSuffix(base, method.name) ?: return null
        if (!property.internalName.endsWith(suffix)) return null
        return method.declaringClass to kprop
    }

    private fun kotlinPropertyOf(method: Method, isSetter: Boolean): KProperty<*>? {
        val declaring = method.declaringClass
        if (!declaring.isAnnotationPresent(Metadata::class.java)) return null
        return attempt {
            declaring.kotlin.memberProperties.firstOrNull { prop ->
                if (isSetter) (prop as? KMutableProperty<*>)?.javaSetter == method else prop.javaGetter == method
            }
        }
    }

    private fun isIsPrefix(name: String): Boolean =
        name.startsWith("is") && name.length > 2 && name[2] !in 'a'..'z'

    private fun getterBase(name: String): String =
        if (isIsPrefix(name)) name else "get" + name.replaceFirstChar(Char::uppercaseChar)

    private fun setterBase(name: String): String =
        if (isIsPrefix(name)) "set" + name.removePrefix("is") else "set" + name.replaceFirstChar(Char::uppercaseChar)

    /**
     * Extracts Kotlin's `$<module>` mangling suffix from [methodName] after [base] (allowing an optional value-class
     * `-<hash>` mangling before `$<module>`); null when [methodName] is not Kotlin `$<module>`-mangled.
     */
    private fun mangledSuffix(base: String, methodName: String): String? {
        if (!methodName.startsWith(base)) return null
        val remainder = methodName.removePrefix(base)
        val dollar = if (remainder.startsWith('-')) remainder.indexOf('$') else 0
        return if (dollar in 0 until remainder.lastIndex && remainder[dollar] == '$') {
            remainder.substring(dollar)
        } else {
            null
        }
    }

    private fun isUnwalked(type: Class<*>): Boolean =
        WrittenShapes.UNWALKED_PACKAGES.any { type.name.startsWith(it) }
}
