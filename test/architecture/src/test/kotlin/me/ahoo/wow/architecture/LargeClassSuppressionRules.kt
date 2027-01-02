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
 * Requires every `@Suppress("LargeClass")` in production Kotlin sources to carry an adjacent
 * `// LargeClass: one-lock|one-grammar|one-table — <reason>` rationale comment: on the line of its `"LargeClass"`, or
 * alone on the last non-blank line before that.
 */
object LargeClassSuppressionRules {
    /** The folders the walk does not enter, as in [DesignIdRule]: build output, dependencies and tool state. */
    private val UNWALKED = setOf("build", "dist", "node_modules", ".git", ".gradle", ".idea", ".claude", ".kotlin")

    /** Kotlin compiles the `.kt` files under `src/main/java` too. */
    private val MAIN_SOURCE = Regex("""(?:^|/)src/main/.+\.kt$""")

    /** The design records, and the 9.x sources the migration skill's evals start from. */
    private val EXCLUDED = listOf("documentation/designs/", "skills/wow-migrate/evals/")

    /** What comes before the name of an annotation, or before the `[` of a list of them: `@`, `@file:`. */
    private val ANNOTATION_START = Regex("""@\s*(?:\w+\s*:\s*)?""")

    /** The name of an annotation, up to the `(` of its arguments. */
    private val ANNOTATION_CALL = Regex("""(\w+(?:\s*\.\s*\w+)*)\s*\(""")
    private val SUPPRESS = Regex("""(?:kotlin\s*\.\s*)?Suppress""")

    /** A string literal, `"..."` or raw; its content is the one group that matched. */
    private val LITERAL = Regex("""(?s)"(?!"")((?:\\.|[^"\\\n])*)"|"{3}(.*?)"{3}(?!")""")
    private val RATIONALE = Regex("""^// LargeClass: (?:one-lock|one-grammar|one-table) — \S.*""")

    private class Site(val location: String, val explained: Boolean)

    /** Every suppression of `LargeClass`, as `path:line`. */
    fun sites(repositoryRoot: File): List<String> = suppressions(repositoryRoot).map { it.location }

    /** The [sites] without a valid rationale, each with what it must carry. */
    fun violations(repositoryRoot: File): List<String> =
        suppressions(repositoryRoot).filterNot { it.explained }.map {
            "${it.location}: @Suppress(\"LargeClass\") requires " +
                "'// LargeClass: one-lock|one-grammar|one-table — <reason>'"
        }

    /** How many sources the rule reads: with none of them it would hold whatever they say. */
    fun scannedFileCount(repositoryRoot: File): Int = sources(repositoryRoot).size

    /** Every production source by its path, wherever its project lives: some are no subproject of the root build. */
    private fun sources(repositoryRoot: File): List<Pair<String, File>> =
        repositoryRoot.walkTopDown()
            .onEnter { it == repositoryRoot || it.name !in UNWALKED }
            .filter { it.isFile }
            .map { it.relativeTo(repositoryRoot).invariantSeparatorsPath to it }
            .filter { (path, _) -> MAIN_SOURCE.containsMatchIn(path) && EXCLUDED.none { path.startsWith(it) } }
            .sortedBy { (path, _) -> path }
            .toList()

    private fun suppressions(repositoryRoot: File): List<Site> =
        sources(repositoryRoot)
            .map { (path, file) -> path to file.readText() }
            .filter { (_, raw) -> "LargeClass" in raw }
            .flatMap { (path, raw) -> suppressionsIn(path, Source(raw)) }

    private fun suppressionsIn(path: String, source: Source): List<Site> =
        suppressArguments(source.code).flatMap { largeClassLiterals(source.commentless, it) }.map { index ->
            val line = SourceLexer.lineNumber(source.commentless, index)
            val adjacent = listOfNotNull(source.lines[line - 1], source.commentBefore(line))
            Site("$path:$line", adjacent.any { RATIONALE.matches(source.lineComment(it)) })
        }

    /** The argument list, with its parentheses, of each `Suppress` annotation: one of its own or one in `@[...]`. */
    private fun suppressArguments(code: String): List<IntRange> =
        ANNOTATION_START.findAll(code).flatMap { annotation ->
            val start = annotation.range.last + 1
            val calls = if (code.getOrNull(start) == '[') {
                callsIn(code, start..SourceLexer.balanced(code, start, '[', ']'))
            } else {
                listOfNotNull(ANNOTATION_CALL.matchAt(code, start))
            }
            calls.filter { SUPPRESS.matches(it.groupValues[1]) }.map { argumentsOf(code, it) }
        }.toList()

    /** The annotations with arguments in the bracketed [list]; what stands in their arguments is none of them. */
    private fun callsIn(code: String, list: IntRange): List<MatchResult> =
        generateSequence(ANNOTATION_CALL.find(code, list.first)) { call ->
            ANNOTATION_CALL.find(code, argumentsOf(code, call).last)
        }.takeWhile { it.range.last < list.last }.toList()

    private fun argumentsOf(code: String, call: MatchResult): IntRange =
        call.range.last..SourceLexer.balanced(code, call.range.last, '(', ')')

    /** Where each `"LargeClass"` among the [arguments] starts. */
    private fun largeClassLiterals(commentless: String, arguments: IntRange): List<Int> =
        LITERAL.findAll(commentless, arguments.first)
            .takeWhile { it.range.last < arguments.last }
            .filter { literal -> literal.groupValues.drop(1).any { it == "LargeClass" } }
            .map { it.range.first }
            .toList()

    /** A source as written ([raw]), and with its comments, or its comments and its literals, blanked in place. */
    private class Source(private val raw: String) {
        val code: String = SourceLexer.blankCommentsAndStringsPreserveLines(raw)
        val commentless: String = SourceLexer.stripCommentsPreserveLines(raw)

        /** Where each line is in the text, its line break aside. */
        val lines: List<IntRange> = buildList {
            var start = 0
            raw.split('\n').forEach { line ->
                add(start until start + line.length)
                start += line.length + 1
            }
        }

        /** The last non-blank line before the line [number], counted from 1, when it has no code. */
        fun commentBefore(number: Int): IntRange? = lines.take(number - 1)
            .lastOrNull { raw.substring(it).isNotBlank() }
            ?.takeIf { commentless.substring(it).isBlank() }

        /** The `//` comment that ends [line], or nothing; a `//` in a literal or in another comment starts none. */
        fun lineComment(line: IntRange): String =
            line.firstOrNull { raw.startsWith("//", it) && commentless[it] == ' ' && !isInComment(it) }
                ?.let { raw.substring(it, line.last + 1).trimEnd() }
                .orEmpty()

        /** Whether a comment is still open just before [index]: what would stand there is blanked. */
        private fun isInComment(index: Int): Boolean =
            !SourceLexer.stripCommentsPreserveLines(raw.take(index) + "x").endsWith('x')
    }
}
