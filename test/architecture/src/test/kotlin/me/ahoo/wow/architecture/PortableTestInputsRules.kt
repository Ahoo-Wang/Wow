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
 * Checks that configured Gradle `Test` task `systemProperties` and `jvmArgs` stay free of absolute or
 * machine-specific filesystem paths: Gradle hashes both into the build cache key, so an absolute path under
 * `rootDir` or a host-specific Gradle/user home poisons cross-runner and cross-worktree cache hits.
 *
 * Relative paths (computed with `projectDir.toPath().relativize(...)`) resolve against the test JVM's working
 * directory (`projectDir`) and produce identical cache keys everywhere; host-specific tool locations belong in a
 * `CommandLineArgumentProvider` (whose unannotated fields are excluded from task fingerprinting) or `doFirst`.
 */
object PortableTestInputsRules {
    /** A configured `Test` task snapshot captured before task execution. */
    data class TaskSnapshot(
        val taskPath: String,
        val systemProperties: Map<String, String> = emptyMap(),
        val jvmArgs: List<String> = emptyList(),
    )

    /** A labeled machine-specific directory prefix that must not appear in portable test task inputs. */
    data class MachinePrefix(
        val label: String,
        val path: String,
    )

    /** Parsed build snapshot containing both real `Test` tasks and positive-control canary tasks. */
    data class ParsedSnapshot(
        val tasks: List<TaskSnapshot>,
        val canary: TaskSnapshot,
    )

    val MACHINE_PLACEHOLDERS: List<String> = listOf(
        "<rootDir>",
        "<gradleUserHome>",
        "<gradleHome>",
        "<javaHome>",
        "<userHome>",
    )

    const val CANARY_TASK: String = "<canary>"

    /** Parses the TSV snapshot written by `test/architecture/build.gradle.kts`. */
    fun parseSnapshot(content: String): ParsedSnapshot {
        val systemProperties = linkedMapOf<String, MutableMap<String, String>>()
        val jvmArgs = linkedMapOf<String, MutableList<String>>()
        val taskOrder = linkedSetOf<String>()
        content.lineSequence().filter { it.isNotEmpty() }.forEach { line ->
            val parts = line.split('\t')
            require(parts.size == 4) { "Malformed portable test inputs snapshot line: $line" }
            val taskPath = parts[0]
            val kind = parts[1]
            val rawKey = parts[2]
            val rawValue = parts[3]
            taskOrder += taskPath
            when (kind) {
                "task" -> Unit
                "systemProperty" -> systemProperties.getOrPut(taskPath) { linkedMapOf() }[unescape(rawKey)] =
                    unescape(rawValue)
                "jvmArg" -> jvmArgs.getOrPut(taskPath) { mutableListOf() }.add(unescape(rawValue))
                else -> error("Unknown snapshot entry kind '$kind' in line: $line")
            }
        }
        fun snapshotOf(taskPath: String) = TaskSnapshot(
            taskPath = taskPath,
            systemProperties = systemProperties[taskPath].orEmpty(),
            jvmArgs = jvmArgs[taskPath].orEmpty(),
        )
        require(CANARY_TASK in taskOrder) { "Portable test inputs snapshot is missing $CANARY_TASK entries." }
        return ParsedSnapshot(
            tasks = taskOrder.filter { it != CANARY_TASK }.map(::snapshotOf),
            canary = snapshotOf(CANARY_TASK),
        )
    }

    /** Finds every non-portable `systemProperties` or `jvmArgs` entry across [tasks]. */
    fun findViolations(tasks: List<TaskSnapshot>, prefixes: List<MachinePrefix> = emptyList()): List<String> {
        val effectivePrefixes = prefixes
            .filter { it.path.length > 1 && File(it.path).parentFile != null }
            .distinctBy { it.path }
            .sortedByDescending { it.path.length }
        return tasks.sortedBy { it.taskPath }.flatMap { task ->
            val propertyViolations = task.systemProperties.toSortedMap().mapNotNull { (key, value) ->
                nonPortableReason(value, effectivePrefixes)?.let { reason ->
                    "${task.taskPath}: systemProperty '$key' $reason"
                }
            }
            val jvmArgViolations = task.jvmArgs.mapNotNull { arg ->
                nonPortableReason(arg, effectivePrefixes)?.let { reason ->
                    "${task.taskPath}: jvmArg '${redact(arg, effectivePrefixes)}' $reason"
                }
            }
            propertyViolations + jvmArgViolations
        }
    }

    internal fun nonPortableReason(value: String, prefixes: List<MachinePrefix>): String? {
        MACHINE_PLACEHOLDERS.firstOrNull { value.contains(it) }?.let { placeholder ->
            return "contains $placeholder ($value)"
        }
        prefixes.firstOrNull { containsPathPrefix(value, it.path) }?.let { prefix ->
            return "contains ${prefix.label} (${redact(value, prefixes)})"
        }
        val candidate = if (value.startsWith("-D") && '=' in value) value.substringAfter('=') else value
        if (candidate.isNotBlank() && isAbsolutePath(candidate)) {
            return "is an absolute path ($candidate)"
        }
        return null
    }

    private fun isAbsolutePath(candidate: String): Boolean =
        candidate.startsWith('/') ||
            WINDOWS_DRIVE_PATH.matches(candidate) ||
            runCatching { File(candidate).isAbsolute }.getOrDefault(false)

    private fun containsPathPrefix(value: String, prefix: String): Boolean {
        var index = value.indexOf(prefix)
        while (index >= 0) {
            val end = index + prefix.length
            val beforeOk = index == 0 || !value[index - 1].isLetterOrDigit()
            val afterOk = end == value.length || value[end] in BOUNDARY_AFTER
            if (beforeOk && afterOk) return true
            index = value.indexOf(prefix, index + 1)
        }
        return false
    }

    private fun redact(value: String, prefixes: List<MachinePrefix>): String =
        prefixes.fold(value) { text, prefix -> text.replace(prefix.path, prefix.label) }

    private fun unescape(value: String): String {
        if ('\\' !in value) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '\\' -> out.append('\\')
                    't' -> out.append('\t')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    else -> {
                        out.append(ch)
                        out.append(value[i + 1])
                    }
                }
                i += 2
            } else {
                out.append(ch)
                i += 1
            }
        }
        return out.toString()
    }

    private val BOUNDARY_AFTER = charArrayOf('/', '\\', ':', ';', ' ', '"', '\'')
    private val WINDOWS_DRIVE_PATH = Regex("""^[A-Za-z]:[/\\].*""")
}
