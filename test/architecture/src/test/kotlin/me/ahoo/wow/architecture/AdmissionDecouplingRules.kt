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
 * Source-level complement to `RuntimeStructureRules.admissionDoesNotReferenceScheduleJobsRule()`: catches references
 * to `ScheduleJobs`, `ShardedJobs`, and `ScheduleJobModel` in `core/runtime`'s `admission` package, including inlined
 * `const val` constants (such as `ScheduleJobs.AGGREGATE` or `ScheduleJobs.TICK_JOB`) that vanish from bytecode.
 */
object AdmissionDecouplingRules {
    private const val ADMISSION_DIR = "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/admission"
    private val FORBIDDEN = Regex("""\b(?:ScheduleJobs|ShardedJobs|ScheduleJobModel)\b""")

    /** Each non-comment, non-string reference under `admission` naming a forbidden schedule type (`path:line`). */
    fun violations(repositoryRoot: File): List<String> {
        val dir = File(repositoryRoot, ADMISSION_DIR)
        require(dir.isDirectory) { "Missing admission source directory: $ADMISSION_DIR" }
        return dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .flatMap { file ->
                val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
                val code = SourceLexer.blankCommentsAndStringsPreserveLines(file.readText())
                FORBIDDEN.findAll(code).map { "$path:${SourceLexer.lineNumber(code, it.range.first)}" }.distinct()
            }
            .toList()
    }
}
