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

/**
 * Judges one `catch` body for [LogOnlyCatchRules] by following its paths: the body is parsed into statements
 * ([CatchBodyParser]) and every way through its `if`/`when` branches is walked, so that a branch is judged by what it
 * does itself, not by what another branch or a later statement does.
 *
 * @param loggerPattern matches a statement that logs, at its start.
 * @param caughtName the name of the caught exception (`_` when unnamed).
 * @param broad whether an outage may arrive as the caught type ([LogOnlyCatchRules.isBroad]).
 */
internal class CatchBodyJudge(
    private val loggerPattern: Regex,
    private val caughtName: String,
    private val broad: Boolean,
) {
    /** How a path leaves the statements walked so far. */
    private enum class End { FALLS_THROUGH, THROWS, EXITS }

    /**
     * What one path through the body did with the failure.
     *
     * @param recorded it did something other than logging, or answered something other than a neutral value.
     * @param logged it logged.
     * @param filtered it was chosen by a condition on the caught exception itself.
     * @param branched it left the body, or gave its neutral value, from within a branch.
     * @param neutral its value is a neutral fallback (`null`, `false`, `emptyList()`, ...).
     * @param end how it leaves the statements walked so far.
     */
    private data class Path(
        val recorded: Boolean = false,
        val logged: Boolean = false,
        val filtered: Boolean = false,
        val branched: Boolean = false,
        val neutral: Boolean = false,
        val end: End = End.FALLS_THROUGH,
    ) {
        fun then(next: Path): Path = Path(
            recorded = recorded || next.recorded,
            logged = logged || next.logged,
            filtered = filtered || next.filtered,
            branched = branched || next.branched,
            neutral = next.neutral,
            end = next.end,
        )
    }

    private var exceptionNames: Set<String> = emptySet()
    private var fatalNames: Set<String> = emptySet()

    /** Whether the failure goes nowhere but the log, or nowhere at all, on a way through [body]. */
    fun isLogOnlyOrSilent(body: String): Boolean {
        val statements = CatchBodyParser(loggerPattern).parse(body)
        collectDerivedNames(statements)
        val paths = walk(statements)
        val rethrows = paths.any { it.end == End.THROWS }
        val open = paths.filter { it.end != End.THROWS }
        val silent = open.filterNot { it.recorded }
        // Any path that logs without recording or throwing is log-only, even when another branch records.
        if (silent.any { it.logged }) return true
        return silent.size == open.size && silent.any { isUnrecorded(it, rethrows) }
    }

    /**
     * Whether a path that recorded nothing counts as swallowing. `if (!e.isDuplicateKey()) throw e` picks one expected
     * condition out of the store's failures and rethrows the rest, so that its other side needs no record; a neutral
     * answer to a narrow type (`NumberFormatException`, ...) is a parser's "no", not a lost failure.
     */
    private fun isUnrecorded(path: Path, rethrows: Boolean): Boolean = when {
        path.logged -> true
        path.filtered && rethrows -> false
        path.neutral -> broad
        else -> true
    }

    /** Follows `val code = e.code`, so that `if (code != EXISTS) throw e` is still a condition on the exception. */
    private fun collectDerivedNames(statements: List<CatchStatement>) {
        val derived = linkedSetOf(caughtName)
        val fatal = LinkedHashSet<String>()
        fun visit(all: List<CatchStatement>) {
            for (statement in all) {
                when (statement) {
                    is CatchStatement.Binding -> when {
                        FATAL_LOOKUP.containsMatchIn(statement.value) -> fatal += statement.name
                        mentions(statement.value, derived) -> derived += statement.name
                    }
                    is CatchStatement.Branches -> statement.arms.forEach { visit(it.body) }
                    else -> Unit
                }
            }
        }
        visit(statements)
        exceptionNames = derived
        fatalNames = fatal
    }

    private fun mentions(text: String, names: Set<String>): Boolean =
        IDENTIFIER.findAll(text).any { it.value in names }

    private fun walk(statements: List<CatchStatement>): Set<Path> {
        var paths = setOf(Path())
        for (i in statements.indices) {
            val next = outcomes(statements[i], isFinal = i == statements.lastIndex)
            paths = paths.flatMapTo(LinkedHashSet()) { path ->
                if (path.end == End.FALLS_THROUGH) next.map(path::then) else listOf(path)
            }
        }
        return paths
    }

    private fun outcomes(statement: CatchStatement, isFinal: Boolean): Set<Path> = when (statement) {
        CatchStatement.Throw -> setOf(Path(end = End.THROWS))
        CatchStatement.Log -> setOf(Path(logged = true))
        CatchStatement.Guard -> setOf(Path())
        is CatchStatement.Binding -> setOf(Path(recorded = RECORDING_CALL.containsMatchIn(statement.value)))
        is CatchStatement.Value -> setOf(valuePath(statement.text, isFinal))
        is CatchStatement.Exit -> walk(statement.value).mapTo(LinkedHashSet()) { path ->
            if (path.end == End.THROWS) path else path.copy(end = End.EXITS)
        }
        is CatchStatement.Branches -> branchOutcomes(statement)
    }

    private fun valuePath(text: String, isFinal: Boolean): Path = when {
        NEUTRAL_VALUE.matches(text) -> Path(neutral = text != "Unit")
        BOOLEAN_FLAG_ASSIGN.matches(text) -> Path()
        isFinal -> Path(recorded = true)
        NON_BOOL_ASSIGN.containsMatchIn(text) || mentions(text, exceptionNames) ||
            RECORDING_STATEMENT.containsMatchIn(text) -> Path(recorded = true)
        else -> Path()
    }

    private fun branchOutcomes(branches: CatchStatement.Branches): Set<Path> {
        val result = LinkedHashSet<Path>()
        val arms = branches.arms.filterNot { arm ->
            isGuardCondition(arm.condition) && walk(arm.body).all { it.end == End.THROWS }
        }
        val onException = arms.any { isNarrowFilter(it.condition) }
        for (arm in arms) {
            walk(arm.body).mapTo(result) { path ->
                path.copy(
                    filtered = path.filtered || onException,
                    branched = path.branched || path.end == End.EXITS || path.neutral,
                )
            }
        }
        if (!branches.exhaustive || arms.isEmpty()) result += Path(filtered = onException)
        return result
    }

    /**
     * Whether [condition] narrows the caught exception to a specific expected case rather than testing a broad outage
     * type (`e is StorageUnavailableException`).
     */
    private fun isNarrowFilter(condition: String?): Boolean {
        if (condition == null || !mentions(condition, exceptionNames)) return false
        val parts = splitTopLevel(condition, "&&").map { it.trim() }.filter { mentions(it, exceptionNames) }
        return parts.any { part -> !isBroadTypeTest(part) }
    }

    private fun isBroadTypeTest(part: String): Boolean {
        val match = TYPE_TEST.matchEntire(part) ?: return false
        return LogOnlyCatchRules.isBroad(match.groupValues[1])
    }

    /**
     * Whether [condition] lets only a fatal error or a cancellation through. Rethrowing those says nothing about the
     * failures that remain, so such an arm never excuses the catch.
     */
    private fun isGuardCondition(condition: String?): Boolean {
        if (condition == null) return false
        return splitTopLevel(condition, "||").flatMap { splitTopLevel(it, ",") }.all { alternative ->
            splitTopLevel(alternative, "&&").any { part ->
                val bare = part.trim()
                !bare.startsWith("!") && (GUARD_CONDITION.containsMatchIn(bare) || isFatalNameCheck(bare))
            }
        }
    }

    private fun isFatalNameCheck(part: String): Boolean =
        NOT_NULL_CHECK.matchEntire(part)?.let { it.groupValues[1] in fatalNames } ?: false

    private fun splitTopLevel(text: String, separator: String): List<String> {
        val parts = ArrayList<String>()
        var depth = 0
        var start = 0
        var i = 0
        while (i < text.length) {
            when {
                text[i] in "([{" -> depth++
                text[i] in ")]}" -> depth--
                depth == 0 && text.startsWith(separator, i) -> {
                    parts += text.substring(start, i)
                    start = i + separator.length
                    i = start - 1
                }
            }
            i++
        }
        parts += text.substring(start)
        return parts
    }

    private companion object {
        private val IDENTIFIER = Regex("""\b[A-Za-z_]\w*\b""")
        private val FATAL_LOOKUP = Regex("""\bfatalIn\s*\(""")
        private val NOT_NULL_CHECK = Regex("""(\w+)\s*!=\s*null""")
        private val BOOLEAN_FLAG_ASSIGN = Regex("""(?:this\s*\.\s*)?\w+\s*=\s*(?:true|false)""")
        private val NON_BOOL_ASSIGN = Regex("""(?:this\s*\.\s*)?\w+(?:\s*\[[^\]]+])?\s*(?:\+=|=(?!=))""")
        private val TYPE_TEST = Regex("""\(?\s*\w+\s+!?\s*is\s+(?:[\w.]+\.)?(\w+)\s*\)?""")
        private val GUARD_CONDITION = Regex(
            """\bisFatal\s*\(|\bfatalIn\s*\([^)]*\)\s*!=\s*null|""" +
                """(?<!!)\bis\s+(?:(?:[\w.]+\.)?(?:CancellationException|InterruptedException)|Error|VirtualMachineError)\b""",
        )

        /** A bound value is computed for the log unless it comes from a call that itself records or acts. */
        private val RECORDING_CALL = Regex(
            """\b(?!\w*Of\s*\()(?:record|park|refuse|fail|backOff|complete|increment|decrement|send|write|save|delete|""" +
                """remove|close|cancel|put|add|set)(?:[A-Z]\w*)?\s*[({]""",
        )

        /**
         * Non-final statements that record or propagate a failure even without mentioning the exception variable
         * (e.g., incrementing a failure counter, closing/cancelling a resource, or marking a failure state).
         */
        private val RECORDING_STATEMENT = Regex(
            """\b(?!\w*Of\s*\()(?:record|park|refuse|fail|backOff|complete|increment|decrement|addAndGet|""" +
                """incrementAndGet|send|write|save|close|cancel|shutdown|stop|abort|mark|report|notify|signal|emit)""" +
                """(?:[A-Z]\w*)?\s*[({]""",
        )
        private val NEUTRAL_VALUE = Regex(
            """null|false|true|Unit|0L?|Observation\.NONE|""" +
                """(?:emptyList|emptySet|emptyMap|emptyFlow|emptySequence|listOf|setOf|mapOf|flowOf|sequenceOf)""" +
                """(?:<.*>)?\s*\(\s*\)""",
        )
    }
}

/** A statement of a `catch` body, as far as [CatchBodyJudge] tells them apart. */
internal sealed interface CatchStatement {
    data object Throw : CatchStatement

    data object Log : CatchStatement

    /** Lets fatal errors and cancellations pass and does nothing with any other failure. */
    data object Guard : CatchStatement

    /** `val name = value`. */
    data class Binding(val name: String, val value: String) : CatchStatement

    /** `return`, `break` or `continue`, with what it answers. */
    data class Exit(val value: List<CatchStatement>) : CatchStatement

    /** An `if` or a `when`; [exhaustive] when it has an `else`. */
    data class Branches(val arms: List<Arm>, val exhaustive: Boolean) : CatchStatement

    /** Any other expression. */
    data class Value(val text: String) : CatchStatement

    /** One branch; [condition] is null for `else`. */
    data class Arm(val condition: String?, val body: List<CatchStatement>)
}
