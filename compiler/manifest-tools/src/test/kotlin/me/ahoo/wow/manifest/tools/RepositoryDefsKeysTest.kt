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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SelfComparisonTest.Companion.ROOT
import me.ahoo.wow.manifest.tools.SelfComparisonTest.Companion.SKIPPED
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.File

/**
 * No Manifest the repository commits, a service's baseline, a module's fragment or a peer contract, holds a key of
 * `$defs` outside the guide's grammar ([DefsKeys]): what the writer writes is what a reader of the format is told it
 * may meet (#7293).
 */
class RepositoryDefsKeysTest {
    @Test
    fun `every key of every committed Manifest should be of the grammar`() {
        val root = File(requireNotNull(System.getProperty(ROOT)) { "System property $ROOT is not set." })
        val mapper = jacksonObjectMapper()
        val keys = root.walkTopDown().onEnter { it.name !in SKIPPED }
            .filter { it.isFile && it.extension == "json" }
            .filter {
                it.name == "baseline.json" && it.parentFile.name == "manifest" ||
                    it.invariantSeparatorsPath.contains("/META-INF/wow/")
            }
            .flatMap { file ->
                // A fixture of a refusal may be no JSON object at all: it holds no key.
                val tree = runCatching { mapper.readValue(file, Map::class.java) }.getOrNull()
                val defs = (tree?.get("\$defs") as? Map<*, *>).orEmpty()
                defs.keys.map { file.relativeTo(root).invariantSeparatorsPath to it.toString() }
            }.toList()
        keys.map { it.first }.distinct().assert()
            .contains("examples/eshop/inventory/inventory-server/manifest/baseline.json")
        keys.filterNot { DefsKeys.isKey(it.second) }.assert().isEmpty()
        // #8552 (D349 ⑦): no committed baseline's $defs key carries a JVM package name or inner-class '$'.
        val baselineKeys = keys.filter { it.first.endsWith("/manifest/baseline.json") }
        baselineKeys.assert().isNotEmpty()
        baselineKeys.filter { (_, key) ->
            '$' in key || listOf("me.ahoo.", "java.", "kotlin.", "org.", "com.", "io.", "tools.").any { it in key }
        }.assert().isEmpty()
    }
}
