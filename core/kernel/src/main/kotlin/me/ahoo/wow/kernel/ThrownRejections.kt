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
import java.util.Collections
import java.util.IdentityHashMap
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
 * - a [CommandRejectedException] of a Wow client call to another context that proves that no attempt of the called
 *   command committed ([settlesBeforeCommit]): refused itself inside its aggregate's lane, at `COMMITTED`, or by
 *   `wow.command.request-voided`, at `ACCEPTED` too: a rejection with the target's code;
 * - an [IllegalArgumentException] itself (`require`, `requireNotNull`, or a direct throw) raised from the domain's own
 *   code (the handler's, state's, or non-system command's package and subpackages, their shared service/bounded-context
 *   root, `.domain`/`.api` layer root, or organization root, excluding JDK, Kotlin standard library, and shared
 *   vendor/framework namespaces): [FrameworkCodes.COMMAND_INVALID].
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
 * - any other exception, a remote call's `IOException` included.
 *
 * A call to another Wow service that may have taken effect is a failure too, but one the runtime answers with
 * `wow.command.unknown`, to be sent again with the same request id, never with `wow.command.failed` nor a rejection:
 * either invites a new request, which would carry the call out twice. It is:
 * - a [CommandRejectedException] at `ACCEPTED` by any code but `wow.command.request-voided`: admission refused this
 *   attempt alone, which cannot settle an earlier one under the same request id, so it is not relayed;
 * - a [CommandRejectedException] past the called command's commit (at `HANDLED`, or a stage this node does not know),
 *   or of a command a saga derived from it, whatever its code;
 * - a Wow client's call that timed out or ended without a final answer ([me.ahoo.wow.api.problem.WowProblemException]).
 */
internal object ThrownRejections {
    /** Standard library and JVM platform prefixes whose `IllegalArgumentException` is never a domain refusal. */
    private val EXCLUDED_PREFIXES: List<String> = listOf(
        "java.",
        "javax.",
        "jakarta.",
        "jdk.",
        "sun.",
        "com.sun.",
        "org.w3c.",
        "org.xml.",
        "org.ietf.",
        "org.omg.",
        "kotlin.",
        "kotlinx.",
    )

    /** Two-segment code-hosting namespaces where the third segment names the organization (`io.github.<org>`). */
    private val HOSTING_PREFIXES: Set<String> = setOf(
        "io.github",
        "com.github",
        "io.gitlab",
        "com.gitlab",
        "org.bitbucket",
        "com.bitbucket",
        "io.gitee",
        "com.gitee",
        "net.sourceforge",
        "org.codeberg",
    )

    /** Second-level labels used in reversed country-code TLDs (`uk.co.*`, `cn.com.*`, `jp.co.*`, `au.com.*`). */
    private val SECOND_LEVEL_TLDS: Set<String> = setOf(
        "co",
        "com",
        "org",
        "net",
        "edu",
        "gov",
        "ac",
        "ne",
        "or",
        "go",
    )

    /** Non-reversed two-label country TLDs commonly seen in JVM packages (`com.cn.*`, `co.uk.*`, `co.jp.*`). */
    private val NON_REVERSED_TWO_LABEL_TLDS: Set<String> = setOf(
        "com.cn",
        "org.cn",
        "net.cn",
        "co.uk",
        "org.uk",
        "ac.uk",
        "co.jp",
        "ne.jp",
        "or.jp",
        "com.au",
        "org.au",
        "com.tw",
        "com.hk",
        "com.sg",
        "co.kr",
        "com.br",
        "co.in",
        "co.nz",
        "co.za",
    )

    /**
     * Multi-project umbrella namespaces that host both applications and unrelated libraries; widening an origin to one
     * of these would misclassify sibling library `IllegalArgumentException`s (such as Guava `com.google.common.*` or
     * Wow's own `me.ahoo.wow.*`) as domain refusals.
     */
    private val SHARED_VENDOR_PREFIXES: Set<String> = setOf(
        "me.ahoo",
        "com.google",
        "org.apache",
        "org.eclipse",
        "org.jetbrains",
        "com.amazon",
        "software.amazon",
        "com.microsoft",
        "com.azure",
        "com.squareup",
    )

