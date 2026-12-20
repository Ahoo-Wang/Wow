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

import com.fasterxml.classmate.AnnotationConfiguration
import com.fasterxml.classmate.AnnotationInclusion
import com.fasterxml.classmate.ResolvedType
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.github.victools.jsonschema.generator.SchemaGeneratorConfig
import com.github.victools.jsonschema.generator.TypeContext
import java.util.function.Predicate

/**
 * The generator's type context (as `TypeContextFactory.createDefaultTypeContext` makes it), which finds the type id
 * (`@JsonTypeInfo`) of a class where Jackson finds it ([PolymorphicTypes.idOwnerOf]): on the class or on any of its
 * supertypes, the superinterfaces of an interface among them. The generator's own looks at a class's superclasses and
 * the interfaces each of them declares, no further, so a subclass of a sealed interface nested in a sealed interface
 * of a type id was described without the discriminator Jackson writes with it (#7299).
 */
internal class TypeIdContext(config: SchemaGeneratorConfig) : TypeContext(
    AnnotationConfiguration.StdConfiguration(AnnotationInclusion.INCLUDE_AND_INHERIT_IF_INHERITED),
    config
) {
    override fun getTypeWithAnnotation(
        targetType: ResolvedType,
        annotationType: Class<out Annotation>,
        considerOtherAnnotation: Predicate<Annotation>
    ): ResolvedType? {
        val typeIdAsked = annotationType == JsonTypeInfo::class.java
        val owner = if (typeIdAsked) PolymorphicTypes.idOwnerOf(targetType.erasedType) else null
        return owner?.let { targetType.findSupertype(it) }
            ?: super.getTypeWithAnnotation(targetType, annotationType, considerOtherAnnotation)
    }
}
