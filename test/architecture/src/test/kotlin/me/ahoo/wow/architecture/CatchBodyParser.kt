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

import me.ahoo.wow.architecture.SourceLexer.balanced
import me.ahoo.wow.architecture.SourceLexer.skipWhitespace
import me.ahoo.wow.architecture.SourceLexer.statementEnd

/**
 * Parses the body of a `catch` into [CatchStatement]s, from source whose comments and string contents are blanked
 * ([SourceLexer.restoreQuotes]). It knows the statements that decide where a failure goes; anything else is a
 * [CatchStatement.Value].
 */
internal class CatchBodyParser(private val loggerPattern: Regex) {
    fun parse(body: String): List<CatchStatement> = statementTexts(body).map(::parseStatement)

    /** The top-level statements of [body], each with the lines it continues on. */
    private fun statementTexts(body: String): List<String> {
        val result = ArrayList<String>()
        var start = 0
        while (start < body.length) {
            val end = statementEnd(body, start)
            body.substring(start, end).trim().takeIf { it.isNotEmpty() }?.let(result::add)
            start = end + 1
        }
        return result
    }

    private fun parseStatement(text: String): CatchStatement = when {
        loggerPattern.matchesAt(text, 0) -> CatchStatement.Log
        THROW.matchesAt(text, 0) -> CatchStatement.Throw
        GUARD_CALL.matches(text) -> CatchStatement.Guard
        else -> parseExit(text)
            ?: parseBinding(text)
            ?: parseIf(text)
            ?: parseLoop(text)
            ?: parseWhen(text)
            ?: parseScopeCall(text)
            ?: CatchStatement.Value(text)
    }

    private fun parseExit(text: String): CatchStatement? {
        val keyword = EXIT.matchAt(text, 0) ?: return null
        return CatchStatement.Exit(parse(text.substring(keyword.range.last + 1)))
    }

    private fun parseBinding(text: String): CatchStatement? =
        LOCAL_VAL.matchAt(text, 0)?.let { CatchStatement.Binding(it.groupValues[1], text.substring(it.range.last + 1)) }

    private fun parseIf(text: String): CatchStatement? {
        val header = IF_HEADER.matchAt(text, 0) ?: return null
        val closeParen = balanced(text, header.range.last, '(', ')')
        val condition = text.substring(header.range.last + 1, closeParen)
        val (thenBody, rest) = splitBranch(text.substring(closeParen + 1), untilElse = true)
        val otherwise = ELSE.matchAt(rest.trimStart(), 0)?.let { rest.trimStart().substring(it.range.last + 1) }
        val arms = ArrayList<CatchStatement.Arm>()
        arms += CatchStatement.Arm(condition, parse(thenBody))
        if (otherwise != null) arms += CatchStatement.Arm(null, parse(splitBranch(otherwise, untilElse = false).first))
        return CatchStatement.Branches(arms, exhaustive = otherwise != null)
    }

    private fun parseLoop(text: String): CatchStatement? {
        val header = LOOP_HEADER.matchAt(text, 0) ?: return null
        val closeParen = balanced(text, header.range.last, '(', ')')
        val body = parse(splitBranch(text.substring(closeParen + 1), untilElse = false).first)
        val arm = CatchStatement.Arm(text.substring(header.range.last + 1, closeParen), body)
        return CatchStatement.Branches(listOf(arm), exhaustive = false)
    }

    /** The body of a branch, without its braces, and what follows it. */
    private fun splitBranch(text: String, untilElse: Boolean): Pair<String, String> {
        val branch = text.trim()
        if (branch.startsWith("{")) {
            val close = balanced(branch, 0, '{', '}')
            return branch.substring(1, close) to branch.substring(close + 1)
        }
        val end = if (untilElse) topLevelIndex(branch) { ELSE.matchesAt(branch, it) } else -1
        return if (end < 0) branch to "" else branch.substring(0, end) to branch.substring(end)
    }

