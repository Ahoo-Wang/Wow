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
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedMethod
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.moduleName
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KProperty
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Warns during Manifest generation when a Kotlin `internal` property (or `internal set` on a payload not already
 * refused by [UnwrittenReads]) of a payload class or any nested/wrapped object it reaches is written or read by
 * Jackson under its `$<module>`-mangled JVM accessor name (#10571).
 *
 * Unlike source-level guessing, this inspects the compiled [WrittenModel] that Jackson actually builds (following
 * `@JvmInline value class`, `@JsonValue`, converter wrappers, and `@JsonAnyGetter`/`@JsonAnySetter` values via
 * [ReachedObjects] and [WrappedValues]), and verifies the mangling suffix against the declaring class's actual Kotlin
 * `@Metadata` module name. Author-written `$` names (such as a public `` `Shape$Pin` `` property, a polymorphic
 * `WRAPPER_OBJECT` type id, an explicit `@get:JsonProperty("Shape$Pin")`, `@get:JvmName("getShape$Pin")`, or a Java
 * member containing `$`) and `@JsonUnwrapped` holder properties never trigger a warning.
 */
internal object InternalSerializedProperties {
    private val MODULE_INVALID = Regex("[^\\p{L}\\p{Digit}]")

    /** A Kotlin `internal` property [property] of [type] serialized/deserialized under module-mangled wire names. */
    data class Found(
        val type: Class<*>,
        val property: String,
        val getterWireName: String?,
        val setterWireName: String?,
        val mutable: Boolean,
    ) {
        val where: String get() = "${type.name}#$property"

        fun formatWarning(): String = when {
            getterWireName != null && setterWireName != null -> {
                val names = if (getterWireName == setterWireName) {
                    "is serialized and deserialized by Jackson under the module-mangled JSON name '$getterWireName'"
                } else {
                    "is serialized as '$getterWireName' and deserialized as '$setterWireName' by Jackson " +
                        "(module-mangled JSON names)"
                }
                "$where $names (breaking deserialization if the Gradle module is renamed): make it public (with " +
                    "`private set` if needed), bind a stable wire name with `@get:JsonProperty(\"$property\") " +
                    "@set:JsonProperty(\"$property\")`, or (outside persisted state `var`s) mark it " +
                    "`@get:JsonIgnore @set:JsonIgnore` if not persisted."
            }
            getterWireName != null -> {
                val kind = if (mutable) "internal var" else "internal val"
                val ignore = if (mutable) {
                    "(outside persisted state `var`s) mark it `@get:JsonIgnore`"
                } else {
                    "mark it `@get:JsonIgnore`"
                }
                "$where ($kind) is serialized by Jackson under the module-mangled JSON name '$getterWireName' " +
                    "(breaking deserialization if the Gradle module is renamed): make it public, bind a stable wire " +
                    "name with `@get:JsonProperty(\"$property\")`, or $ignore if not persisted."
            }
            else ->
                "$where has an internal setter deserialized by Jackson under the module-mangled JSON name " +
                    "'$setterWireName' (leaking the Gradle module name into the schema and deserializer): use `private " +
                    "set`, bind a stable wire name with `@set:JsonProperty(\"$property\")`, or mark the setter " +
                    "`@set:JsonIgnore`."
        }
    }

    /** Emits one warning per affected `(type, property)` reachable from [roots] via [warn]. */
    fun warn(roots: Collection<Class<*>>, models: WrittenModels, warn: (String) -> Unit) {
        found(roots, models).forEach { warn(it.formatWarning()) }
    }

    /** Every Kotlin `internal` `$<module>`-mangled property reachable from [roots] in [models]. */
    fun found(roots: Collection<Class<*>>, models: WrittenModels = WrittenModels()): List<Found> =
        Scanner(models).scan(roots)

    private class Scanner(private val models: WrittenModels) {
        private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val seenModels = HashSet<JavaType>()
        private val moduleSuffixes = HashMap<Class<*>, String?>()
        private val hits = LinkedHashMap<String, Found>()

        fun scan(roots: Collection<Class<*>>): List<Found> {
            val queue = ArrayDeque<WrittenModel>()
            roots.distinct().forEach { root ->
                val model = models.of(root, StateJson.mapper, StateJson.mapper)
                seenModels.add(model.root.type)
                queue += model
            }
            while (queue.isNotEmpty()) {
                val model = queue.removeFirst()
                for (owner in ReachedObjects.writtenIn(model)) {
                    inspectObject(owner)
                    val setter = owner.anySetterValue ?: continue
                    if (setter.type == owner.anyGetterValue?.type) continue
                    if (WrappedValues.entryOf(model, setter) != null && seenModels.add(setter.type)) {
                        queue += models.of(setter.type, StateJson.mapper, StateJson.mapper)
                    }
                }
            }
            return hits.values.toList()
        }

        private fun inspectObject(owner: Node.Object) {
            if (!seenObjects.add(owner)) return
            if (!isUnwalked(owner.type.rawClass)) {
                owner.properties.forEach(::inspectProperty)
            }
        }

        private fun inspectProperty(property: Node.Property) {
            // An unwrapped holder's own name is never written to JSON; the inner object's properties are walked.
            if (property.unwrapped != null || '$' !in property.name || hasExplicitName(property)) return
            val getterHit = if (property.written) mangledAccessorOf(property, isSetter = false) else null
            val setterHit =
                if (property.read == Node.Read.SETTER) mangledAccessorOf(property, isSetter = true) else null
            val representative = getterHit ?: setterHit ?: return
            val key = "${representative.first.name}#${representative.second.name}"
            val found = Found(
                type = representative.first,
                property = representative.second.name,
                getterWireName = property.name.takeIf { getterHit != null },
                setterWireName = property.name.takeIf { setterHit != null },
                mutable = representative.second is KMutableProperty<*>,
            )
            hits.merge(key, found) { prev, next ->
                prev.copy(
                    getterWireName = prev.getterWireName ?: next.getterWireName,
                    setterWireName = prev.setterWireName ?: next.setterWireName,
                )
            }
        }

        private fun mangledAccessorOf(property: Node.Property, isSetter: Boolean): Pair<Class<*>, KProperty<*>>? {
            val arity = if (isSetter) 1 else 0
            val annotated = property.members.filterIsInstance<AnnotatedMethod>()
                .firstOrNull { it.parameterCount == arity }
                ?: return null
            val method = annotated.annotated
            val moduleSuffix = moduleSuffixOf(method.declaringClass) ?: return null
            val kprop = kotlinPropertyOf(method, isSetter) ?: return null
            val visible = if (isSetter) (kprop as KMutableProperty<*>).setter.visibility else kprop.visibility
            if (visible != KVisibility.INTERNAL) return null
            val base = if (isSetter) setterBase(kprop.name) else getterBase(kprop.name)
            if (!isModuleMangled(base, method.name, moduleSuffix)) return null
            return method.declaringClass to kprop
        }

        private fun moduleSuffixOf(declaring: Class<*>): String? = moduleSuffixes.computeIfAbsent(declaring) { cls ->
            val metadata = cls.getAnnotation(Metadata::class.java) ?: return@computeIfAbsent null
            val kmClass = (attempt { KotlinClassMetadata.readStrict(metadata) } as? KotlinClassMetadata.Class)?.kmClass
                ?: return@computeIfAbsent null
            "$" + MODULE_INVALID.replace(kmClass.moduleName ?: "main", "_")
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

    private fun kotlinPropertyOf(method: Method, isSetter: Boolean): KProperty<*>? = attempt {
        method.declaringClass.kotlin.memberProperties.firstOrNull { prop ->
            if (isSetter) (prop as? KMutableProperty<*>)?.javaSetter == method else prop.javaGetter == method
        }
    }

    private fun isIsPrefix(name: String): Boolean =
        name.startsWith("is") && name.length > 2 && name[2] !in 'a'..'z'

    /** Matches Kotlin's `JvmAbi` accessor capitalization: only ASCII `'a'..'z'` is uppercased. */
    private fun capitalizeAscii(name: String): String =
        if (name[0] in 'a'..'z') name[0].uppercaseChar() + name.substring(1) else name

    private fun getterBase(name: String): String =
        if (isIsPrefix(name)) name else "get" + capitalizeAscii(name)

    private fun setterBase(name: String): String =
        if (isIsPrefix(name)) "set" + name.removePrefix("is") else "set" + capitalizeAscii(name)

    /**
     * Whether [methodName] is Kotlin's `$<module>`-mangled accessor for [base] under [moduleSuffix] (allowing an
     * optional value-class `-<hash>` suffix before [moduleSuffix]).
     */
    private fun isModuleMangled(base: String, methodName: String, moduleSuffix: String): Boolean {
        if (!methodName.startsWith(base)) return false
        val remainder = methodName.removePrefix(base)
        return remainder == moduleSuffix || (remainder.startsWith('-') && remainder.endsWith(moduleSuffix))
    }

    private fun isUnwalked(type: Class<*>): Boolean =
        WrittenShapes.UNWALKED_PACKAGES.any { type.name.startsWith(it) }
}