    /** Framework-level prefixes deeper than two segments that are still too broad to act as a widened domain root. */
    private val TOO_BROAD_PREFIXES: Set<String> = setOf(
        "me.ahoo.wow",
        "me.ahoo.wow.api",
    )

    /** Standard Wow module layer segments whose prefix captures sibling packages within a service's layer. */
    private val LAYER_SEGMENTS: Set<String> = setOf("domain", "api")

    /** Synthetic stack-frame prefix inserted by `kotlinx.coroutines` stack-trace recovery (#8850). */
    private const val COROUTINE_FRAME_PREFIX = "_COROUTINE."

    /** The underlying domain handler class of [handler], unwrapping any internal [OriginCarrier]. */
    fun originClassOf(handler: Any): Class<*> = (handler as? OriginCarrier)?.originClass ?: handler.javaClass

    /**
     * The rejection [thrown] stands for when raised by a decide function or after hook whose [handlerClass],
     * [stateClass], and optional [commandClass] define its domain origin, or null when it is a failure.
     */
    fun rejectionOf(
        thrown: Throwable,
        handlerClass: Class<*>,
        stateClass: Class<*>,
        commandClass: Class<*>? = null,
    ): Rejection? {
        if (thrown is CancellationException) return null
        val rejection = when {
            thrown is RejectedException -> thrown.rejection
            thrown is CommandRejectedException -> if (thrown.result.settlesBeforeCommit()) {
                Rejection(thrown.code, thrown.error.message, thrown.error.extensions)
            } else {
                null
            }
            thrown.javaClass == IllegalArgumentException::class.java -> {
                if (isFromDomain(thrown, handlerClass, stateClass, commandClass)) {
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
            logger.debug {
                "A decide function or an after hook refused the command by throwing ${thrown.javaClass.name}: " +
                    "${rejection.code}."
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

    /**
     * The throw-site stack frame of [thrown], unwrapping `kotlinx.coroutines` stack-trace recovery copies whose top
     * frame is synthetic (`_COROUTINE.*`) and whose [Throwable.cause] is the same exception class carrying the
     * original stack trace (#8850).
     */
    internal fun originFrameOf(thrown: Throwable): StackTraceElement? {
        var current = thrown
        var visited: MutableSet<Throwable>? = null
        while (true) {
            val top = current.stackTrace.firstOrNull() ?: return null
            if (!top.className.startsWith(COROUTINE_FRAME_PREFIX)) return top
            val cause = current.cause
            if (cause == null || cause.javaClass != current.javaClass) return top
            val seen = visited ?: Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>()).also {
                it.add(current)
                visited = it
            }
            if (!seen.add(cause)) return top
            current = cause
        }
    }

    /**
     * Whether [thrown]'s origin stack frame lies within the domain package roots derived from [handlerClass],
     * [stateClass], and [commandClass].
     */
    internal fun isFromDomain(
        thrown: Throwable,
        handlerClass: Class<*>,
        stateClass: Class<*>,
        commandClass: Class<*>? = null,
    ): Boolean {
        val top = originFrameOf(thrown) ?: return false
        val handlerPkg = validPackageOf(handlerClass)
        val statePkg = validPackageOf(stateClass)
        val commandPkg = commandClass
            ?.takeIf { KernelLifecycle.systemNameOf(it) == null }
            ?.let(::validPackageOf)
        return matchesDomainOrigins(top.className, handlerPkg, statePkg, commandPkg)
    }

    /** Whether [className] falls under the domain roots derived from [handlerPkg], [statePkg], and [commandPkg]. */
    internal fun matchesDomainOrigins(
        className: String,
        handlerPkg: String?,
        statePkg: String?,
        commandPkg: String? = null,
    ): Boolean {
        if (isExcluded(className)) return false
        val roots = domainRoots(
            handlerPkg?.takeIf { it.isNotEmpty() && !isExcluded("$it.") },
            statePkg?.takeIf { it.isNotEmpty() && !isExcluded("$it.") },
            commandPkg?.takeIf { it.isNotEmpty() && !isExcluded("$it.") },
        )
        return roots.any { matchesPackage(className, it) }
    }

    private fun domainRoots(handlerPkg: String?, statePkg: String?, commandPkg: String?): Set<String> {
        val origins = listOfNotNull(handlerPkg, statePkg, commandPkg).distinct()
        if (origins.isEmpty()) return emptySet()
        val roots = LinkedHashSet<String>(origins.size * 2)
        for (pkg in origins) {
            roots += pkg
            layerRoot(pkg)?.let { roots += it }
        }
        for (i in origins.indices) {
            for (j in i + 1 until origins.size) {
                commonPackagePrefix(origins[i], origins[j])
                    ?.takeIf(::isSafeBroadRoot)
                    ?.let { roots += it }
            }
        }
        // Organization root is derived from handler/state only so an external command DTO cannot widen its vendor root.
        handlerPkg?.let(::organizationRoot)?.let { roots += it }
        statePkg?.let(::organizationRoot)?.let { roots += it }
        return roots
    }

    private fun validPackageOf(originClass: Class<*>): String? {
        val pkg = originClass.packageName
        if (pkg.isEmpty() || isExcluded("$pkg.")) return null
        return pkg
    }

    private fun isExcluded(name: String): Boolean = EXCLUDED_PREFIXES.any { name.startsWith(it) }

    private fun matchesPackage(className: String, pkg: String): Boolean = className.startsWith("$pkg.")

    private fun commonPackagePrefix(a: String, b: String): String? {
        val left = a.split('.')
        val right = b.split('.')
        val limit = minOf(left.size, right.size)
        var common = 0
        while (common < limit && left[common] == right[common]) {
            common++
        }
        return if (common == 0) null else left.subList(0, common).joinToString(".")
    }

    private fun layerRoot(pkg: String): String? {
        val segments = pkg.split('.')
        val layerIndex = segments.indexOfLast { it in LAYER_SEGMENTS }
        if (layerIndex < 2 || layerIndex >= segments.lastIndex) return null
        return segments.subList(0, layerIndex + 1).joinToString(".").takeIf(::isSafeBroadRoot)
    }

    private fun organizationRoot(pkg: String): String? {
        val segments = pkg.split('.')
        if (segments.size < 3) return null
        val two = "${segments[0]}.${segments[1]}"
        return when {
            isTwoLabelTld(segments[0], segments[1], two) || two in HOSTING_PREFIXES -> {
                if (segments.size < 4) return null
                "$two.${segments[2]}".takeIf(::isSafeBroadRoot)
            }
            two in SHARED_VENDOR_PREFIXES -> null
            else -> two.takeIf(::isSafeBroadRoot)
        }
    }

    private fun isSafeBroadRoot(prefix: String): Boolean {
        val segments = prefix.split('.')
        if (segments.size < 2 || isExcluded("$prefix.")) return false
        val two = "${segments[0]}.${segments[1]}"
        if (segments.size == 2) {
            return !isTwoLabelTld(segments[0], segments[1], two) &&
                two !in HOSTING_PREFIXES &&
                two !in SHARED_VENDOR_PREFIXES
        }
        return prefix !in TOO_BROAD_PREFIXES
    }

    private fun isTwoLabelTld(first: String, second: String, two: String): Boolean =
        (first.length == 2 && second in SECOND_LEVEL_TLDS) || two in NON_REVERSED_TWO_LABEL_TLDS

    private fun logFailure(thrown: Throwable) {
        val top = originFrameOf(thrown)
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
