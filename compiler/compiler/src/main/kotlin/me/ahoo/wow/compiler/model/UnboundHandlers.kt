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

package me.ahoo.wow.compiler.model

import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.isOpen
import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.FileLocation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.Modifier
import me.ahoo.wow.api.annotation.AfterCommand
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.OnCommand
import me.ahoo.wow.api.annotation.OnCommitted
import me.ahoo.wow.api.annotation.OnEvent
import me.ahoo.wow.api.annotation.OnRejected
import me.ahoo.wow.api.annotation.OnSchedule
import me.ahoo.wow.api.annotation.OnSourcing
import me.ahoo.wow.api.annotation.WowGenerated
import me.ahoo.wow.compiler.model.aggregate.RootStateResolver
import me.ahoo.wow.compiler.model.subscription.ProcessorBases
import me.ahoo.wow.compiler.model.symbol.ModelNames
import me.ahoo.wow.compiler.model.symbol.isOf
import me.ahoo.wow.compiler.model.symbol.suppresses
import kotlin.reflect.KClass

/**
 * The module's handler declarations no model binds (#7315): each function KSP finds with one of Wow's handler
 * annotations ([collect], local functions included) that is no function of a class the processor read as a model of
 * that annotation's kind: an aggregate root or its state for `@OnCommand`, `@AfterCommand` and `@OnSourcing`
 * ([bindAggregate]), a processor for `@OnEvent`, `@OnSchedule`, `@OnRejected` and `@OnCommitted` ([bindProcessor]).
 * Each is a compile error that names it and the class it belongs in ([report]): a function at the top level of a file,
 * a local or an extension one, one of a class that is no model, of an object, or of a model of the other kind.
 *
 * A function a class of another module may extend and bind, which this module's compilation cannot see, is not
 * reported: an aggregate's handler of an open, abstract or sealed class or of an interface, Java's non-final classes
 * included, which a root or a state may extend; a processor's handler of a processor base
 * ([ProcessorBases.isProcessorBase]), the one answer the processor's reading of bases gives. Any other class of
 * processor handlers is read as a processor of its own and binds them, an open one or an enum included.
 */
internal class UnboundHandlers {
    /** A handler found: the function and its annotation, with the class it belongs in. */
    private class Found(val function: KSFunctionDeclaration, val annotation: String, val owner: String)

    /** An unannotated `onCommand` function declared on a concrete class without `@AggregateRoot` (#8441). */
    private class Unannotated(val owner: KSClassDeclaration, val ownerName: String)

    private val found = LinkedHashMap<String, Found>()
    private val unannotated = LinkedHashMap<String, Unannotated>()
    private val bound = HashSet<String>()

    /**
     * Collects this round's functions that carry a handler annotation, but those a subclass may bind, and unannotated
     * `onCommand` functions declared on concrete classes without `@AggregateRoot` (#8441). Called every round, a round
     * that waits for its context's name included: a round gives a function once, and the annotations a waiting round
     * defers do not include those read through their root (`@OnCommand`, `@AfterCommand`, `@OnSourcing`).
     */
    fun collect(resolver: Resolver) {
        (AGGREGATE + PROCESSOR).forEach { (annotation, owner) ->
            resolver.getSymbolsWithAnnotation(annotation.java.name, inDepth = true)
                .filterIsInstance<KSFunctionDeclaration>()
                .filterNot { function ->
                    (function.parentDeclaration as? KSClassDeclaration)?.let { isExtended(it, annotation) } == true
                }
                .forEach { found.putIfAbsent(keyOf(it, annotation), Found(it, annotation.simpleName!!, owner)) }
        }
        resolver.getNewFiles().forEach { file ->
            file.declarations.filterIsInstance<KSClassDeclaration>().forEach(::collectOnCommands)
        }
    }

    private fun collectOnCommands(type: KSClassDeclaration) {
        if (isUnannotatedCandidate(type) && !type.suppresses(UNBOUND_ON_COMMAND, mutableListOf())) {
            // Read name and location in the round that created the symbol: KSP2 invalidates its session after new files land.
            val ownerName = nameOf(type)
            type.location
            type.getDeclaredFunctions()
                .filter { isUnannotatedOnCommand(it) && !it.suppresses(UNBOUND_ON_COMMAND, mutableListOf()) }
                .forEach { function ->
                    unannotated.putIfAbsent(keyOf(function, OnCommand::class), Unannotated(type, ownerName))
                }
        }
        type.declarations.filterIsInstance<KSClassDeclaration>().forEach(::collectOnCommands)
    }

