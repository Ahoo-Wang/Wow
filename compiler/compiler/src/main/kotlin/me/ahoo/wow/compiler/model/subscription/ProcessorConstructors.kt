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

package me.ahoo.wow.compiler.model.subscription

import com.google.devtools.ksp.getConstructors
import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.isPublic
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.Origin
import me.ahoo.wow.compiler.model.symbol.renderInFull

/** The constructor the generated subscriptions build a processor with. */
internal object ProcessorConstructors {
    /**
     * The constructor the generated subscriptions build [processor] with, as its source determines it (#9848): its
     * Kotlin primary constructor; else its only public constructor; else its only non-private one; else its only one.
     * Null when it has none, or when its source determines none ([problem]). Every parameter of it is a
     * dependency the host gives, one with a default value included: a default serves only code that constructs the
     * processor itself, such as a test.
     */
    fun of(processor: KSClassDeclaration): KSFunctionDeclaration? {
        processor.primaryConstructor?.let { return it }
        val constructors = processor.getConstructors().toList()
        return constructors.singleOrNull { it.isPublic() }
            ?: constructors.filterNot { it.isPrivate() }.singleOrNull()
            ?: constructors.singleOrNull()
    }

    /**
     * That [processor]'s source determines no constructor ([of]): it has several, none of them a Kotlin
     * primary constructor, and more than one public, or no public and more than one non-private. On `main` the first
     * declared was called.
     */
    fun problem(processor: KSClassDeclaration, className: String): String? {
        val constructors = processor.getConstructors().toList()
        if (constructors.isEmpty() || of(processor) != null) return null
        val listed = constructors.joinToString { constructor ->
            constructor.parameters.joinToString(prefix = "$className(", postfix = ")") {
                it.type.resolve().renderInFull()
            }
        }
        val others = if (processor.origin == Origin.JAVA) "private or package-private" else "private or internal"
        return "processor $className has the constructors $listed, and its source does not say which the generated " +
            "subscriptions call: leave one public, the others $others"
    }
}