    private fun parseWhen(text: String): CatchStatement? {
        val header = WHEN_HEADER.matchAt(text, 0) ?: return null
        var open = skipWhitespace(text, header.range.last + 1)
        var subject = ""
        if (open < text.length && text[open] == '(') {
            val closeParen = balanced(text, open, '(', ')')
            subject = text.substring(open + 1, closeParen)
            open = skipWhitespace(text, closeParen + 1)
        }
        if (open >= text.length || text[open] != '{') return null
        val arms = parseArms(text.substring(open + 1, balanced(text, open, '{', '}')), subject)
        return CatchStatement.Branches(arms, exhaustive = arms.any { it.condition == null })
    }

    private fun parseArms(branches: String, subject: String): List<CatchStatement.Arm> =
        statementTexts(branches).mapNotNull { branch ->
            val arrow = topLevelIndex(branch) { branch.startsWith("->", it) }
            if (arrow < 0) return@mapNotNull null
            val condition = branch.substring(0, arrow).trim()
            val body = splitBranch(branch.substring(arrow + 2), untilElse = false).first
            CatchStatement.Arm(
                condition = if (condition == "else") null else "$condition ${if (subject.isEmpty()) "" else "&& ($subject)"}",
                body = parse(body),
            )
        }

    /**
     * `x?.let { ... }` and the like, when nothing in the lambda but its statements can act: a logger call inside one is
     * still only a logger call. `also` and `apply` answer their receiver, the others the lambda's last expression.
     */
    private fun parseScopeCall(text: String): CatchStatement? {
        val open = topLevelIndex(text) { text[it] == '{' && balanced(text, it, '{', '}') == text.lastIndex }
        if (open < 0) return null
        val head = SCOPE_CALL.matchEntire(text.substring(0, open)) ?: return null
        val inner = text.substring(open + 1, text.lastIndex)
        val body = parse(LAMBDA_PARAMETER.matchAt(inner, 0)?.let { inner.substring(it.range.last + 1) } ?: inner)
        val nullable = head.groupValues[1].trimEnd().endsWith("?")
        val receiver = head.groupValues[1].trimEnd().removeSuffix("?")
        if (head.groupValues[2] == "also" || head.groupValues[2] == "apply") {
            return CatchStatement.Branches(
                listOf(CatchStatement.Arm(null, body + parse(receiver))),
                exhaustive = !nullable,
            )
        }
        return CatchStatement.Branches(listOf(CatchStatement.Arm(receiver, body)), exhaustive = !nullable)
    }

    private inline fun topLevelIndex(text: String, found: (Int) -> Boolean): Int {
        var depth = 0
        for (i in text.indices) {
            if (depth == 0 && found(i)) return i
            if (text[i] in "([{") depth++
            if (text[i] in ")]}") depth--
        }
        return -1
    }

    private companion object {
        private val THROW = Regex("""throw\b""")
        private val EXIT = Regex("""(?:return|break|continue)\b(?:@\w+)?""")
        private val LOCAL_VAL = Regex("""va[lr]\s+(\w+)\s*(?::[^=]+)?=(?!=)""")
        private val IF_HEADER = Regex("""if\s*\(""")
        private val LOOP_HEADER = Regex("""(?:for|while)\s*\(""")
        private val WHEN_HEADER = Regex("""when\b""")
        private val ELSE = Regex("""(?<!\w)else\b""")
        private val SCOPE_CALL = Regex("""(.*)\.\s*(let|run|also|apply)\s*""", RegexOption.DOT_MATCHES_ALL)
        private val LAMBDA_PARAMETER = Regex("""\s*\w+\s*->""")

        /**
         * Calls that let a fatal error or the caller's cancellation pass and do nothing with any other failure;
         * `NodeFatals.recordIfFatal` records fatal errors alone.
         */
        private val GUARD_CALL = Regex(
            """(?:[\w.]+\.)?fatalIn\s*\([^)]*\)\s*\?\.\s*(?:let|also)\s*\{\s*(?:\w+\s*->\s*)?throw\s+\w+\s*\}|""" +
                """(?:[\w.]+\.)?(?:rethrow(?:If)?Fatal|recordIfFatal)\s*\([^)]*\)|""" +
                """(?:[\w.]+(?:\(\s*\))?\s*\.\s*)*ensureActive\s*\(\s*\)""",
        )
    }
}
