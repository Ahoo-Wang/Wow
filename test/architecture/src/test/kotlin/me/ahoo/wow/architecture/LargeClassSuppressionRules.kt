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

    private val SUPPRESS = Regex("""@(?:file:)?Suppress\s*\(""")
    private val RATIONALE = Regex("""// LargeClass: (?:one-lock|one-grammar|one-table) (?:—|--) \S.*""")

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

    private fun suppressions(repositoryRoot: File, projects: List<WowProject>): List<Site> = projects
        .flatMap { File(repositoryRoot, "${it.dir}/src/main/kotlin").walkTopDown() }
        .filter { it.isFile && it.extension == "kt" }
        .map { it.relativeTo(repositoryRoot).invariantSeparatorsPath to it.readText() }
        .filter { (_, raw) -> "LargeClass" in raw }
        .sortedBy { (path, _) -> path }
        .flatMap { (path, raw) -> suppressionsIn(path, raw) }

    private fun suppressionsIn(path: String, raw: String): List<Site> {
        val code = SourceLexer.blankCommentsAndStringsPreserveLines(raw)
        val lines = raw.lines()
        return SUPPRESS.findAll(code).mapNotNull { match ->
            val close = SourceLexer.balanced(code, match.range.last, '(', ')')
            if ("\"LargeClass\"" !in raw.substring(match.range.last, close)) return@mapNotNull null
            val first = SourceLexer.lineNumber(code, match.range.first)
            val last = SourceLexer.lineNumber(code, close)
            val before = lines.take(first - 1).lastOrNull { it.isNotBlank() }.orEmpty().trim()
            val inline = listOf(lines[first - 1], lines[last - 1]).any { RATIONALE.containsMatchIn(it) }
            Site("$path:$first", inline || RATIONALE.matches(before))
        }.toList()
    }
}
