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

package me.ahoo.wow.architecture

import java.io.File

/**
 * Every `catch (…: Throwable)` and untyped `onErrorResume` in main Kotlin sources must handle fatal JVM errors
 * instead of silently swallowing or wrapping them:
 * - a `catch (e: Throwable)` passes if it unconditionally rethrows `e`, guards with `Fatals.fatalIn`/`Fatals.isFatal`/
 *   `NodeFatals.isFatal` (paired with `throw`) or `NodeFatals.recordIfFatal`/`record`/`ended`, has an earlier
 *   unconditionally rethrowing `catch (…: VirtualMachineError)` clause on the same `try`, or matches an exact-count
 *   entry in [ALLOWED_CATCHES];
 * - an `onErrorResume` passes if it narrows by a non-fatal exception class (`SomeException::class.java`, never
 *   `Throwable`/`Error`/`VirtualMachineError`), checks `Fatals.fatalIn`/`Fatals.isFatal`/`NodeFatals.isFatal` in its
 *   handler, or matches an exact-count entry in [ALLOWED_ON_ERROR_RESUME].
 */
object BroadCatchRules {
    /** Exact expected count and justification for an allowlisted broad-catch or `onErrorResume` function. */
    data class AllowedSite(val count: Int, val reason: String)

    val PROJECTS: List<WowProject> = ArchitectureRules.MODULES + ArchitectureRules.PLATFORM_SERVERS

    private val FUNCTION = Regex(
        """^\s*(?:(?:private|internal|public|protected|override|suspend|inline|operator|tailrec)\s+)*fun\s+""" +
            """(?:<[^>]*>\s*)?(?:[\w.<>,\s?*]+\.)?(\w+)\s*\(""",
    )
    private val CATCH_KEYWORD = Regex("""\bcatch\s*\(""")
    private val THROWABLE_PARAM = Regex("""(`[^`]+`|\w+)\s*:\s*(?:(?:kotlin|java\.lang)\.)?Throwable\b""")
    private val VME_PARAM = Regex("""(`[^`]+`|\w+)\s*:\s*(?:java\.lang\.)?VirtualMachineError\b""")
    private val CATCH_TRAILER = Regex("""\bcatch\s*$""")
    private val IF_KEYWORD = Regex("""\bif\s*\(""")
    private val POS_IS_FATAL = Regex("""^(?:(?:Fatals|NodeFatals)\.)?isFatal\s*\(\s*([^)]+)\s*\)$""")
    private val NEG_IS_FATAL = Regex("""^!\s*(?:(?:Fatals|NodeFatals)\.)?isFatal\s*\(\s*([^)]+)\s*\)$""")
    private val FATAL_IN_CALL = Regex("""\bFatals\.fatalIn\s*\(""")
    private val FATAL_IN_VAL = Regex("""\bval\s+(\w+)\s*=\s*Fatals\.fatalIn\s*\(""")
    private val KERNEL_PACKAGE = Regex("""(?m)^\s*package\s+me\.ahoo\.wow\.kernel\s*$""")
    private val STATIC_IS_FATAL_IMPORT = Regex(
        """(?m)^\s*import\s+me\.ahoo\.wow\.(?:spi\.Fatals\.isFatal|runtime\.health\.NodeFatals\.Companion\.isFatal)\s*$""",
    )
    private val FATAL_RECORD = Regex("""\bNodeFatals\.(?:recordIfFatal|record|ended)\s*\(""")
    private val THROW_SIGNAL = Regex("""\bthrow\b""")
    private val REACTIVE_SIGNAL = Regex("""\bthrow\b|\b(?:Mono|Flux)\.error\b""")
    private val EARLY_EXIT = Regex("""\b(?:break|continue)\b|\breturn\b(?!@)""")
    private val CONTROL_HEADER = Regex("""\b(?:if|while|for)\s*\(""")
    private val TRAILING_ELSE = Regex("""\belse$""")
    private val ON_ERROR_RESUME = Regex("""\bonErrorResume\b""")
    private val CLASS_LITERAL = Regex("""((?:[\w.]+\.)?[A-Z]\w*)\s*::\s*class(?:\.java)?""")
    private val FATAL_CLASS_NAMES = setOf(
        "Throwable",
        "kotlin.Throwable",
        "java.lang.Throwable",
        "Error",
        "kotlin.Error",
        "java.lang.Error",
        "VirtualMachineError",
        "java.lang.VirtualMachineError",
        "OutOfMemoryError",
        "java.lang.OutOfMemoryError",
        "StackOverflowError",
        "java.lang.StackOverflowError",
        "InternalError",
        "java.lang.InternalError",
        "UnknownError",
        "java.lang.UnknownError",
        "LinkageError",
        "java.lang.LinkageError",
        "ThreadDeath",
        "java.lang.ThreadDeath",
    )

