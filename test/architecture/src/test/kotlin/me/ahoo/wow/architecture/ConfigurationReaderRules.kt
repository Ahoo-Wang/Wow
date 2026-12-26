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

/** Each `wow.*` key has one reader, the properties bean that binds it ([ConfigurationReadersTest]). */
object ConfigurationReaderRules {
    /**
     * The production lines that read a `wow.*` key past its properties bean: an
     * `Environment` or `Binder` read (`getProperty`, `getRequiredProperty`, `containsProperty`, `bind`,
     * `bindOrCreate`) of a `"wow.` literal, of a constant whose value is one, or of a `String` parameter of a function of
     * the file (a key its callers give, which the rule cannot see), and any `${'$'}{wow.` placeholder, such as an
     * `@Value` or a SpEL expression's. Each is `path:line: text`; [allowed] maps a path to the reason it may.
     */
    fun wowKeyReaders(repositoryRoot: File, allowed: Map<String, String> = emptyMap()): List<String> {
        val sources = ArchitectureRules.productionSources(repositoryRoot)
        val qualified = qualifiedConstants(sources)
        return sources.flatMap { file ->
            val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
            if (path in allowed) return@flatMap emptyList()
            wowKeyReadersIn(file, path, qualified)
        }
    }

    /** A constant counts in its own file, or qualified by the file name or any type declared in that file. */
    private fun qualifiedConstants(sources: List<File>): List<String> = sources.flatMap { file ->
        val text = file.readText()
        val consts = WOW_CONSTANT.findAll(text).map { it.groupValues[1] }.toList()
        if (consts.isEmpty()) return@flatMap emptyList()
        val types = DECLARING_TYPE.findAll(text).mapTo(linkedSetOf(file.nameWithoutExtension)) { it.groupValues[1] }
        types.flatMap { type -> consts.map { name -> "$type.$name" } }
    }

    private fun wowKeyReadersIn(file: File, path: String, qualified: List<String>): List<String> {
        val text = file.readText()
        val own = WOW_CONSTANT.findAll(text).map { it.groupValues[1] }.toList()
        val names = (own + qualified).map { Regex.escape(it) }
        val constantRead = names.takeIf { it.isNotEmpty() }
            ?.let { Regex("(?<![\\w.])(" + it.joinToString("|") + ")\\b") }
        val parameters = FUNCTION_PARAMETERS.findAll(text).flatMap { STRING_PARAMETER.findAll(it.groupValues[1]) }
            .map { Regex.escape(it.groupValues[1]) }.toSet()
        val parameterRead = parameters.takeIf { it.isNotEmpty() }
            ?.let {
                Regex(
                    ENVIRONMENT_READ.pattern.let { read -> "(?:$read)\\s*(" + it.joinToString("|") + ")\\b" }
                )
            }
        val lines = text.lines()
        return lines.mapIndexedNotNull { index, line ->
            val code = line.substringBefore("//").trim()
            if (isWowKeyRead(lines, index, code, constantRead, parameterRead)) "$path:${index + 1}: $code" else null
        }
    }

    private fun isWowKeyRead(
        lines: List<String>,
        index: Int,
        code: String,
        constantRead: Regex?,
        parameterRead: Regex?,
    ): Boolean {
        if (code.contains("${'$'}{wow.") && !code.startsWith("*")) return true
        val match = ENVIRONMENT_READ.find(code) ?: return false
        if (code.contains("System.getProperty") || code.contains("WowPropertiesBinder.bind")) return false
        val prev = if (index > 0) lines[index - 1].substringBefore("//").trim() else ""
        val call = joinCall(lines, index, code, match.range.first)
        return call.contains("\"wow.") || constantRead?.containsMatchIn(call) == true ||
            parameterRead?.containsMatchIn(call) == true && ENVIRONMENT_RECEIVER.containsMatchIn("$prev $call")
    }

    /** Joins [lines] from [start] until the call opening at [callStart] in [firstLine] closes (at most 6 lines). */
    private fun joinCall(lines: List<String>, start: Int, firstLine: String, callStart: Int): String {
        val out = StringBuilder()
        var depth = 0
        var seenOpen = false
        for (i in start until minOf(lines.size, start + MAX_CALL_LINES)) {
            val part = if (i == start) firstLine else lines[i].substringBefore("//").trim()
            if (out.isNotEmpty()) out.append(' ')
            out.append(part)
            val scanFrom = if (i == start) callStart else 0
            for (j in scanFrom until part.length) {
                val ch = part[j]
                if (ch == '(') {
                    depth++
                    seenOpen = true
                } else if (ch == ')' && seenOpen && --depth == 0) {
                    return out.toString()
                }
            }
        }
        return out.toString()
    }

