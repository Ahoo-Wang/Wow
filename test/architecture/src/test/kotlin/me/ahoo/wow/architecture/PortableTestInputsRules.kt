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
        "<tmpDir>",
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
        findAbsolutePath(value)?.let { detected ->
            return "is an absolute path ($detected)"
        }
        return null
    }

    private fun findAbsolutePath(value: String): String? {
        var i = 0
        while (i < value.length) {
            val uriEnd = nonFileUriEnd(value, i)
            if (uriEnd > i) {
                i = uriEnd
                continue
            }
            if (isPathStart(value, i)) {
                matchAbsolutePathAt(value, i)?.let { return it }
            }
            i += 1
        }
        return null
    }

    private fun nonFileUriEnd(value: String, index: Int): Int {
        if (index > 0 && value[index - 1] !in BOUNDARY_BEFORE) return -1
        if (!value[index].isAsciiLetter()) return -1
        var schemeEnd = index + 1
        while (schemeEnd < value.length && isUriSchemeChar(value[schemeEnd])) {
            schemeEnd += 1
        }
        if (!value.startsWith(URI_AUTHORITY_MARKER, schemeEnd)) return -1
        if (value.substring(index, schemeEnd).equals(FILE_SCHEME, ignoreCase = true)) return -1
        var end = schemeEnd + URI_AUTHORITY_MARKER.length
        while (end < value.length && value[end] !in URI_END_DELIMITERS) {
            end += 1
        }
        return end
    }

    private fun isPathStart(value: String, index: Int): Boolean =
        index == 0 || value[index - 1] in PATH_START_DELIMITERS

    private fun matchAbsolutePathAt(value: String, index: Int): String? {
        if (value.regionMatches(index, FILE_URI_PREFIX, 0, FILE_URI_PREFIX.length, ignoreCase = true)) {
            val afterScheme = index + FILE_URI_PREFIX.length
            if (afterScheme < value.length &&
                (value[afterScheme] == '/' || startsWithWindowsDrive(value, afterScheme))
            ) {
                return extractToken(value, index, stopAtColon = false)
            }
        }
        if (value[index] == '/') {
            return extractToken(value, index, stopAtColon = true)
        }
        if (startsWithWindowsDrive(value, index)) {
            return extractToken(value, index, stopAtColon = false)
        }
        if (startsWithWindowsUnc(value, index)) {
            return extractToken(value, index, stopAtColon = false)
        }
        return null
    }

    private fun startsWithWindowsDrive(value: String, index: Int): Boolean {
        if (index + WINDOWS_DRIVE_PREFIX_LENGTH > value.length) return false
        return value[index].isAsciiLetter() &&
            value[index + 1] == ':' &&
            value[index + 2] in PATH_SEPARATORS
    }

    private fun startsWithWindowsUnc(value: String, index: Int): Boolean {
        val hostIndex = index + WINDOWS_UNC_PREFIX.length
        if (hostIndex >= value.length || !value.startsWith(WINDOWS_UNC_PREFIX, index)) return false
        val hostStart = value[hostIndex]
        return hostStart != '\\' && hostStart !in TOKEN_END_DELIMITERS
    }

    private fun extractToken(value: String, start: Int, stopAtColon: Boolean): String {
        var end = start
        while (end < value.length && !isTokenEnd(value[end], stopAtColon)) {
            end += 1
        }
        return value.substring(start, end)
    }

    private fun isTokenEnd(ch: Char, stopAtColon: Boolean): Boolean =
        ch in TOKEN_END_DELIMITERS || (stopAtColon && ch == ':')

    private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

    private fun isUriSchemeChar(ch: Char): Boolean =
        ch.isAsciiLetter() || ch in '0'..'9' || ch in URI_SCHEME_EXTRA_CHARS

    private fun containsPathPrefix(value: String, prefix: String): Boolean {
        var index = value.indexOf(prefix)
        while (index >= 0) {
            val end = index + prefix.length
            val beforeOk = index == 0 || value[index - 1] in BOUNDARY_BEFORE
            val afterOk = end == value.length || value[end] in BOUNDARY_AFTER
            if (beforeOk && afterOk) return true
            index = value.indexOf(prefix, index + 1)
        }
        return false
    }

    private fun redact(value: String, prefixes: List<MachinePrefix>): String =
        prefixes.fold(value) { text, prefix ->
            var result = text
            var searchFrom = 0
            while (true) {
                val index = result.indexOf(prefix.path, searchFrom)
                if (index < 0) break
                val end = index + prefix.path.length
                val beforeOk = index == 0 || result[index - 1] in BOUNDARY_BEFORE
                val afterOk = end == result.length || result[end] in BOUNDARY_AFTER
                if (beforeOk && afterOk) {
                    result = result.substring(0, index) + prefix.label + result.substring(end)
                    searchFrom = index + prefix.label.length
                } else {
                    searchFrom = index + 1
                }
            }
            result
        }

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

    private const val FILE_SCHEME = "file"
    private const val FILE_URI_PREFIX = "file:"
    private const val URI_AUTHORITY_MARKER = "://"
    private const val WINDOWS_UNC_PREFIX = "\\\\"
    private const val WINDOWS_DRIVE_PREFIX_LENGTH = 3
    private val PATH_SEPARATORS = charArrayOf('/', '\\')
    private val URI_SCHEME_EXTRA_CHARS = charArrayOf('+', '-', '.')
    private val PATH_START_DELIMITERS = charArrayOf('=', ':', ';', ',', '@', ' ', '\t', '\n', '\r', '"', '\'', '[', '(')
    private val BOUNDARY_BEFORE = PATH_START_DELIMITERS + '/'
    private val BOUNDARY_AFTER = charArrayOf('/', '\\', ':', ';', ',', ' ', '\t', '\n', '\r', '"', '\'', ']', ')')
    private val TOKEN_END_DELIMITERS = charArrayOf(';', ',', ' ', '\t', '\n', '\r', '"', '\'', ']', ')')
    private val URI_END_DELIMITERS = TOKEN_END_DELIMITERS
}
