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

import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import me.ahoo.wow.api.annotation.OnCommitted
import me.ahoo.wow.api.annotation.OnEvent
import me.ahoo.wow.api.annotation.OnRejected
import me.ahoo.wow.api.annotation.OnSchedule
import me.ahoo.wow.compiler.model.symbol.isHandler
import kotlin.reflect.KClass

private const val PROCESSOR_CLASS = "a @Projection, @Reactor or @Saga class"
private const val SAGA_CLASS = "a @Saga class"

/**
 * The annotations of a subscription processor's handlers, each with the class a function it marks is a member of.
 * [of] is the one reading of them that picks a function's kind of handler and finds the pairs no handler carries:
 * through overrides, so an override that leaves its annotations out is the handler of the function it overrides,
 * of each kind that function's annotations say (#7749).
 */
internal enum class ProcessorHandler(type: KClass<out Annotation>, val owner: String) {
    EVENT(OnEvent::class, PROCESSOR_CLASS),
    REJECTED(OnRejected::class, SAGA_CLASS),
    COMMITTED(OnCommitted::class, SAGA_CLASS),
    SCHEDULE(OnSchedule::class, SAGA_CLASS),
    ;

    val annotation: String = type.java.name
    val label: String = "@${type.simpleName}"

    companion object {
        /** The kinds of handler [function] is: the annotations it carries, on itself or on a function it overrides. */
        fun of(function: KSFunctionDeclaration): Set<ProcessorHandler> =
            entries.filterTo(linkedSetOf()) { function.isHandler(it.annotation) }
    }
}