    /**
     * Broad `catch (…: Throwable)` sites whose fatal handling happens via a callee, a caller-facing future/outcome,
     * suppression onto a rethrown failure, a test helper, or an edge site pending fatal-guard hardening.
     */
    val ALLOWED_CATCHES: Map<Pair<String, String>, AllowedSite> = mapOf(
        ("backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/PostgresConnections.kt" to "suppressCleanup") to
            AllowedSite(1, "attaches secondary cleanup failure via addSuppressed and returns it for rethrow"),
        ("core/spi/src/main/kotlin/me/ahoo/wow/spi/Closing.kt" to "inReverse") to
            AllowedSite(1, "accumulates close failures via addSuppressed and rethrows the primary failure at exit"),
        ("core/spi/src/main/kotlin/me/ahoo/wow/spi/Closing.kt" to "onFailure") to
            AllowedSite(1, "attaches close failure as suppressed onto the outer failure which is immediately rethrown"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/Appends.kt" to "append") to
            AllowedSite(1, "delegates to unknownOf which checks Fatals.isFatal and rethrows fatal errors"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/AttemptWatch.kt" to "isolatedFailure") to
            AllowedSite(1, "returns failureOf which surfaces Fatals.fatalIn first for its caller"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/AttemptWatch.kt" to "watched") to
            AllowedSite(1, "calls slot.ended(failure) which checks Fatals.isFatal and throws fatal errors immediately"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/BoundedEventLog.kt" to "drain") to
            AllowedSite(1, "boxes thrown instance in Outcome.Thrown to preserve identity across coroutineScope"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/BoundedEventLog.kt" to "launchReader") to
            AllowedSite(1, "sends thrown instance across channel to preserve identity without stack-trace copying"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/BoundedEventLog.kt" to "bounded") to
            AllowedSite(1, "boxes thrown instance in Outcome.Thrown across withTimeoutOrNull and rethrows via unwrap"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/Kernel.kt" to "runAdmitted") to
            AllowedSite(3, "delegates to requests.loadFailed/failed which check Fatals.isFatal and rethrow fatals"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/KernelBatch.kt" to "decided") to
            AllowedSite(1, "calls statically imported Fatals.isFatal and abandons/rethrows on fatal errors"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/KernelBatch.kt" to "appendedOf") to
            AllowedSite(1, "delegates to appends.unknownOf which checks Fatals.isFatal and rethrows fatal errors"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/RequestCheck.kt" to "lookUp") to
            AllowedSite(1, "delegates to unknownLookup which checks Fatals.isFatal and rethrows fatal errors"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/RequestCheck.kt" to "beforeDeciding") to
            AllowedSite(1, "delegates to unknownLookup which checks Fatals.isFatal and rethrows fatal errors"),
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/RequestCheck.kt" to "decisive") to
            AllowedSite(1, "delegates to unknown which checks Fatals.isFatal and rethrows fatal errors"),
        ("core/runtime/src/main/kotlin/me/ahoo/wow/runtime/health/NodeFatals.kt" to "quietly") to
            AllowedSite(1, "best-effort logging/observer/listener dispatch after the node is already recorded fatal"),
        ("core/runtime/src/main/kotlin/me/ahoo/wow/runtime/log/PartitionAppendQueue.kt" to "commitAll") to
            AllowedSite(1, "completes every waiting caller's CompletableDeferred exceptionally with the failure"),
        ("edge/client/src/main/kotlin/me/ahoo/wow/client/HttpTransport.kt" to "withRetries") to
            AllowedSite(1, "delegates to OpenOutcome.endedBy which checks Fatals.isFatal and rethrows fatal errors"),
        ("edge/http/src/main/kotlin/me/ahoo/wow/http/bff/FederatedDatasetBff.kt" to "relay") to
            AllowedSite(2, "pending edge fatal-guard hardening: BFF upstream relay catches failure before 503"),
        ("edge/http/src/main/kotlin/me/ahoo/wow/http/internal/ClusterTransport.kt" to "open") to
            AllowedSite(2, "pending edge fatal-guard unification onto Fatals.fatalIn across cluster transports"),
        ("edge/http/src/main/kotlin/me/ahoo/wow/http/internal/ClusterTransport.kt" to "post") to
            AllowedSite(2, "pending edge fatal-guard unification onto Fatals.fatalIn across cluster transports"),
        ("migration/migrate-data/src/main/kotlin/me/ahoo/wow/migrate/Blocking.kt" to "blockingUse") to
            AllowedSite(1, "attaches close failure via addSuppressed onto the outer failure which is rethrown"),
        ("migration/migrate-data/src/main/kotlin/me/ahoo/wow/migrate/CheckpointLocks.kt" to "lock") to
            AllowedSite(1, "closes channel through Closing.onFailure and immediately rethrows the failure"),
        ("migration/migrate-data/src/main/kotlin/me/ahoo/wow/migrate/CheckpointLocks.kt" to "releaseAll") to
            AllowedSite(1, "rethrows cleanup failure when primary is null, else suppresses it onto primary"),
        ("query/query-tck/src/main/kotlin/me/ahoo/wow/query/tck/Divergences.kt" to "standard") to
            AllowedSite(1, "TCK test assertion helper converting known backend divergences into JUnit aborts"),
        ("test/test-spring-boot/src/main/kotlin/me/ahoo/wow/test/server/AssertRejected.kt" to "assertRejected") to
            AllowedSite(1, "test-kit assertion helper capturing any thrown error to fail the test with AssertionError"),
    )

    /** Untyped `onErrorResume` sites pending fatal-guard hardening or explicitly justified. */
    val ALLOWED_ON_ERROR_RESUME: Map<Pair<String, String>, AllowedSite> = mapOf(
        (
            "platform/console-relay/src/main/kotlin/me/ahoo/wow/platform/console/ConsoleViewStoreRoutes.kt" to
                "sendUpstream"
            ) to AllowedSite(1, "pending relay fatal-guard hardening: converts upstream relay error to 502"),
    )

    /** Every unguarded broad `catch (…: Throwable)` outside exact [ALLOWED_CATCHES] counts. */
    fun catchViolations(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
        allowed: Map<Pair<String, String>, AllowedSite> = ALLOWED_CATCHES,
    ): List<String> = compareCounts(unguardedCatchCounts(repositoryRoot, projects), allowed, "broad catch")

    /** Every untyped `onErrorResume` outside exact [ALLOWED_ON_ERROR_RESUME] counts. */
    fun onErrorResumeViolations(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
        allowed: Map<Pair<String, String>, AllowedSite> = ALLOWED_ON_ERROR_RESUME,
    ): List<String> = compareCounts(unguardedOnErrorResumeCounts(repositoryRoot, projects), allowed, "onErrorResume")

    /** Counts unguarded broad `catch (…: Throwable)` clauses by `(relativePath, enclosingFunction)`. */
    fun unguardedCatchCounts(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
    ): Map<Pair<String, String>, Int> {
        val counts = LinkedHashMap<Pair<String, String>, Int>()
        for ((path, code) in kotlinMainSources(repositoryRoot, projects)) {
            val fnByLine = enclosingFunctions(code)
            val hasStaticIsFatal = STATIC_IS_FATAL_IMPORT.containsMatchIn(code) ||
                KERNEL_PACKAGE.containsMatchIn(code)
            for (match in CATCH_KEYWORD.findAll(code)) {
                val key = unguardedCatchKey(code, path, fnByLine, hasStaticIsFatal, match.range.first) ?: continue
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        return counts
    }

    /** Counts unguarded untyped `onErrorResume` calls by `(relativePath, enclosingFunction)`. */
    fun unguardedOnErrorResumeCounts(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
    ): Map<Pair<String, String>, Int> {
        val counts = LinkedHashMap<Pair<String, String>, Int>()
        for ((path, code) in kotlinMainSources(repositoryRoot, projects)) {
            val fnByLine = enclosingFunctions(code)
            for (match in ON_ERROR_RESUME.findAll(code)) {
                if (isGuardedOnErrorResume(code, match.range.last + 1)) continue
                val line = lineNumber(code, match.range.first)
                val key = path to fnByLine[line - 1]
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        return counts
    }

    private fun unguardedCatchKey(
        code: String,
        path: String,
        fnByLine: List<String>,
        hasStaticIsFatal: Boolean,
        catchStart: Int,
    ): Pair<String, String>? {
        val openParen = code.indexOf('(', catchStart)
        val closeParen = balanced(code, openParen, '(', ')')
        val header = code.substring(openParen + 1, closeParen)
        val param = THROWABLE_PARAM.find(header) ?: return null
        val varName = param.groupValues[1]
        val openBrace = code.indexOf('{', closeParen)
        if (openBrace < 0) return null
        val closeBrace = balanced(code, openBrace, '{', '}')
        val body = code.substring(openBrace, closeBrace + 1)
        val guarded = unconditionallyRethrows(body, varName) ||
            hasFatalGuard(body, hasStaticIsFatal) ||
            hasPriorRethrowingVmeCatch(code, catchStart)
        if (guarded) return null
        val line = lineNumber(code, catchStart)
        return path to fnByLine[line - 1]
    }

    private fun compareCounts(
        actual: Map<Pair<String, String>, Int>,
        allowed: Map<Pair<String, String>, AllowedSite>,
        kind: String,
    ): List<String> {
        val violations = ArrayList<String>()
        for ((key, count) in actual) {
            val expected = allowed[key]?.count ?: 0
            if (count != expected) {
                violations += "${key.first} (${key.second}): $count $kind(es), expected $expected"
            }
        }
        for ((key, site) in allowed) {
            if (key !in actual) {
                violations += "${key.first} (${key.second}): 0 $kind(es), stale allowlist expects ${site.count}"
            }
        }
        return violations.sorted()
    }

    private fun hasFatalGuard(body: String, hasStaticIsFatal: Boolean): Boolean =
        FATAL_RECORD.containsMatchIn(body) ||
            hasFatalPropagation(body, hasStaticIsFatal, allowReactiveError = false)

    private fun isGuardedOnErrorResume(code: String, start: Int): Boolean {
        var cursor = skipWhitespace(code, start)
        if (cursor < code.length && code[cursor] == '(') {
            val closeParen = balanced(code, cursor, '(', ')')
            val args = code.substring(cursor + 1, closeParen)
            if (isNonFatalClassArgument(args) ||
                hasFatalPropagation(args, hasStaticIsFatal = false, allowReactiveError = true)
            ) {
                return true
            }
            cursor = skipWhitespace(code, closeParen + 1)
        }
        if (cursor < code.length && code[cursor] == '{') {
            val closeBrace = balanced(code, cursor, '{', '}')
            return hasFatalPropagation(
                code.substring(cursor, closeBrace + 1),
                hasStaticIsFatal = false,
                allowReactiveError = true,
            )
        }
        return false
    }

    private fun hasFatalPropagation(
        body: String,
        hasStaticIsFatal: Boolean,
        allowReactiveError: Boolean,
    ): Boolean {
        val signal = if (allowReactiveError) REACTIVE_SIGNAL else THROW_SIGNAL
        return hasIsFatalBranch(body, hasStaticIsFatal, allowReactiveError, signal) ||
            hasFatalInBranch(body, signal) ||
            hasFatalInValBranch(body, signal)
    }

    private fun hasIsFatalBranch(
        body: String,
        hasStaticIsFatal: Boolean,
        allowReactiveError: Boolean,
        signal: Regex,
    ): Boolean = IF_KEYWORD.findAll(body).any { ifMatch ->
        val openIf = body.indexOf('(', ifMatch.range.first)
        val closeIf = balanced(body, openIf, '(', ')')
        val cond = body.substring(openIf + 1, closeIf).trim()
        val (branch, branchEnd) = followingBranchWithEnd(body, closeIf + 1)
        val negMatch = NEG_IS_FATAL.matchEntire(cond)
        if (negMatch != null) {
            val qualified = cond.contains("Fatals.") || cond.contains("NodeFatals.")
            val arg = negMatch.groupValues[1].trim()
            !allowReactiveError &&
                (qualified || hasStaticIsFatal) &&
                !EARLY_EXIT.containsMatchIn(body.substring(1, ifMatch.range.first)) &&
                unconditionallyRethrows("{${body.substring(branchEnd)}}", arg)
        } else {
            val disjunctMatches = cond.split("||").any { part ->
                val trimmed = part.trim()
                val posMatch = POS_IS_FATAL.matchEntire(trimmed) ?: return@any false
                posMatch.value.startsWith("Fatals.") || posMatch.value.startsWith("NodeFatals.") || hasStaticIsFatal
            }
            disjunctMatches && signal.containsMatchIn(branch)
        }
    }

    private fun hasFatalInBranch(body: String, signal: Regex): Boolean = FATAL_IN_CALL.findAll(body).any { match ->
        val openCall = body.indexOf('(', match.range.first)
        val closeCall = balanced(body, openCall, '(', ')')
        val after = skipWhitespace(body, closeCall + 1)
        val tail = body.substring(after)
        val letMatch = Regex("""^\?\.\s*(?:let|also)\s*\{""").find(tail)
        if (letMatch != null) {
            val openBrace = after + letMatch.range.last
            val closeBrace = balanced(body, openBrace, '{', '}')
            signal.containsMatchIn(body.substring(openBrace, closeBrace + 1))
        } else {
            false
        }
    }

    private fun hasFatalInValBranch(body: String, signal: Regex): Boolean = FATAL_IN_VAL.findAll(body).any { match ->
        val name = Regex.escape(match.groupValues[1])
        val nullCheck = Regex("""\bif\s*\(\s*$name\s*!=\s*null\s*\)""").findAll(body).any { check ->
            signal.containsMatchIn(followingBranchWithEnd(body, check.range.last + 1).first)
        }
        val safeCall = Regex("""\b$name\s*\?\.\s*(?:let|also)\s*\{""").findAll(body).any { call ->
            val openBrace = call.range.last
            val closeBrace = balanced(body, openBrace, '{', '}')
            signal.containsMatchIn(body.substring(openBrace, closeBrace + 1))
        }
        nullCheck || safeCall
    }

    private fun followingBranchWithEnd(code: String, from: Int): Pair<String, Int> {
        val start = skipWhitespace(code, from)
        if (start >= code.length) return "" to start
        if (code[start] == '{') {
            val end = balanced(code, start, '{', '}') + 1
            return code.substring(start, end) to end
        }
        var parenDepth = 0
        for (i in start until code.length) {
            when (code[i]) {
                '(' -> parenDepth++
                ')' -> parenDepth--
                '\n', ';', '}' -> if (parenDepth == 0) return code.substring(start, i) to i
            }
            if (parenDepth == 0 && isElseKeywordAt(code, start, i)) return code.substring(start, i) to i
        }
        return code.substring(start) to code.length
    }

    private fun isElseKeywordAt(code: String, start: Int, index: Int): Boolean {
        if (!code.startsWith("else", index)) return false
        val beforeOk = index == start || !code[index - 1].isJavaIdentifierPart()
        val afterOk = index + 4 >= code.length || !code[index + 4].isJavaIdentifierPart()
        return beforeOk && afterOk
    }

    private fun isNonFatalClassArgument(args: String): Boolean {
        val firstArg = args.substringBefore(',').trim()
        val match = CLASS_LITERAL.matchEntire(firstArg) ?: return false
        return match.groupValues[1] !in FATAL_CLASS_NAMES
    }

    /**
     * Whether [body] (`{ ... }`) contains a top-level unconditional `throw <varName>` statement (not nested inside an
     * `if`/`when`/lambda, not preceded by a braceless control header or early `return`/`break`/`continue`, and not
     * throwing a member call like `throw e.wrapped()`).
     */
    private fun unconditionallyRethrows(body: String, varName: String): Boolean {
        if (varName == "_") return false
        val pattern = Regex("""^throw\s+${Regex.escape(varName)}(?!\s*[.?!(\[])(?:\b|$)""")
        var prevNonEmpty = ""
        for (stmt in topLevelStatements(body.substring(1, body.length - 1))) {
            if (pattern.containsMatchIn(stmt) && !isBracelessControlPrefix(prevNonEmpty)) return true
            if (EARLY_EXIT.containsMatchIn(stmt)) return false
            prevNonEmpty = stmt
        }
        return false
    }

    private fun topLevelStatements(inner: String): List<String> {
        val result = ArrayList<String>()
        var braceDepth = 0
        var parenDepth = 0
        var stmtStart = 0
        for (i in 0..inner.length) {
            val ch = if (i < inner.length) inner[i] else '\n'
            when {
                ch == '{' -> braceDepth++
                ch == '}' -> braceDepth--
                ch == '(' -> parenDepth++
                ch == ')' -> parenDepth--
                braceDepth == 0 && parenDepth == 0 && (ch == '\n' || ch == ';') -> {
                    inner.substring(stmtStart, i).trim().takeIf { it.isNotEmpty() }?.let(result::add)
                    stmtStart = i + 1
                }
            }
        }
        return result
    }

    private fun isBracelessControlPrefix(stmt: String): Boolean {
        if (stmt.isEmpty()) return false
        if (TRAILING_ELSE.containsMatchIn(stmt) || stmt.endsWith("->")) return true
        return CONTROL_HEADER.findAll(stmt).any { match ->
            val openParen = stmt.indexOf('(', match.range.first)
            openParen >= 0 && balanced(stmt, openParen, '(', ')') == stmt.lastIndex
        }
    }

    /** Walks backward across preceding `catch (...) { ... }` clauses on the same `try` for a rethrowing VME catch. */
    private fun hasPriorRethrowingVmeCatch(code: String, catchStart: Int): Boolean {
        var scan = catchStart
        while (true) {
            val previous = previousCatchClause(code, scan) ?: return false
            val vme = VME_PARAM.find(previous.header)
            if (vme != null && unconditionallyRethrows(previous.body, vme.groupValues[1])) {
                return true
            }
            scan = previous.catchStart
        }
    }

    private data class CatchClause(val catchStart: Int, val header: String, val body: String)

    private fun previousCatchClause(code: String, before: Int): CatchClause? {
        val closeBrace = skipWhitespaceBackward(code, before - 1)
        if (closeBrace < 0 || code[closeBrace] != '}') return null
        val openBrace = balancedBackward(code, closeBrace, '{', '}')
        if (openBrace < 0) return null
        val closeParen = skipWhitespaceBackward(code, openBrace - 1)
        if (closeParen < 0 || code[closeParen] != ')') return null
        val openParen = balancedBackward(code, closeParen, '(', ')')
        if (openParen < 0) return null
        val prefixStart = (openParen - 20).coerceAtLeast(0)
        val prefix = code.substring(prefixStart, openParen)
        val catchMatch = CATCH_TRAILER.find(prefix) ?: return null
        return CatchClause(
            catchStart = prefixStart + catchMatch.range.first,
            header = code.substring(openParen + 1, closeParen),
            body = code.substring(openBrace, closeBrace + 1),
        )
    }

    private fun skipWhitespace(code: String, from: Int): Int {
        var i = from
        while (i < code.length && code[i].isWhitespace()) i++
        return i
    }

    private fun skipWhitespaceBackward(code: String, from: Int): Int {
        var i = from
        while (i >= 0 && code[i].isWhitespace()) i--
        return i
    }

    private fun enclosingFunctions(code: String): List<String> {
        var current = "<top>"
        return code.lines().map { line ->
            FUNCTION.find(line)?.let { current = it.groupValues[1] }
            current
        }
    }

    private fun lineNumber(code: String, index: Int): Int {
        var line = 1
        for (i in 0 until index) {
            if (code[i] == '\n') line++
        }
        return line
    }

    private fun balanced(text: String, openIndex: Int, open: Char, close: Char): Int {
        var depth = 0
        for (i in openIndex until text.length) {
            when (text[i]) {
                open -> depth++
                close -> if (--depth == 0) return i
            }
        }
        return text.lastIndex
    }

    private fun balancedBackward(text: String, closeIndex: Int, open: Char, close: Char): Int {
        var depth = 0
        for (i in closeIndex downTo 0) {
            when (text[i]) {
                close -> depth++
                open -> if (--depth == 0) return i
            }
        }
        return -1
    }

    private fun kotlinMainSources(repositoryRoot: File, projects: List<WowProject>): List<Pair<String, String>> =
        projects.flatMap { project ->
            val root = File(File(repositoryRoot, project.dir), "src/main/kotlin")
            if (!root.isDirectory) {
                emptyList()
            } else {
                root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            }
        }.sortedBy { it.path }.map { file ->
            val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
            path to blankCommentsAndStrings(file.readText())
        }

    /** Blanks comments and string/char literals while preserving newlines so line numbers stay exact. */
    private fun blankCommentsAndStrings(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            i = when {
                source.startsWith("//", i) -> blankLineComment(source, i, out)
                source.startsWith("/*", i) -> blankBlockComment(source, i, out)
                source.startsWith("\"\"\"", i) -> blankRawString(source, i, out)
                source[i] == '"' -> blankQuoted(source, i, '"', out)
                source[i] == '\'' -> blankQuoted(source, i, '\'', out)
                else -> {
                    out.append(source[i])
                    i + 1
                }
            }
        }
        return out.toString()
    }

    private fun blankLineComment(source: String, start: Int, out: StringBuilder): Int {
        var i = start
        while (i < source.length && source[i] != '\n') {
            out.append(' ')
            i++
        }
        return i
    }

    private fun blankBlockComment(source: String, start: Int, out: StringBuilder): Int {
        var depth = 1
        out.append("  ")
        var i = start + 2
        while (i < source.length && depth > 0) {
            when {
                source.startsWith("/*", i) -> {
                    depth++
                    out.append("  ")
                    i += 2
                }
                source.startsWith("*/", i) -> {
                    depth--
                    out.append("  ")
                    i += 2
                }
                else -> {
                    out.append(if (source[i] == '\n') '\n' else ' ')
                    i++
                }
            }
        }
        return i
    }

    private fun blankRawString(source: String, start: Int, out: StringBuilder): Int {
        out.append("   ")
        var i = start + 3
        while (i < source.length && !source.startsWith("\"\"\"", i)) {
            out.append(if (source[i] == '\n') '\n' else ' ')
            i++
        }
        if (i < source.length) {
            out.append("   ")
            i += 3
        }
        return i
    }

    private fun blankQuoted(source: String, start: Int, quote: Char, out: StringBuilder): Int {
        out.append(' ')
        var i = start + 1
        while (i < source.length && source[i] != quote) {
            if (source[i] == '\\' && i + 1 < source.length) {
                out.append("  ")
                i += 2
            } else {
                out.append(if (source[i] == '\n') '\n' else ' ')
                i++
            }
        }
        if (i < source.length) {
            out.append(' ')
            i++
        }
        return i
    }
}
