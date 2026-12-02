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

import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin
import me.ahoo.wow.compiler.model.subscription.SubscriptionResolver.KIND_ANNOTATIONS
import me.ahoo.wow.compiler.model.subscription.SubscriptionResolver.REMOVED_KIND_ANNOTATIONS
import me.ahoo.wow.compiler.model.symbol.isOf

/**
 * A class of processor handlers with none of the processor kinds: a base of processors, read through the processors
 * extending it, or else a processor that lacks its kind, refused in words that say what to do.
 */
internal object ProcessorBases {
    /**
     * Whether [declaration] is a base class of processors rather than one: an interface or an abstract class with
     * none of the processor kinds. Its handlers are read through the processors extending it.
     */
    fun isProcessorBase(declaration: KSClassDeclaration): Boolean =
        (declaration.classKind == ClassKind.INTERFACE || Modifier.ABSTRACT in declaration.modifiers) &&
            isKindless(declaration)

    /** The refusal of [processor], named [className], a class of handlers that is no base and has no kind. */
    fun kindlessProblem(processor: KSClassDeclaration, className: String): String = if (isOpenBase(processor)) {
        // The plain refusal would have the author annotate a base: a processor beside its subclasses (#7520).
        "processor $className is none of @Projection, @Reactor, @Saga and is neither final nor abstract, so it " +
            "is read as a processor: only an abstract class or an interface is a base, read through the " +
            "processors extending it. Make $className abstract if it is a base of processors, or annotate it " +
            "with its kind if it is one itself; annotated, a base whose subclasses are processors is one more " +
            "processor, and each event its handlers take is handled by it as well as by each processor " +
            "extending it"
    } else {
        "processor $className is none of @Projection, @Reactor, @Saga: its class says which kind its handlers are"
    }

    /**
     * Whether [declaration] would be a processor base if it were abstract: a class others may extend, Kotlin's `open`
     * or Java's not `final`, with none of the processor kinds. Not being a base, it is read as a processor. A Java
     * enum with a constant body is not final either, but no enum can be made abstract.
     */
    private fun isOpenBase(declaration: KSClassDeclaration): Boolean =
        declaration.classKind == ClassKind.CLASS &&
            (
                Modifier.OPEN in declaration.modifiers ||
                    (declaration.origin == Origin.JAVA && Modifier.FINAL !in declaration.modifiers)
                ) &&
            isKindless(declaration)

    /** Whether [declaration] has none of the processor kinds, 9.x's included. */
    private fun isKindless(declaration: KSClassDeclaration): Boolean =
        (KIND_ANNOTATIONS + REMOVED_KIND_ANNOTATIONS).none { kind -> declaration.annotations.any { it.isOf(kind) } }
}
