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
 * The framework does not couple to the Wow Insights dataset BFF (#10486): the federated dataset BFF lives in
 * `:analytics-insights-server`, built on `:console-relay` and the framework's public API. No framework module's
 * `src/main` (sources, resources, or file paths) or `build.gradle.kts` may name `wow.bff` / `WOW_BFF`, a `.bff`
 * package segment, or any `DatasetBff` identifier.
 */
object DatasetBffDecouplingRules {
    val PATTERN: Regex = Regex("""wow[._]bff|\.bff\b|DatasetBff""", RegexOption.IGNORE_CASE)

    /** Each path or line of [modules]' `src/main` and `build.gradle.kts` matching [PATTERN], as `<file>` or `<file>:<line>`. */
    fun violations(repositoryRoot: File, modules: Collection<WowProject>): List<String> =
        modules.flatMap { module ->
            val directory = File(repositoryRoot, module.dir)
            val main = File(directory, "src/main").walkTopDown().toList()
            (main + File(directory, "build.gradle.kts")).filter(File::isFile).flatMap { file ->
                val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
                val pathMatch = listOfNotNull(path.takeIf { PATTERN.containsMatchIn(it) })
                val lineMatches = file.readLines().mapIndexedNotNull { index, line ->
                    "$path:${index + 1}".takeIf { PATTERN.containsMatchIn(line) }
                }
                pathMatch + lineMatches
            }
        }.sorted()
}
