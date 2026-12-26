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
 * CoroutineScope and route-scope lifecycle guardrails for `host/spring-boot`:
 *
 * - [unmanagedScopes]: every `CoroutineScope(` created in `host/spring-boot/src/main` must reside in a file backed by
 *   a Spring/JVM lifecycle (`SmartLifecycle`, `AutoCloseable`, `DisposableBean`, or `PeerTargets`) that cancels its
 *   scope (`.cancel(`).
 * - [unscopedRoutes]: every call to a Wow route factory (`wowRoutes`, `internalRoutes`, `peerReadRoutes`, `callRoutes`,
 *   `federatedDatasetBffRoutes`) in `host/spring-boot/src/main` must pass `routes.scope` rather than falling back to
 *   an orphan default `CoroutineScope`.
 */
object HostLifecycleRules {
    private const val FUN_LOOKBACK = 20
    private val SCOPE = Regex("""(?<![\w.:])CoroutineScope\(""")
    private val LIFECYCLE = Regex("""\b(?:SmartLifecycle|AutoCloseable|DisposableBean|PeerTargets)\b""")
    private val CANCEL = Regex("""\.\s*cancel\s*\(""")
    private val ROUTE_CALL = Regex(
        """(?<![\w.])(wowRoutes|internalRoutes|peerReadRoutes|callRoutes|federatedDatasetBffRoutes)\s*\(""",
    )
    private val BLOCK_COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
    private val LINE_COMMENT = Regex("""(?m)(^|[^:"])//.*$""")

    /** `host/spring-boot` files creating a `CoroutineScope(` without lifecycle ownership and cancellation. */
    fun unmanagedScopes(repositoryRoot: File): List<String> = sources(repositoryRoot).mapNotNull { (path, text) ->
        if (!SCOPE.containsMatchIn(text)) {
            null
        } else if (LIFECYCLE.containsMatchIn(text) && CANCEL.containsMatchIn(text)) {
            null
        } else {
            path
        }
    }

    /** Route factory calls in `host/spring-boot` that omit `routes.scope`, as `path:line: factoryName`. */
    fun unscopedRoutes(repositoryRoot: File): List<String> = sources(repositoryRoot).flatMap { (path, text) ->
        ROUTE_CALL.findAll(text).mapNotNull { match ->
            val callStart = match.range.first
            val prefix = text.substring(maxOf(0, callStart - FUN_LOOKBACK), callStart)
            if (prefix.trimEnd().endsWith("fun")) {
                return@mapNotNull null
            }
            val openParen = match.range.last
            val args = extractCallArguments(text, openParen)
            if ("routes.scope" in args) {
                null
            } else {
                val line = text.substring(0, callStart).count { it == '\n' } + 1
                "$path:$line: ${match.groupValues[1]}"
            }
        }.toList()
    }

    private fun extractCallArguments(text: String, openParenIndex: Int): String {
        var depth = 0
        var i = openParenIndex
        while (i < text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        return text.substring(openParenIndex + 1, i)
                    }
                }
            }
            i++
        }
        return text.substring(openParenIndex + 1)
    }

    private fun sources(repositoryRoot: File): List<Pair<String, String>> =
        listOf(ArchitectureRules.SPRING_BOOT, ArchitectureRules.ANALYTICS_CATALOG_CLIENT).flatMap { project ->
            val root = File(repositoryRoot, "${project.dir}/src/main/kotlin")
            if (!root.isDirectory) {
                emptyList()
            } else {
                root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.map { file ->
                    file.relativeTo(repositoryRoot).invariantSeparatorsPath to blankComments(file.readText())
                }.toList()
            }
        }

    private fun blankComments(source: String): String =
        source.replace(BLOCK_COMMENT) { match -> "\n".repeat(match.value.count { it == '\n' }) }
            .replace(LINE_COMMENT, "$1")
}
