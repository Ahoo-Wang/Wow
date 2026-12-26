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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import me.ahoo.wow.manifest.tools.generate.SchemaType
import me.ahoo.wow.manifest.tools.generate.SchemaTypes
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.ReachedObjects

/**
 * Identifies an unwrapped [property] on an instantiated [owner] ([SchemaType], carrying both bound type arguments and
 * their nullability markers) whose value may be null on response-only classes and therefore must not mark its inlined
 * properties required (#10409, #10549).
 */
internal data class LeftOutMember(
    val owner: SchemaType,
    val property: String,
)

/**
 * Unwrapped members that may be null on response-only classes. Matches by exact instantiated [SchemaType] when [owner]
 * was walked, falling back to raw-class matching (directly nullable members on classes never read by another payload)
 * when Jackson's walked [tools.jackson.databind.JavaType] and [SchemaTypes] disagree (#10409, #10549).
 */
internal class LeftOutMembers(
    private val exact: Set<LeftOutMember> = emptySet(),
    private val seen: Set<SchemaType> = emptySet(),
    private val byRaw: Set<String> = emptySet(),
) {
    /** Whether [property] on [owner] must not require its inlined properties. */
    fun contains(owner: SchemaType, property: String): Boolean =
        if (owner in seen) LeftOutMember(owner, property) in exact else "${owner.raw.name}#$property" in byRaw

    companion object {
        val EMPTY = LeftOutMembers()
    }
}

/**
 * Helpers for `@JsonUnwrapped` response members and cyclic `@JacksonAnnotationsInside` annotation bundles (#7862,
 * #10409, #10549).
 */
internal object UnwrappedMembers {
    private val PLATFORM_PREFIXES = listOf("java.", "javax.", "kotlin.", "jdk.")

    /**
     * The unwrapped members that may be null (directly or via a nullable type argument) of the class instantiations
     * that routes' [responses] alone hold. An instantiation one of [others] holds too, a request or a payload, keeps
     * what it is read by.
     */
    fun leftOutOf(responses: List<Class<*>>, others: List<Class<*>>, models: WrittenModels): LeftOutMembers {
        val readObjects = others.flatMap { ReachedObjects.writtenIn(models.of(it)) }
        val readTypes = readObjects.mapTo(HashSet()) { SchemaTypes.fromJavaType(it.type, it.kotlinType) }
        val readRaw = readObjects.mapTo(HashSet()) { it.type.rawClass }
        val seen = HashSet<SchemaType>(readTypes)
        val exact = HashSet<LeftOutMember>()
        val byRaw = HashSet<String>()
        responses.flatMap { ReachedObjects.writtenIn(models.of(it)) }.forEach { owner ->
            val schemaType = SchemaTypes.fromJavaType(owner.type, owner.kotlinType)
            seen += schemaType
            if (schemaType !in readTypes) {
                owner.properties.filter { it.written && it.unwrapped?.mayHoldNull == true }
                    .forEach { exact += LeftOutMember(schemaType, it.internalName) }
            }
            if (owner.type.rawClass !in readRaw) {
                owner.properties.filter { it.written && it.unwrapped?.takesNull == true }
                    .forEach { byRaw += "${owner.type.rawClass.name}#${it.internalName}" }
            }
        }
        return LeftOutMembers(exact, seen, byRaw)
    }

    /**
     * Refuses any cyclic `@JacksonAnnotationsInside` bundle on [type], its supertypes, fields, methods, constructors,
     * or parameters (#7862). [checked] avoids walking the same class twice in one run.
     */
    fun checkNoCyclicBundles(type: Class<*>, checked: MutableSet<Class<*>>) {
        if (skipBundleCheck(type) || !checked.add(type)) return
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
        type.superclass?.let { checkNoCyclicBundles(it, checked) }
        type.interfaces.forEach { checkNoCyclicBundles(it, checked) }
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
}