    /** The paths of [allowed] that no longer read a `wow.*` key past its bean, so their entries are stale. */
    fun staleKeyReaders(repositoryRoot: File, allowed: Map<String, String>): List<String> =
        wowKeyReaders(repositoryRoot).let { readers ->
            allowed.keys.filter { path -> readers.none { it.startsWith("$path:") } }
        }

    /**
     * The lines of the Kotlin and Java sources, the tests' included, and of the build scripts that read, set or forward a
     * `wow.*` system property: `System.getProperty` or `System.setProperty` of a `"wow.` literal or of a constant whose
     * value is one, `systemProperty`, the `PrefixedBy` of the Gradle or system properties, a `-Dwow.` argument. A switch
     * of the test tooling named under `wow.` reaches the system properties of the test JVM, where a host refuses it as an
     * unknown configuration key, so the switches are named `wow-test.*`; a key of [runtimeKeys] is a configuration key a
     * build sets for its tests. Each is `path:line: text`.
     */
    fun wowSwitches(repositoryRoot: File, runtimeKeys: Set<String> = emptySet()): List<String> =
        switchSources(repositoryRoot).flatMap { file ->
            val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
            val text = file.readText()
            val constants = WOW_CONSTANT.findAll(text).map { Regex.escape(it.groupValues[1]) }.toList()
            val constantRead = constants.takeIf { it.isNotEmpty() }
                ?.let {
                    Regex(
                        "(?:System\\.(?:get|set)Property|systemProperty)\\(\\s*(" + it.joinToString("|") + ")\\b",
                    )
                }
            text.lines().mapIndexedNotNull { index, line ->
                val code = line.substringBefore("//").trim()
                val keys = WOW_SWITCH.findAll(code).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }
                val switch = !code.startsWith("*") &&
                    (keys.any { it !in runtimeKeys } || constantRead?.containsMatchIn(code) == true)
                if (switch) "$path:${index + 1}: $code" else null
            }
        }

    /** The Kotlin and Java sources and the build scripts of the repository, past its documentation and Skills. */
    private fun switchSources(repositoryRoot: File): List<File> = repositoryRoot.walkTopDown()
        .onEnter { dir ->
            dir.name !in SKIPPED_DIRS &&
                dir.relativeTo(repositoryRoot).invariantSeparatorsPath !in setOf("documentation", "skills")
        }
        .filter { file ->
            file.isFile && (
                file.name.endsWith(".gradle.kts") ||
                    file.extension in setOf("kt", "java") && "/src/" in file.invariantSeparatorsPath
                )
        }
        .toList()

    private val SKIPPED_DIRS = setOf("build", "node_modules", ".git", ".gradle", ".kotlin", ".claude", ".idea")

    /** A `wow.*` system property read, set or forwarded by its literal name, the name in group 1 or 2. */
    private val WOW_SWITCH = Regex(
        "(?:System\\.(?:get|set)Property|systemProperty|PrefixedBy)\\(\\s*\"(wow\\.[\\w.$-]*)|-D(wow\\.[\\w.$-]*)",
    )

    private val WOW_CONSTANT = Regex("const val (\\w+)\\s*(?::\\s*String)?\\s*=\\s*\"wow\\.")
    private val DECLARING_TYPE = Regex("\\b(?:object|class|interface)\\s+(\\w+)")
    private const val MAX_CALL_LINES = 6
    private val ENVIRONMENT_READ =
        Regex("\\.(getProperty|getRequiredProperty|containsProperty|bind|bindOrCreate)\\(|\\bgetProperty\\(")

    /** The parameter list of each function of a file, over several lines too. */
    private val FUNCTION_PARAMETERS = Regex("\\bfun\\s+(?:<[^>]*>\\s*)?[\\w.]+\\s*\\(([^)]*)\\)")

    /** A read whose receiver is an environment or a binder, not another object's `bind`. */
    private val ENVIRONMENT_RECEIVER = Regex("\\b(Binder|[eE]nvironment)\\b")

    /** A `String` parameter of a parameter list. */
    private val STRING_PARAMETER = Regex("(\\w+)\\s*:\\s*String\\b(?!\\s*[<?])")
}
