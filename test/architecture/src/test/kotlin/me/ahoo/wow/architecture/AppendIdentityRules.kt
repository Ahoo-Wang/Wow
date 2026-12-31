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
 * Every production source that builds a stream, a snapshot or a state event names the append of its commit
 * (`EventStreamRecord.appendId`). The constructors Wow builds them with give a new id where none is named, which suits a
 * test: a store that left it out would read every commit back as another's, and the kernel would replay each snapshot
 * and answer each retried append of its own as a duplicate, with nothing that fails. The factories (`of`) have no such
 * default, so the compiler holds their callers.
 *
 * - **Calls**: one of a constructor's own arguments is `appendId = …`. An id given by its position, or to another
 *   parameter, does not count: which parameter takes it is not seen here, and the constructor may still give a new one.
 *   Its value is not a text of its own, which every commit would share. [NO_COMMIT] alone name an empty one, on the
 *   streams that stand for a message and not for a commit.
 * - **Other names**: no source takes a reference to such a constructor, or calls the class by another name, where the
 *   arguments would not be seen.
 */
object AppendIdentityRules {
    private const val RECORDS = "EventStreamRecord|SnapshotRecord|StateEventRecord"
    private val CALL = Regex("""(?<!\w)($RECORDS)\s*\(""")
    private val REFERENCE = Regex("""::\s*($RECORDS)\b""")
    private val RENAMED =
        Regex("""\bimport\s+[\w.]+\.($RECORDS)\s+as\s+\w+|\btypealias\s+\w+\s*=\s*(?:[\w.]+\.)?($RECORDS)\b""")

    /** What an argument that names the append starts with: an assignment, not a comparison. */
    private val NAMED = Regex("""\s*appendId\s*=(?!=)""")

    /** What a value that is a text of its own starts with: a raw text, or any other. */
    private val LITERAL = Regex("""\s*("{3}[\s\S]*?"{3,}|"(?:[^"\\\n]|\\.)*")""")

    /** The sources whose streams stand for no commit: a command, a receipt, a message that cannot be decoded. */
    private val NO_COMMIT: Set<String> = setOf("MessageEntries.kt", "Undecodable.kt")

    /** The projects whose main sources are checked: the modules but those of the tests, and the platform's services. */
    val PROJECTS: List<WowProject> =
        ArchitectureRules.MODULES - ArchitectureRules.TEST_MODULES.toSet() + ArchitectureRules.PLATFORM_SERVERS

    /** A call of one of the constructors, at [place] (`path:line`). */
    data class Site(val file: String, val place: String, val record: String, val named: Boolean, val literal: String?) {
        /** What is wrong with it, null when nothing is. */
        val problem: String?
            get() = when {
                !named -> "$place: $record names no appendId"
                literal == null || literal == "\"\"" && file in NO_COMMIT -> null
                else -> "$place: $record names the appendId $literal, which every commit would share"
            }
    }

    /** The calls of the constructors in the main sources of [projects], in the order of their places. */
    fun sites(repositoryRoot: File, projects: List<WowProject> = PROJECTS): List<Site> =
        sources(repositoryRoot, projects).flatMap { (path, source) ->
            val code = SourceLexer.blankCommentsAndStringsPreserveLines(source)
            val texts = SourceLexer.stripCommentsPreserveLines(source)
            CALL.findAll(code).map { call ->
                val value = ownArguments(code, call.range.last)
                    .firstNotNullOfOrNull { NAMED.matchAt(code, it) }
                    ?.let { it.range.last + 1 }
                Site(
                    file = path.substringAfterLast('/'),
                    place = "$path:${SourceLexer.lineNumber(code, call.range.first)}",
                    record = call.groupValues[1],
                    named = value != null,
                    literal = value?.let { LITERAL.matchAt(texts, it) }?.groupValues?.get(1),
                )
            }
        }.toList()

    /** What breaks the rule in the main sources of [projects], each by its place. */
    fun violations(repositoryRoot: File, projects: List<WowProject> = PROJECTS): List<String> =
        sites(repositoryRoot, projects).mapNotNull { it.problem } +
            sources(repositoryRoot, projects).flatMap { (path, source) ->
                val code = SourceLexer.blankCommentsAndStringsPreserveLines(source)
                (REFERENCE.findAll(code) + RENAMED.findAll(code)).map { name ->
                    "$path:${SourceLexer.lineNumber(code, name.range.first)}: ${name.value} hides what its calls name"
                }
            }

    /**
     * Where each argument of the call whose bracket opens at [open] of [code] starts: the call's own, after its bracket
     * and each comma outside any other, not those of a call among them.
     */
    private fun ownArguments(code: String, open: Int): List<Int> = buildList {
        add(open + 1)
        var depth = 0
        for (index in open + 1 until SourceLexer.balanced(code, open, '(', ')')) {
            when (code[index]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) add(index + 1)
            }
        }
    }

    private fun sources(repositoryRoot: File, projects: List<WowProject>): Sequence<Pair<String, String>> =
        projects.asSequence()
            .map { File(repositoryRoot, "${it.dir}/src/main/kotlin") }
            .filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" } }
            .map { it.relativeTo(repositoryRoot).invariantSeparatorsPath to it.readText() }
            .sortedBy { it.first }
}