    private fun isUnannotatedCandidate(type: KSClassDeclaration): Boolean =
        type.classKind == ClassKind.CLASS &&
            !type.isOpen() &&
            type.annotations.none { it.isOf(AGGREGATE_ROOT) || it.isOf(WOW_GENERATED) }

    private fun isUnannotatedOnCommand(function: KSFunctionDeclaration): Boolean =
        function.simpleName.asString() == ModelNames.ON_COMMAND &&
            function.extensionReceiver == null &&
            function.parameters.isNotEmpty() &&
            !function.isPrivate() &&
            Modifier.OVERRIDE !in function.modifiers &&
            function.annotations.none { annotation -> HANDLER_ANNOTATIONS.any { annotation.isOf(it) } }

    /** Whether a class of another module may extend [type] and bind its functions marked [annotation]. */
    private fun isExtended(type: KSClassDeclaration, annotation: KClass<out Annotation>): Boolean =
        if (annotation in PROCESSOR) ProcessorBases.isProcessorBase(type) else type.isOpen()

    /** Takes the functions of [root] and of its state as bound for the aggregate's annotations. */
    fun bindAggregate(root: KSClassDeclaration) {
        bind(root, AGGREGATE.keys)
        bind(RootStateResolver.stateOf(root), AGGREGATE.keys)
    }

    /** Takes the functions of [processor] as bound for the processors' annotations. */
    fun bindProcessor(processor: KSClassDeclaration) = bind(processor, PROCESSOR.keys)

    private fun bind(type: KSClassDeclaration, annotations: Set<KClass<out Annotation>>) {
        type.getAllFunctions().forEach { function -> annotations.forEach { bound += keyOf(function, it) } }
    }

    /** Reports each handler collected that no model bound, and warns on unannotated `onCommand` classes (#8441). */
    fun report(logger: KSPLogger) {
        found.filterKeys { it !in bound }.values.forEach { handler ->
            logger.error(
                "function ${nameOf(handler.function)} is annotated @${handler.annotation}, but no model of the " +
                    "module binds it: a handler is a member of ${handler.owner}. Move it there.",
                handler.function,
            )
        }
        unannotated.filterKeys { it !in bound }.values
            .groupBy { it.ownerName }
            .forEach { (ownerName, handlers) ->
                val count = if (handlers.size > 1) " (${handlers.size} functions)" else ""
                logger.warn(
                    "class $ownerName declares onCommand$count without @AggregateRoot: it is not compiled into an " +
                        "aggregate model. Annotate it @AggregateRoot, or silence with " +
                        "@Suppress(\"$UNBOUND_ON_COMMAND\") if it is not an aggregate.",
                    handlers.first().owner,
                )
            }
    }

    private fun keyOf(function: KSFunctionDeclaration, annotation: KClass<out Annotation>): String {
        val location = (function.location as? FileLocation)?.let { "${it.filePath}:${it.lineNumber}" }
        return "${annotation.simpleName} ${nameOf(function)} $location"
    }

    /** The declaration's qualified name; a local one's, within the declaration it is local to, named so in turn. */
    private fun nameOf(declaration: KSDeclaration): String = declaration.qualifiedName?.asString()
        ?: "${declaration.simpleName.asString()} (local to ${declaration.parentDeclaration?.let(::nameOf)})"

    private companion object {
        const val UNBOUND_ON_COMMAND = "UnboundOnCommand"
        const val PROCESSOR_CLASS = "a @Projection, @Reactor or @Saga class"
        const val SAGA_CLASS = "a @Saga class"
        const val AGGREGATE_CLASS = "its @AggregateRoot class, or the aggregate's state"
        val AGGREGATE_ROOT: String = AggregateRoot::class.java.name
        val WOW_GENERATED: String = WowGenerated::class.java.name

        /** The aggregate's handler annotations, each with the class a function it marks belongs in. */
        val AGGREGATE: Map<KClass<out Annotation>, String> = mapOf(
            OnCommand::class to AGGREGATE_CLASS,
            AfterCommand::class to AGGREGATE_CLASS,
            OnSourcing::class to "the aggregate's state, or its @AggregateRoot class when the root is its own state",
        )

        /** The processors' handler annotations, each with the class a function it marks belongs in. */
        val PROCESSOR: Map<KClass<out Annotation>, String> = mapOf(
            OnEvent::class to PROCESSOR_CLASS,
            OnSchedule::class to SAGA_CLASS,
            OnRejected::class to SAGA_CLASS,
            OnCommitted::class to SAGA_CLASS,
        )

        val HANDLER_ANNOTATIONS: List<String> = (AGGREGATE.keys + PROCESSOR.keys).map { it.java.name }
    }
}
