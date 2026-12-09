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
 * A snapshot store that delegates (`SnapshotStore by store`) and changes how a snapshot loads ([load]) changes how
 * several load too (#8687): `loadAll` has a default, and a delegating class forwards a member it does not override
 * straight to its delegate, past its own `load`. So a wrapper that overrides `load` (a timeout, a gate) and not
 * `loadAll` would let the snapshot subscription's batched loads skip it. A store that implements `load` itself and keeps
 * the default `loadAll` is correct: the default calls its `load`.
 */
object SnapshotLoadRules {
    private val LOAD = Regex("""override\s+suspend\s+fun\s+load\s*\(""")
    private val LOAD_ALL = Regex("""override\s+suspend\s+fun\s+loadAll\s*\(""")
    private val DECLARATION =
        Regex("""^(\s*)(?:(?:private|internal|public|open|abstract|data|inner)\s+)*(?:class|object)\b""")

    /** The projects whose main sources are checked: the modules and the platform's services. */
    val PROJECTS: List<WowProject> = ArchitectureRules.MODULES + ArchitectureRules.PLATFORM_SERVERS

    /** The delegating snapshot stores in [projects] that override `load` and not `loadAll`, as `path:line` of `load`. */
    fun missing(repositoryRoot: File, projects: List<WowProject> = PROJECTS): List<String> =
        projects.flatMap { project ->
            listOf("src/main/kotlin").map { File(File(repositoryRoot, project.dir), it) }
                .filter { it.isDirectory }
                .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" } }
        }.sortedBy { it.path }.flatMap { file ->
            val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
            val lines = file.readText().lines()
            lines.indices.filter { LOAD.containsMatchIn(lines[it]) }.mapNotNull { at ->
                val body = enclosing(lines, at) ?: return@mapNotNull null
                "$path:${at + 1}".takeIf { DELEGATES in body.first && !LOAD_ALL.containsMatchIn(body.second) }
            }
        }

    /** The header and the body of the class or object whose member is on line [at]; null when there is none. */
    private fun enclosing(lines: List<String>, at: Int): Pair<String, String>? {
        val indent = lines[at].takeWhile { it == ' ' }.length
        val start = (at - 1 downTo 0).firstOrNull { line ->
            DECLARATION.find(lines[line])?.let { it.groupValues[1].length < indent } == true
        } ?: return null
        val text = lines.drop(start).joinToString("\n")
        val open = text.indexOf('{')
        if (open < 0) return null
        var depth = 0
        var end = text.length
        for (index in open until text.length) {
            when (text[index]) {
                '{' -> depth++
                '}' -> if (--depth == 0) {
                    end = index
                    break
                }
            }
        }
        return text.substring(0, open) to text.substring(open, end)
    }

    private const val DELEGATES = "SnapshotStore by"
}
