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
 * - a `catch (e: Throwable)` passes if it rethrows `e`, names `Fatals` or `NodeFatals`, has an earlier rethrowing
 *   `catch (…: VirtualMachineError)` clause on the same `try`, or is explicitly listed in [ALLOWED_CATCHES] with a
 *   reason;
 * - an `onErrorResume` passes if it narrows by exception type (`onErrorResume(SomeType::class.java)`), names `Fatals`
 *   or `NodeFatals` in its handler, or is explicitly listed in [ALLOWED_ON_ERROR_RESUME] with a reason.
 */
object BroadCatchRules {
    val PROJECTS: List<WowProject> = ArchitectureRules.MODULES + ArchitectureRules.PLATFORM_SERVERS

    private val FUNCTION = Regex(
        """^\s*(?:(?:private|internal|public|protected|override|suspend|inline|operator|tailrec)\s+)*fun\s+""" +
            """(?:<[^>]*>\s*)?(?:[\w.<>,\s?*]+\.)?(\w+)\s*\(""",
    )
    private val CATCH_KEYWORD = Regex("""\bcatch\s*\(""")
    private val THROWABLE_PARAM = Regex("""(\w+)\s*:\s*(?:kotlin\.)?Throwable\b""")
    private val VME_PARAM = Regex("""(\w+)\s*:\s*(?:java\.lang\.)?VirtualMachineError\b""")
    private val CATCH_TRAILER = Regex("""\bcatch\s*$""")
    private val FATALS_REF = Regex("""\b(?:Fatals|NodeFatals)\b""")
    private val ON_ERROR_RESUME = Regex("""\bonErrorResume\b""")

    /**
     * Broad `catch (…: Throwable)` sites whose fatal handling happens via a callee, a caller-facing future/outcome,
     * suppression onto a rethrown failure, a test helper, or a slice scheduled to remove them.
     */
    val ALLOWED_CATCHES: Map<Pair<String, String>, String> = mapOf(
        ("backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/PostgresConnections.kt" to "suppressCleanup") to
            "attaches secondary cleanup failure via addSuppressed and returns the failure for the caller to rethrow",
        ("core/spi/src/main/kotlin/me/ahoo/wow/spi/Closing.kt" to "inReverse") to
            "accumulates close failures via addSuppressed and rethrows the primary failure at exit",
        ("core/spi/src/main/kotlin/me/ahoo/wow/spi/Closing.kt" to "onFailure") to
            "attaches close failure as suppressed onto the outer failure which is immediately rethrown",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/Appends.kt" to "append") to
            "delegates to unknownOf which checks Fatals.isFatal and rethrows fatal errors",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/AttemptWatch.kt" to "isolatedFailure") to
            "returns failureOf which surfaces Fatals.fatalIn first for its caller",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/AttemptWatch.kt" to "watched") to
            "calls slot.ended(failure) which checks Fatals.isFatal and throws fatal errors immediately",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/BoundedEventLog.kt" to "drain") to
            "boxes thrown instance in Outcome.Thrown to preserve identity across coroutineScope and unwraps/rethrows",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/BoundedEventLog.kt" to "launchReader") to
            "sends thrown instance across channel to preserve identity without stack-trace copying and rethrows",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/BoundedEventLog.kt" to "bounded") to
            "boxes thrown instance in Outcome.Thrown across withTimeoutOrNull and immediately rethrows via unwrap()",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/Kernel.kt" to "runAdmitted") to
            "delegates to requests.loadFailed/failed which check Fatals.isFatal and rethrow fatal errors",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/KernelBatch.kt" to "decided") to
            "calls statically imported Fatals.isFatal and abandons/rethrows on fatal errors",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/KernelBatch.kt" to "appendedOf") to
            "delegates to appends.unknownOf which checks Fatals.isFatal and rethrows fatal errors",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/RequestCheck.kt" to "lookUp") to
            "delegates to unknownLookup which checks Fatals.isFatal and rethrows fatal errors",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/RequestCheck.kt" to "beforeDeciding") to
            "delegates to unknownLookup which checks Fatals.isFatal and rethrows fatal errors",
        ("core/kernel/src/main/kotlin/me/ahoo/wow/kernel/RequestCheck.kt" to "decisive") to
            "delegates to unknown which checks Fatals.isFatal and rethrows fatal errors",
        ("core/runtime/src/main/kotlin/me/ahoo/wow/runtime/health/NodeFatals.kt" to "quietly") to
            "best-effort logging/observer/listener dispatch after the node is already recorded fatal",
        ("core/runtime/src/main/kotlin/me/ahoo/wow/runtime/log/PartitionAppendQueue.kt" to "commitAll") to
            "completes every waiting caller's CompletableDeferred exceptionally so each caller observes the fatal",
        ("core/runtime/src/main/kotlin/me/ahoo/wow/runtime/sink/SinkWrites.kt" to "writeBatch") to
            "delegates to handleBatchFailure which checks NodeFatals.isFatal and delivers Written.failure to " +
            "SinkSubscription.writeRun, which rethrows into AggregateLanes -> NodeFatals.record",
        ("core/runtime/src/main/kotlin/me/ahoo/wow/runtime/sink/SinkWrites.kt" to "recordByRecord") to
            "immediately returns Written(index, own) to SinkSubscription.writeRun, which checks NodeFatals.isFatal " +
            "and rethrows into AggregateLanes -> NodeFatals.record",
        ("edge/client/src/main/kotlin/me/ahoo/wow/client/HttpTransport.kt" to "withRetries") to
            "delegates to OpenOutcome.endedBy which checks Fatals.isFatal and rethrows fatal errors",
        ("edge/http/src/main/kotlin/me/ahoo/wow/http/bff/FederatedDatasetBff.kt" to "relay") to
            "removed by M3-B",
        ("edge/http/src/main/kotlin/me/ahoo/wow/http/internal/ClusterTransport.kt" to "open") to
            "removed by M3-B",
        ("edge/http/src/main/kotlin/me/ahoo/wow/http/internal/ClusterTransport.kt" to "post") to
            "removed by M3-B",
        ("migration/migrate-data/src/main/kotlin/me/ahoo/wow/migrate/Blocking.kt" to "blockingUse") to
            "attaches close failure via addSuppressed onto the outer failure which is immediately rethrown",
        ("query/query-tck/src/main/kotlin/me/ahoo/wow/query/tck/Divergences.kt" to "standard") to
            "TCK test assertion helper converting known backend divergences into JUnit assumption aborts",
        ("test/test-spring-boot/src/main/kotlin/me/ahoo/wow/test/server/AssertRejected.kt" to "assertRejected") to
            "test-kit assertion helper capturing any thrown error to fail the test with AssertionError",
    )

