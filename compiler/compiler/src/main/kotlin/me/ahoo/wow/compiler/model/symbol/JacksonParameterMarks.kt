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

import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Origin

/** Kotlin 2.4 compiles a no-target annotation on a `val`/`var` primary constructor parameter onto the field too. */
internal val KOTLIN_2_4 = KotlinVersion(2, 4)

/**
 * The backing-field annotation site of this property: itself, or [FieldMarks] when [parameter] is its primary
 * constructor `val`/`var` in Kotlin source compiled below 2.4 (where no-target marks stay on the parameter alone).
 */
internal fun KSPropertyDeclaration.fieldSite(
    parameter: KSValueParameter?,
    languageVersion: KotlinVersion,
): KSAnnotated {
    val propertyParam = parameter?.takeIf { it.isVal || it.isVar }
    return if (origin == Origin.KOTLIN && languageVersion < KOTLIN_2_4 && propertyParam != null) {
        FieldMarks(this, propertyParam)
    } else {
        this
    }
}

/**
 * The marks of a primary constructor parameter that the compiler compiles onto the property's field ([onField]), which
 * Jackson reads with the field, or the others, which reach the property only where Jackson links the parameter: those
 * with no use-site target on a Kotlin `val` or `var` parameter in Kotlin 2.4+ (below 2.4 they stay on the parameter
 * alone; in a compiled Kotlin library they are on the field only if KSP already sees them on [property]).
 */
internal class ParameterMarks(
    val parameter: KSValueParameter,
    private val onField: Boolean,
    private val languageVersion: KotlinVersion,
    private val property: KSPropertyDeclaration,
) : KSAnnotated by parameter {
    override val annotations: Sequence<KSAnnotation>
        get() = parameter.annotations.filter { parameter.compilesOntoField(it, languageVersion, property) == onField }
}

/**
 * The marks of a property's backing field, omitting no-target constructor-parameter annotations that Kotlin below 2.4
 * compiles onto [parameter] alone.
 */
internal class FieldMarks(
    private val property: KSPropertyDeclaration,
    private val parameter: KSValueParameter,
) : KSAnnotated by property {
    override val annotations: Sequence<KSAnnotation>
        get() {
            val onParam = parameter.annotations.filter { it.useSiteTarget == null }
                .mapNotNull { it.annotationClass().qualifiedName?.asString() }
                .toSet()
            return property.annotations.filterNot {
                it.useSiteTarget == null && it.annotationClass().qualifiedName?.asString() in onParam
            }
        }
}

private fun KSValueParameter.compilesOntoField(
    annotation: KSAnnotation,
    languageVersion: KotlinVersion,
    property: KSPropertyDeclaration,
): Boolean = when (origin) {
    Origin.KOTLIN -> languageVersion >= KOTLIN_2_4 && (isVal || isVar) && annotation.useSiteTarget == null
    Origin.KOTLIN_LIB -> {
        val name = annotation.annotationClass().qualifiedName?.asString()
        name != null && property.annotations.any { it.isOf(name) }
    }
    else -> false
}
