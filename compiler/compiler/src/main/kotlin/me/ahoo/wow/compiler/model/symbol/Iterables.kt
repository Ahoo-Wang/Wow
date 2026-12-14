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

import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSType

/**
 * The element type yielded by this `Iterable` type of [declaration]: the return type of its zero-arg `iterator()`'s
 * zero-arg `next()`, substituted for this type. Reading `next()` handles both standard `Iterator<T>` and covariant
 * overrides returning a concrete or multi-parameter `Iterator` subtype (#9357). Null when `iterator()` returns a
 * type without a `next()` function (such as `Nothing`).
 */
internal fun KSType.iteratedElement(declaration: KSClassDeclaration): KSType? {
    val iterator = declaration.getAllFunctions()
        .first { it.simpleName.asString() == "iterator" && it.parameters.isEmpty() }
    val iteratorType = iterator.asMemberOf(makeNotNullable()).returnType!!.expandAliases()
    val iteratorClass = iteratorType.declaration as? KSClassDeclaration ?: return null
    val next = iteratorClass.getAllFunctions()
        .firstOrNull { it.simpleName.asString() == "next" && it.parameters.isEmpty() }
        ?: return null
    return next.asMemberOf(iteratorType.makeNotNullable()).returnType
}