    /** Untyped `onErrorResume` sites scheduled to be fixed or explicitly justified. */
    val ALLOWED_ON_ERROR_RESUME: Map<Pair<String, String>, String> = mapOf(
        (
            "platform/console-relay/src/main/kotlin/me/ahoo/wow/platform/console/ConsoleViewStoreRoutes.kt" to
                "sendUpstream"
            ) to "removed by M3-B",
    )

    /** Every broad `catch (…: Throwable)` that does not pass the guard (excluding [ALLOWED_CATCHES] unless [listedToo]). */
    fun unlistedCatches(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
        listedToo: Boolean = false,
    ): List<String> = kotlinMainSources(repositoryRoot, projects).flatMap { (path, code) ->
        val fnByLine = enclosingFunctions(code)
        CATCH_KEYWORD.findAll(code).mapNotNull { match ->
            val openParen = code.indexOf('(', match.range.first)
            val closeParen = balanced(code, openParen, '(', ')')
            val header = code.substring(openParen + 1, closeParen)
            val param = THROWABLE_PARAM.find(header) ?: return@mapNotNull null
            val varName = param.groupValues[1]
            val openBrace = code.indexOf('{', closeParen)
            if (openBrace < 0) return@mapNotNull null
            val closeBrace = balanced(code, openBrace, '{', '}')
            val body = code.substring(openBrace, closeBrace + 1)
            val guarded = rethrowsVar(body, varName) ||
                FATALS_REF.containsMatchIn(body) ||
                hasPriorRethrowingVmeCatch(code, match.range.first)
            if (guarded) return@mapNotNull null
            val line = lineNumber(code, match.range.first)
            val fn = fnByLine[line - 1]
            if (!listedToo && (path to fn) in ALLOWED_CATCHES) null else "$path:$line: $fn"
        }.toList()
    }

    /** Every untyped `onErrorResume` without a fatal check (excluding [ALLOWED_ON_ERROR_RESUME] unless [listedToo]). */
    fun unlistedOnErrorResume(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
        listedToo: Boolean = false,
    ): List<String> = kotlinMainSources(repositoryRoot, projects).flatMap { (path, code) ->
        val fnByLine = enclosingFunctions(code)
        ON_ERROR_RESUME.findAll(code).mapNotNull { match ->
            if (isGuardedOnErrorResume(code, match.range.last + 1)) return@mapNotNull null
            val line = lineNumber(code, match.range.first)
            val fn = fnByLine[line - 1]
            if (!listedToo && (path to fn) in ALLOWED_ON_ERROR_RESUME) null else "$path:$line: $fn"
        }.toList()
    }

    private fun isGuardedOnErrorResume(code: String, start: Int): Boolean {
        var cursor = skipWhitespace(code, start)
        if (cursor < code.length && code[cursor] == '(') {
            val closeParen = balanced(code, cursor, '(', ')')
            val args = code.substring(cursor + 1, closeParen)
            if ("::class" in args || "Class" in args || FATALS_REF.containsMatchIn(args)) {
                return true
            }
            cursor = skipWhitespace(code, closeParen + 1)
        }
        if (cursor < code.length && code[cursor] == '{') {
            val closeBrace = balanced(code, cursor, '{', '}')
            return FATALS_REF.containsMatchIn(code.substring(cursor, closeBrace + 1))
        }
        return false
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

    private fun rethrowsVar(body: String, varName: String): Boolean =
        varName != "_" && Regex("""\bthrow\s+${Regex.escape(varName)}\b""").containsMatchIn(body)

    /** Walks backward across preceding `catch (...) { ... }` clauses on the same `try` for a rethrowing VME catch. */
    private fun hasPriorRethrowingVmeCatch(code: String, catchStart: Int): Boolean {
        var scan = catchStart
        while (true) {
            val previous = previousCatchClause(code, scan) ?: return false
            val vme = VME_PARAM.find(previous.header)
            if (vme != null && rethrowsVar(previous.body, vme.groupValues[1])) {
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
        val prefix = code.substring((openParen - 20).coerceAtLeast(0), openParen)
        if (!CATCH_TRAILER.containsMatchIn(prefix)) return null
        return CatchClause(
            catchStart = openParen - "catch".length,
            header = code.substring(openParen + 1, closeParen),
            body = code.substring(openBrace, closeBrace + 1),
        )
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
