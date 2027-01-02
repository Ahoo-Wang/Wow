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
 * `// LargeClass: one-lock|one-grammar|one-table — <reason>` rationale comment: on a line the annotation starts or ends
 * on, or alone on the last non-blank line before it.
 */
object LargeClassSuppressionRules {
    val PROJECTS: List<WowProject> = ArchitectureRules.WOW_PROJECTS

    private val SUPPRESS = Regex("""@(?:file:)?(?:kotlin\.)?Suppress\s*\(""")
    private val RATIONALE = Regex("""^// LargeClass: (?:one-lock|one-grammar|one-table) — \S.*""")

    private class Site(val location: String, val explained: Boolean)

    /** Every suppression of `LargeClass`, as `path:line`. */
    fun sites(repositoryRoot: File, projects: List<WowProject> = PROJECTS): List<String> =
        suppressions(repositoryRoot, projects).map { it.location }

    /** The [sites] without a valid rationale, each with what it must carry. */
    fun violations(repositoryRoot: File, projects: List<WowProject> = PROJECTS): List<String> =
        suppressions(repositoryRoot, projects).filterNot { it.explained }.map {
            "${it.location}: @Suppress(\"LargeClass\") requires " +
                "'// LargeClass: one-lock|one-grammar|one-table — <reason>'"
        }

    /** How many sources the rule reads: with none of them it would hold whatever they say. */
    fun scannedFileCount(repositoryRoot: File, projects: List<WowProject> = PROJECTS): Int =
        sources(repositoryRoot, projects).size

    private fun sources(repositoryRoot: File, projects: List<WowProject>): List<File> = projects
        .flatMap { File(repositoryRoot, "${it.dir}/src/main/kotlin").walkTopDown() }
        .filter { it.isFile && it.extension == "kt" }

    private fun suppressions(repositoryRoot: File, projects: List<WowProject>): List<Site> =
        sources(repositoryRoot, projects)
            .map { it.relativeTo(repositoryRoot).invariantSeparatorsPath to it.readText() }
            .filter { (_, raw) -> "LargeClass" in raw }
            .sortedBy { (path, _) -> path }
            .flatMap { (path, raw) -> suppressionsIn(path, Source(raw)) }

    private fun suppressionsIn(path: String, source: Source): List<Site> =
        SUPPRESS.findAll(source.code).mapNotNull { match ->
            val close = SourceLexer.balanced(source.code, match.range.last, '(', ')')
            if ("\"LargeClass\"" !in source.commentless.substring(match.range.last, close)) return@mapNotNull null
            val first = SourceLexer.lineNumber(source.code, match.range.first)
            val last = SourceLexer.lineNumber(source.code, close)
            val adjacent = listOfNotNull(source.lines[first - 1], source.lines[last - 1], source.commentBefore(first))
            Site("$path:$first", adjacent.any { RATIONALE.matches(source.lineComment(it)) })
        }.toList()

    /** A source as written ([raw]), and with its comments, and with its literals too, blanked in place. */
    private class Source(private val raw: String) {
        val commentless: String = SourceLexer.stripCommentsPreserveLines(raw)
        val code: String = SourceLexer.blankCommentsAndStringsPreserveLines(raw)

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
