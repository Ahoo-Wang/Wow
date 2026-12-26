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
 * The framework does not couple to the analytics catalog (#10485): what a service adds to query a catalog's datasets is
 * `:analytics-catalog-client`, which depends on the framework and never the other way round. So no framework module's
 * main code, resources or build script names the catalog's artifact, route, configuration keys, package or types, in a
 * comment or a string either: each is something a release of the framework would have to keep true.
 */
object CatalogDecouplingRules {
    private const val CLIENT_METADATA =
        "platform/analytics/catalog/client/src/main/resources/META-INF/spring-configuration-metadata.json"

    private val KEY_NAME = Regex(""""name"\s*:\s*"(wow\.[^"]+)"""")

    private val CATALOG = Regex(
        """analytics[-_.]catalog|analyticsCatalog|dataset[-_.]?catalog|dataset[-_.]?precedence|publishedDataset|publication(Feed|Codec)""",
        RegexOption.IGNORE_CASE,
    )

    /** Every configuration key declared in `:analytics-catalog-client`'s Spring configuration metadata. */
    fun clientKeys(repositoryRoot: File): List<String> {
        val metadata = File(repositoryRoot, CLIENT_METADATA)
        require(metadata.isFile) { "Missing client configuration metadata: $CLIENT_METADATA" }
        val propertiesSection = metadata.readText().substringAfter("\"properties\"", "").substringBefore("\"hints\"")
        require(propertiesSection.isNotEmpty()) { "Missing properties array in $CLIENT_METADATA" }
        return KEY_NAME.findAll(propertiesSection).map { it.groupValues[1] }.distinct().sorted().toList()
    }

    /** Pattern matching the catalog's artifact, route, packages, types, and every key in [keys] (dotted or env form). */
    fun matcher(keys: Collection<String>): Regex {
        val keyPatterns = keys.flatMap { key ->
            val env = key.uppercase().replace('.', '_').replace('-', '_')
            listOf(Regex.escape(key), Regex.escape(env))
        }
        val combined = (listOf(CATALOG.pattern) + keyPatterns).joinToString("|")
        return Regex(combined, RegexOption.IGNORE_CASE)
    }

    /** Each line of [modules]' main sources, resources and build scripts that names the catalog, as `<file>:<line>`. */
    fun violations(repositoryRoot: File, modules: Collection<WowProject>): List<String> {
        val pattern = matcher(clientKeys(repositoryRoot))
        return modules.flatMap { module ->
            val directory = File(repositoryRoot, module.dir)
            val main = File(directory, "src/main").walkTopDown().toList()
            (main + File(directory, "build.gradle.kts")).filter(File::isFile).flatMap { file ->
                val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
                file.readLines().mapIndexedNotNull { index, line ->
                    "$path:${index + 1}".takeIf { pattern.containsMatchIn(line) }
                }
            }
        }.sorted()
    }
}
