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
 * A command's source commit (`sourceAppendId`) is compared with the one its request key is held under in one place,
 * `SourceCommits`: what a command without one means, and a target that stores none, is decided there, and a second
 * comparison would decide it again, differently. Every other source carries the id on; a check that it is given at all,
 * against `null` or for a blank text, is no comparison.
 *
 * A stream built where the log's facts are made or read names it too: left out, it is `null`, which the constructor
 * takes, and a command of another history would be told from a repeat by nothing.
 */
object SourceCommitRules {
    private const val CHAIN = """(?:\w+(?:\(\))?\s*(?:\?\.|!!\.|\.)\s*)*"""

    /** The id on the left of an equality, whose right is not `null`. */
    private val LEFT = Regex("""\bsourceAppendId(?:!!)?\s*[=!]==?(?!=)(?!\s*null\b)""")

    /** The id on the right of an equality, and nothing called on it. */
    private val RIGHT = Regex("""[=!]==?(?!=)\s*$CHAIN\bsourceAppendId\b(?!\s*(?:\?\.|\.|!!\.|\())""")

    /** The id compared by a call. */
    private val CALLED = Regex(
        """\bsourceAppendId\s*(?:\?\.|!!\.|\.)\s*(?:equals|compareTo|contentEquals)\s*\(|""" +
            """\b(?:equals|compareTo|contentEquals)\s*\(\s*$CHAIN\bsourceAppendId\b""",
    )

    private val STREAM = Regex("""(?<!\w)EventStreamRecord\s*\(""")
    private val NAMED = Regex("""\bsourceAppendId\s*=(?!=)""")

    /** Where the ids are compared in the main sources of [projects], each by its place (`path:line`). */
    fun comparisons(repositoryRoot: File, projects: List<WowProject> = AppendIdentityRules.PROJECTS): List<String> =
        sources(repositoryRoot, projects).flatMap { (path, source) ->
            val code = SourceLexer.blankCommentsAndStringsPreserveLines(source)
            listOf(LEFT, RIGHT, CALLED).flatMap { rule -> rule.findAll(code).map { it.range.first } }
                .map { "$path:${SourceLexer.lineNumber(code, it)}" }
                .distinct()
        }.toList()

    /** The streams [file] of [projects] builds, each by whether it names the source of its command. */
    fun streamsOf(
        repositoryRoot: File,
        file: String,
        projects: List<WowProject> = AppendIdentityRules.PROJECTS,
    ): List<Boolean> = sources(repositoryRoot, projects).filter { it.first.endsWith("/$file") }.flatMap { (_, source) ->
        val code = SourceLexer.blankCommentsAndStringsPreserveLines(source)
        STREAM.findAll(code).map { call ->
            NAMED.containsMatchIn(
                code.substring(call.range.last, SourceLexer.balanced(code, call.range.last, '(', ')'))
            )
        }
    }.toList()

    private fun sources(repositoryRoot: File, projects: List<WowProject>): Sequence<Pair<String, String>> =
        projects.asSequence()
            .map { File(repositoryRoot, "${it.dir}/src/main/kotlin") }
            .filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" } }
            .map { it.relativeTo(repositoryRoot).invariantSeparatorsPath to it.readText() }
            .sortedBy { it.first }
}
