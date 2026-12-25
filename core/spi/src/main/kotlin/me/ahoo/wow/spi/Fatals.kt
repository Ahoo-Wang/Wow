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

package me.ahoo.wow.spi

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.annotation.InternalWowApi
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Which failures are fatal to the JVM, one definition for every layer (#7537): what an attempt, a guard around an
 * extension, or a node's loop must let pass instead of counting it a failure of its own.
 */
@InternalWowApi
object Fatals {
    private const val MAX_FATAL_WALK = 256

    /**
     * Whether [failure] is fatal: a [VirtualMachineError] but a [StackOverflowError], which unwinds its own thread
     * alone and fails the work that met it like any other error. Any other throwable, an [Error] such as a
     * [LinkageError] or a [NotImplementedError] included, is not. A cancellation is not fatal either: whether it passes
     * is the guard's to decide, and only the caller's own cancellation does.
     */
    @JvmStatic
    fun isFatal(failure: Throwable): Boolean = failure is VirtualMachineError && failure !is StackOverflowError

    /**
     * The nearest fatal error reachable from [failures] across `cause` and `suppressed` (BFS with identity cycle
     * detection, #11166), or null when there is none. Every root and every neighbor of an expanded node is checked
     * before enqueueing; [MAX_FATAL_WALK] bounds only further expansion so wide direct `suppressed` fan-outs never
     * drop a fatal error while cyclic or freshly generated cause graphs always terminate. Does not follow a
     * [CancellationException]'s non-cancellation cause, which normally names what cancelled a parent job rather than a
     * failure this work met (a self-cancel with a fatal cause is intentionally left unwalked).
     */
    @InternalWowApi
    @JvmStatic
    fun fatalIn(vararg failures: Throwable): Throwable? {
        failures.firstOrNull(::isFatal)?.let { return it }
        if (failures.size == 1 && failures[0].cause == null && failures[0].suppressed.isEmpty()) {
            return null
        }
        val met = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val waiting = ArrayDeque<Throwable>()
        failures.forEach { if (met.add(it)) waiting.addLast(it) }
        fun visit(candidate: Throwable): Throwable? {
            if (isFatal(candidate)) return candidate
            if (met.size < MAX_FATAL_WALK && met.add(candidate)) waiting.addLast(candidate)
            return null
        }
        while (waiting.isNotEmpty()) {
            val failure = waiting.removeFirst()
            failure.walkableCause()?.let(::visit)?.let { return it }
            failure.suppressed.firstNotNullOfOrNull(::visit)?.let { return it }
        }
        return null
    }

    /**
     * The [cause] of this throwable when it belongs to this work's failure chain: why a [CancellationException] was
     * cancelled normally names a parent job's failure, not one this work met.
     */
    private fun Throwable.walkableCause(): Throwable? =
        cause?.takeIf { this !is CancellationException || it is CancellationException }
}
