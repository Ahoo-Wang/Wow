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

package me.ahoo.wow.kernel

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.FrameworkCodes
import kotlin.coroutines.cancellation.CancellationException

private val logger = KotlinLogging.logger {}

/**
 * Carries the underlying domain handler class across an internal kernel wrapper (such as [LifecycleOverride]), so
 * [ThrownRejections] still attributes a thrown `IllegalArgumentException` to the domain's own code rather than the
 * kernel's wrapper.
 */
internal interface OriginCarrier {
    val originClass: Class<*>
}

/**
 * Which exceptions a decide function or after hook throws are refusals of the command rather than failures of its
 * handling, each answered as the rejection it stands for, exactly as a returned one:
 *
 * - a [RejectedException] ([me.ahoo.wow.api.decide.DecideScope.reject]): its rejection;
 * - a [CommandRejectedException] of a Wow client call to another context: a rejection with the target's code;
 * - an [IllegalArgumentException] itself (`require`, `requireNotNull`, or a direct throw) raised from the domain's own
 *   code (the handler's or state's package or subpackages, excluding JDK and Kotlin standard library packages):
 *   [FrameworkCodes.COMMAND_INVALID].
 *
 * Everything else stays a failure of the command's handling (`wow.command.failed`, 500, logged without relaying the
 * exception's message):
 * - any [IllegalStateException] (`check`, `checkNotNull`, `error`, or a library's — in Kotlin `error()` and `check()`
 *   are both `@InlineOnly` and indistinguishable at runtime, and state-invariant or library errors must not masquerade
 *   as business refusals);
 * - any [IllegalArgumentException] raised outside the domain's own frames (JDK such as `URI.create` or
 *   `UUID.fromString`, Kotlin standard library, frameworks, or third-party libraries);
 * - any subclass (`CancellationException`, `NumberFormatException`, a library's own exception, a Wow API's
 *   [me.ahoo.wow.api.decide.Misuse]);
 * - any other exception, a remote call's `IOException` or timeout included.
 */
internal object ThrownRejections {
    /** Standard library prefixes whose `IllegalArgumentException` is never a domain refusal. */
    private val EXCLUDED_PREFIXES: List<String> = listOf(
        "java.",
        "javax.",
        "jdk.",
        "sun.",
        "com.sun.",
        "kotlin.",
        "kotlinx.",
    )

    /** The underlying domain handler class of [handler], unwrapping any internal [OriginCarrier]. */
    fun originClassOf(handler: Any): Class<*> = (handler as? OriginCarrier)?.originClass ?: handler.javaClass

    /**
     * The rejection [thrown] stands for when raised by a decide function or after hook whose [handlerClass] and
     * [stateClass] define its domain origin, or null when it is a failure.
     */
    fun rejectionOf(thrown: Throwable, handlerClass: Class<*>, stateClass: Class<*>): Rejection? {
        if (thrown is CancellationException) return null
        val rejection = when {
            thrown is RejectedException -> thrown.rejection
            thrown is CommandRejectedException -> Rejection(thrown.code, thrown.error.message, thrown.error.extensions)
            thrown.javaClass == IllegalArgumentException::class.java -> {
                if (isFromDomain(thrown, handlerClass, stateClass)) {
                    Rejection(FrameworkCodes.COMMAND_INVALID, thrown.message.orEmpty())
                } else {
                    logFailure(thrown)
                    null
                }
            }
            thrown.javaClass == IllegalStateException::class.java -> {
                logFailure(thrown)
                null
            }
            else -> null
        }
        if (rejection != null) {
            logger.debug(thrown) {
                "A decide function or an after hook refused the command by throwing: ${rejection.code}."
            }
        }
        return rejection
    }

    /**
     * Whether [thrown] is an exception class [rejectionOf] may answer as a rejection. A failure of the kernel's own
     * ports that a decide function runs into is never the caller's refusal ([PortFailureException], [guarded]).
     */
    fun isRefusal(thrown: Throwable): Boolean = thrown !is CancellationException && (
        thrown is RejectedException ||
            thrown is CommandRejectedException ||
            thrown.javaClass == IllegalArgumentException::class.java
        )

    /** Whether [thrown]'s top stack frame lies within [handlerClass]'s or [stateClass]'s domain package tree. */
    internal fun isFromDomain(thrown: Throwable, handlerClass: Class<*>, stateClass: Class<*>): Boolean {
        val top = thrown.stackTrace.firstOrNull() ?: return false
        val className = top.className
        if (EXCLUDED_PREFIXES.any { className.startsWith(it) }) return false
        return matchesOrigin(className, handlerClass) || matchesOrigin(className, stateClass)
    }

    private fun matchesOrigin(className: String, originClass: Class<*>): Boolean {
        val pkg = originClass.packageName
        return pkg.isNotEmpty() && className.startsWith("$pkg.")
    }

    private fun logFailure(thrown: Throwable) {
        val top = thrown.stackTrace.firstOrNull()
        val origin = top?.let { "${it.className}.${it.methodName}" } ?: "<unknown>"
        logger.warn { "Treating ${thrown.javaClass.name} from $origin as a command failure rather than a refusal." }
    }

    /**
     * The framework codes a refusal may carry without being rewritten as a misuse by [RejectionCodes.qualified]:
     * [FrameworkCodes.COMMAND_INVALID] from a domain's own `require`, and [FrameworkCodes.COMMAND_REFUSED] when
     * relayed from a peer's [CommandRejectedException].
     */
    val CODES: Set<String> = setOf(FrameworkCodes.COMMAND_INVALID, FrameworkCodes.COMMAND_REFUSED)
}
