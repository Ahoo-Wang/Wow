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

package me.ahoo.wow.manifest.tools.schema

import com.fasterxml.classmate.ResolvedType
import com.fasterxml.classmate.members.ResolvedField
import com.fasterxml.classmate.members.ResolvedMember
import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import com.github.victools.jsonschema.generator.SchemaGeneratorGeneralConfigPart
import com.github.victools.jsonschema.generator.SchemaKeyword
import com.github.victools.jsonschema.module.jackson.JsonUnwrappedDefinitionProvider
import me.ahoo.wow.manifest.tools.probe.WrittenModels
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass

/**
 * A class with `@JsonUnwrapped` members as Wow's JSON writes it: its own definition, and for each enabled unwrapped
 * member an `allOf` part, the member type's definition with the member's `prefix` and `suffix` on every name it
 * lists, its `properties` and its `required` alike, through the parts it holds of its own (an unwrapped member of an
 * unwrapped type, whose names Jackson reads with both prefixes). The Jackson module's provider, which this one is
 * asked ahead of, renames the properties only, so a prefixed member's type required names Jackson never writes (#7405).
 * The parts of fields follow the class file's order, then those of methods their property names, never the order
 * reflection lists methods in (#9841).
 *
 * The class's own definition is created past that provider ([general]'s, the providers up to it skipped), as the
 * provider creates it, so it is not asked for the class again.
 *
 * A reference unwrapped stops the generation ([ReferenceTypes]), and so does a value type ([ValueMember]: a value class,
 * generic or not, a class with a `@JsonValue` member): Jackson unwraps an object of properties alone, and writes a value
 * type whole under the property's name, where the definition would put its member's properties, or none (#7819).
 *
 * The part of a member in [leftOut] requires nothing: it may be null, and Jackson then writes no name of it (#10409).
 */
