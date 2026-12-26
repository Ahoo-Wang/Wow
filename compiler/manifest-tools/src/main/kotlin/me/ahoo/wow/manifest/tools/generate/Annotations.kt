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

package me.ahoo.wow.manifest.tools.generate

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import jakarta.validation.Constraint
import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.model.OverriddenMembers
import java.lang.annotation.Inherited
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.AnnotatedParameterizedType
import java.lang.reflect.Member
import java.lang.reflect.Method

/** Finds an annotation where it stands, or among those an annotation that bundles others carries, at any depth. */
internal object Annotations {
    /** What marks an annotation of Jackson's that bundles others. */
    val JACKSON: Class<out Annotation> = JacksonAnnotationsInside::class.java

    /** What marks a constraint of Jakarta Bean Validation, which may be composed of others. */
    val JAKARTA: Class<out Annotation> = Constraint::class.java

    /** The [annotation] on [element] or in a bundle on it, one marked by [bundle]; null for none. */
    fun <A : Annotation> of(element: AnnotatedElement, annotation: Class<A>, bundle: Class<out Annotation>): A? =
        among(element.annotations.asList(), annotation, bundle)

    /** The [annotation] in [annotations] or in a bundle of them, one marked by [bundle]; null for none. */
    fun <A : Annotation> among(
        annotations: List<Annotation>,
        annotation: Class<A>,
        bundle: Class<out Annotation>,
    ): A? {
        var level = annotations
        val seen = HashSet<Class<out Annotation>>()
        while (level.isNotEmpty()) {
            level.firstOrNull(annotation::isInstance)?.let { return annotation.cast(it) }
            level = level.map { it.annotationClass.java }.filter { it.isAnnotationPresent(bundle) && seen.add(it) }
                .flatMap { it.annotations.asList() }
        }
        return null
    }
}

/**
 * The annotations of the property [member] is, as its schema reads them: its field's or its getter's own, then those of
 * the field's JavaBean getter.
 */
internal class MemberAnnotations(private val member: DescribedMember) {
    private val sites: List<Member> = listOfNotNull(member.member, member.beanGetter)

    /**
     * Jackson's [annotation] of the property: the member's own annotations (and those of overridden getters when the
     * member is a JVM bridge, which classmate skips in favour of the interface method it forwards to); null for none.
     */
    fun <A : Annotation> jackson(annotation: Class<A>): A? = sites.firstNotNullOfOrNull { site ->
        Annotations.of(site as AnnotatedElement, annotation, Annotations.JACKSON)
            ?: if (isBridgeOrSynthetic(site)) {
                overridden(site).firstNotNullOfOrNull { parent ->
                    Annotations.of(parent, annotation, Annotations.JACKSON)
                }
            } else {
                null
            }
    }

    /**
     * Jakarta's [annotation] of the property: direct annotations on the member or overridden getters precede composed
     * `@Constraint` bundles (unpacked on the member itself, on overridden getters of a JVM bridge, or from `@Inherited`
     * supertype annotations), matching victools' `JakartaValidationModule`; null for none.
     */
    fun <A : Annotation> jakarta(annotation: Class<A>): A? = sites.firstNotNullOfOrNull { site ->
        val own = (site as AnnotatedElement).annotations.asList()
        val bridge = isBridgeOrSynthetic(site)
        val inherited = overridden(site).flatMap { parent ->
            if (bridge) {
                parent.annotations.asList()
            } else {
                parent.annotations.filter {
                    annotation.isInstance(it) || it.annotationClass.java.isAnnotationPresent(Inherited::class.java)
                }
            }
        }
        Annotations.among(own + inherited, annotation, Annotations.JAKARTA)
    }

    /** Jakarta's [annotation] of the argument [index] of the property's type (`List<@Size(max = 8) String>`). */
    fun <A : Annotation> jakartaArgument(annotation: Class<A>, index: Int): A? = sites.firstNotNullOfOrNull { site ->
        val type = member.field.takeIf { it == site }?.annotatedType ?: (site as? Method)?.annotatedReturnType
        val argument = (type as? AnnotatedParameterizedType)?.annotatedActualTypeArguments?.getOrNull(index)
        argument?.let { Annotations.of(it, annotation, Annotations.JAKARTA) }
    }

    private fun isBridgeOrSynthetic(site: Member): Boolean = site is Method && (site.isBridge || site.isSynthetic)

    private fun overridden(site: Member): List<Method> {
        if (site !is Method) return emptyList()
        return OverriddenMembers.supertypes(member.described).filter { it != site.declaringClass }
            .mapNotNull { OverriddenMembers.getterAmong(it.declaredMethods.asList(), site.name) }
    }
}
