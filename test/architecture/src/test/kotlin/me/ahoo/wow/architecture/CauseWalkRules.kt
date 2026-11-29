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
 * A walk of an exception's causes ends (#7316, #7338): a `generateSequence` whose next element is read from `.cause`
 * carries a `.take(` in its statement, its own line or a line that continues it, as `causesOf` of wow-spi does (each
 * failure once, at most sixteen). `initCause` lets a chain loop (A caused by B caused by A), and an unbounded walk of
 * one never ends: a thread answering a caller, deciding a command or starting a node spins. A walk that finds
 * something in the causes goes through `causesOf`.
 */
object CauseWalkRules {
    private val GENERATE = Regex("""(?<![\w$])generateSequence(<[^>]*>)?\(""")
    private val CONTINUATION = Regex("""^\s*\??\.""")

    /** The projects whose main sources hold no unbounded walk: the modules and the platform's services. */
    val PROJECTS: List<WowProject> = ArchitectureRules.MODULES + ArchitectureRules.PLATFORM_SERVERS

    /** The unbounded walks of a cause chain in the main sources of [projects], as `path:line`. */
    fun unbounded(repositoryRoot: File, projects: List<WowProject> = PROJECTS): List<String> =
        projects.flatMap { project ->
            listOf("src/main/kotlin", "src/main/java").map { File(File(repositoryRoot, project.dir), it) }
                .filter { it.isDirectory }
                .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") } }
        }.sortedBy { it.path }.flatMap { file ->
            val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
            val lines = blankComments(file.readText()).lines()
            lines.indices.filter { GENERATE.containsMatchIn(lines[it]) }.mapNotNull { start ->
                val statement = statementAt(lines, start)
                "$path:${start + 1}".takeIf { ".cause" in statement && ".take(" !in statement }
            }
        }

    /**
     * The statement of the `generateSequence` on line [start]: through the end of its next function, however many
     * lines its braces span, and the lines after it that continue it (`.take(...)`, `?.let`).
     */
    private fun statementAt(lines: List<String>, start: Int): String {
        val first = lines[start].substring(GENERATE.find(lines[start])!!.range.first)
        val taken = StringBuilder(first)
        var depth = first.count { it == '{' } - first.count { it == '}' }
        var next = start + 1
        while (depth > 0 && next < lines.size) {
            taken.append('\n').append(lines[next])
            depth += lines[next].count { it == '{' } - lines[next].count { it == '}' }
            next++
        }
        while (next < lines.size && CONTINUATION.containsMatchIn(lines[next])) {
            taken.append('\n').append(lines[next])
            next++
        }
        return taken.toString()
    }

    private val BLOCK_COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
    private val LINE_COMMENT = Regex("""(?m)(^|[^:"])//.*$""")

    private fun blankComments(source: String): String =
        source
            .replace(BLOCK_COMMENT) { match -> "\n".repeat(match.value.count { it == '\n' }) }
            .replace(LINE_COMMENT, "$1")
}