internal class UnwrappedMembers(
    private val general: SchemaGeneratorGeneralConfigPart,
    private val leftOut: Set<String>,
) : CustomDefinitionProviderV2 {
    /** The Jackson module's provider of unwrapped members, which the class's own definition is created past. */
    private val moduleProvider: CustomDefinitionProviderV2 by lazy {
        general.customDefinitionProviders.last { it is JsonUnwrappedDefinitionProvider }
    }

    /** Classes whose `@JacksonAnnotationsInside` bundles have already been verified acyclic in this generation. */
    private val checkedTypes: MutableSet<Class<*>> = ConcurrentHashMap.newKeySet()

    override fun provideCustomSchemaDefinition(type: ResolvedType?, context: SchemaGenerationContext): CustomDefinition? {
        // A void method's type is null.
        type ?: return null
        checkNoCyclicBundles(type.erasedType)
        val resolved = context.typeContext.resolveWithMembers(type)
        // Fields in the class file's order; methods by property name, then by name: the JVM lists a class's methods in
        // the order their names were first loaded, by any class, which would change the Manifest with what the build
        // loaded before (#9841).
        val methods = resolved.memberMethods.sortedWith(compareBy({ propertyOf(it) }, { it.name }))
        val unwrapped = (resolved.memberFields.asList() + methods).mapNotNull { member ->
            unwrappedOf(member)?.let { member to it }
        }
        if (unwrapped.isEmpty()) {
            return null
        }
        val definition = context.createStandardDefinition(type, moduleProvider)
        val parts = definition.withArray(context.getKeyword(SchemaKeyword.TAG_ALLOF))
        unwrapped.forEach { (member, annotation) ->
            // A reference unwrapped writes what it refers to in its place, which no reference's description is.
            check(!ReferenceTypes.isReference(member.type)) {
                ReferenceTypes.unwrappedStopOf(member.type, "${type.erasedType.name}#${propertyOf(member)}") {
                    context.typeContext.resolve(it)
                }
            }
            // A value type is written whole, under the property's name: Jackson unwraps an object of properties alone.
            valueTypeOf(member)?.let { value ->
                error(
                    "Jackson does not unwrap ${type.erasedType.name}#${propertyOf(member)}, a $value: it writes a value " +
                        "type, a value class or a class with a @JsonValue member, as its member's value under the " +
                        "property's own name, which the build would describe unwrapped: drop @JsonUnwrapped, or unwrap " +
                        "the class its member writes."
                )
            }
            val part = context.createStandardDefinition(member.type, null)
            if ("${type.erasedType.name}#${propertyOf(member)}" in leftOut) requireNothing(part, context)
            if (annotation.prefix.isNotEmpty() || annotation.suffix.isNotEmpty()) {
                rename(part, annotation.prefix, annotation.suffix, context)
            }
            parts.add(part)
        }
        return CustomDefinition(definition)
    }

    /** The name of the property [member] is: a field's own, a getter's without its `get` or `is`. */
    private fun propertyOf(member: ResolvedMember<*>): String {
        val name = member.name
        val prefix = listOf(
            "get",
            "is"
        ).firstOrNull { name.startsWith(it) && name.getOrNull(it.length)?.isUpperCase() == true }
        if (member is ResolvedField || prefix == null) return name
        return name.removePrefix(prefix).replaceFirstChar { it.lowercase() }
    }

    /**
     * The value type [member] holds as its author declares it, when it is one ([ValueMember]: a value class, a class
     * or an enumeration with a `@JsonValue` member): its Kotlin type where Kotlin declares the member, which keeps a
     * value class the JVM unboxes, else its JVM type. Null for any other.
     */
    private fun valueTypeOf(member: ResolvedMember<*>): String? {
        // A member of a type parameter is its argument, as the class is used.
        val kotlinType = KotlinMembers.propertyOf(member.rawMember)?.returnType?.takeIf { it.classifier is KClass<*> }
        val declared = (kotlinType?.classifier as? KClass<*>)?.java ?: member.type.erasedType
        ValueMember.of(declared) ?: return null
        return kotlinType?.toString() ?: declared.name
    }

    /**
     * The member's enabled `@JsonUnwrapped`, declared on it or inside an `@JacksonAnnotationsInside` bundle; null for
     * none. Walked with a visited set instead of victools' `AnnotationHelper.resolveAnnotation`, which loops forever on
     * a cyclic meta-annotation bundle (#7862).
     */
    private fun unwrappedOf(member: ResolvedMember<*>): JsonUnwrapped? {
        member.annotations.get(JsonUnwrapped::class.java)?.let { return it.takeIf { unwrapped -> unwrapped.enabled } }
        val seen = HashSet<Class<out Annotation>>()
        val queue = ArrayDeque<Annotation>()
        member.annotations.forEach(queue::add)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current is JsonUnwrapped) {
                return current.takeIf { it.enabled }
            }
            val annType = current.annotationClass.java
            if (annType.isAnnotationPresent(JacksonAnnotationsInside::class.java) && seen.add(annType)) {
                annType.annotations.forEach(queue::add)
            }
        }
        return null
    }

    /**
     * Refuses any cyclic `@JacksonAnnotationsInside` bundle on [type], its supertypes, fields, methods, constructors,
     * or parameters before victools' `JacksonSchemaModule` calls `AnnotationHelper.resolveAnnotation` and hangs (#7862).
     */
    private fun checkNoCyclicBundles(type: Class<*>) {
        if (skipBundleCheck(type) || !checkedTypes.add(type)) {
            return
        }
        checkAnnotations(type.annotations, type.name)
        type.declaredFields.forEach { checkAnnotations(it.annotations, "${type.name}#${it.name}") }
        type.declaredMethods.forEach { method ->
            checkAnnotations(method.annotations, "${type.name}#${method.name}")
            method.parameterAnnotations.forEachIndexed { index, annotations ->
                checkAnnotations(annotations, "${type.name}#${method.name}(param $index)")
            }
        }
        type.declaredConstructors.forEach { ctor ->
            checkAnnotations(ctor.annotations, "${type.name}.<init>")
            ctor.parameterAnnotations.forEachIndexed { index, annotations ->
                checkAnnotations(annotations, "${type.name}.<init>(param $index)")
            }
        }
        type.superclass?.let(::checkNoCyclicBundles)
        type.interfaces.forEach(::checkNoCyclicBundles)
    }

    private fun checkAnnotations(annotations: Array<Annotation>, site: String) {
        if (annotations.isEmpty()) return
        val acyclic = HashSet<Class<out Annotation>>()
        val path = LinkedHashSet<Class<out Annotation>>()
        annotations.forEach { annotation ->
            findCycle(annotation.annotationClass.java, path, acyclic)?.let { cycle ->
                error(
                    "Cyclic @JacksonAnnotationsInside annotation bundle on $site: $cycle. " +
                        "Schema generation cannot walk a meta-annotation bundle that references itself; " +
                        "break the cycle between the bundle annotations.",
                )
            }
        }
    }

    private fun findCycle(
        annType: Class<out Annotation>,
        path: LinkedHashSet<Class<out Annotation>>,
        acyclic: MutableSet<Class<out Annotation>>,
    ): String? {
        if (annType in acyclic || !annType.isAnnotationPresent(JacksonAnnotationsInside::class.java)) {
            return null
        }
        if (!path.add(annType)) {
            val chain = path.dropWhile { it != annType } + annType
            return chain.joinToString(" -> ") { "@${it.simpleName}" }
        }
        annType.annotations.forEach { nested ->
            findCycle(nested.annotationClass.java, path, acyclic)?.let { return it }
        }
        path.remove(annType)
        acyclic.add(annType)
        return null
    }

    private fun skipBundleCheck(type: Class<*>): Boolean =
        type.isPrimitive || type.isArray || PLATFORM_PREFIXES.any(type.name::startsWith)

    companion object {
        private val PLATFORM_PREFIXES = listOf("java.", "javax.", "kotlin.", "jdk.")

        /**
         * The unwrapped members that may be null of the classes that routes' [responses] alone hold, each as
         * `<class>#<property>`. A class one of [others] holds too, a request or a payload, keeps what it is read by.
         */
        fun leftOutOf(responses: List<Class<*>>, others: List<Class<*>>, models: WrittenModels): Set<String> {
            val read = others.flatMap { models.of(it).objects }.mapTo(HashSet()) { it.type.rawClass }
            return responses.flatMap { models.of(it).objects }.filter { it.type.rawClass !in read }
                .flatMapTo(HashSet()) { owner ->
                    owner.properties.filter { it.written && it.unwrapped?.takesNull == true }
                        .map { "${owner.type.rawClass.name}#${it.internalName}" }
                }
        }
    }

    /** Drops what [schema], and each inlined `allOf` part of it, requires. */
    private fun requireNothing(schema: ObjectNode, context: SchemaGenerationContext) {
        schema.remove(context.getKeyword(SchemaKeyword.TAG_REQUIRED))
        (schema.get(context.getKeyword(SchemaKeyword.TAG_ALLOF)) as? ArrayNode)
            ?.filterIsInstance<ObjectNode>().orEmpty().forEach { requireNothing(it, context) }
    }

    /**
     * Each name [schema] lists, and each inlined `allOf` part of it lists, with [prefix] and [suffix]: as written. The
     * names a property is read from beside its own (`@JsonAlias`) stay as they are, which is how Jackson reads those of a
     * prefixed member. The names of an object are all taken before any is set again, since a new one may be another
     * one's old name (`a` and `xa` under the prefix `x`).
     */
    private fun rename(schema: JsonNode, prefix: String, suffix: String, context: SchemaGenerationContext) {
        listOf(context.getKeyword(SchemaKeyword.TAG_PROPERTIES), StoredNames.JSON_ALIAS).forEach { keyword ->
            val named = schema.get(keyword) as? ObjectNode ?: return@forEach
            val entries = named.properties().map { (name, value) -> name to value }
            named.removeAll()
            entries.forEach { (name, value) -> named.set(prefix + name + suffix, value) }
        }
        listOf(context.getKeyword(SchemaKeyword.TAG_REQUIRED), StoredNames.GIVEN_UP).forEach { keyword ->
            val listed = schema.get(keyword) as? ArrayNode ?: return@forEach
            val names: List<String> = listed.values().map { prefix + it.stringValue() + suffix }
            listed.removeAll()
            names.forEach { name -> listed.add(name) }
        }
        (schema.get(context.getKeyword(SchemaKeyword.TAG_ALLOF)) as? ArrayNode)?.forEach { part ->
            rename(part, prefix, suffix, context)
        }
    }
}
