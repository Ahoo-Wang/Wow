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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path

/**
 * A context's name (#7295), held to the table of cases wow-generator's copy of the rule (`isContextName` of
 * `typescript/wow-generator/src/manifest/nameRules.ts`, its `test/manifest/nameRules.test.ts`) reads too: a rule that
 * changes on one side fails the other's test, so the compiler, this reader and the TypeScript generator accept and
 * refuse the same names.
 */
class ContextNameTest {
    private val table: JsonNode = jacksonObjectMapper().readTree(
        Path.of("..", "..", "typescript", "wow-generator", "test", "fixtures", "name-rules.json").toFile(),
    ).path("contextName")

    private fun cases(verdict: String): List<String> =
        table.path(verdict).values().map { it.asString() }.also { it.assert().isNotEmpty() }

    @Test
    fun `a context's name should be accepted or refused as the shared table says`() {
        cases("accepted").filterNot(ContextName::isValid).assert().isEmpty()
        cases("refused").filter(ContextName::isValid).assert().isEmpty()
        ContextName.PATTERN.pattern.assert().isEqualTo(table.path("pattern").asString())
    }

    @Test
    fun `reading a Manifest should refuse a context's name the table refuses, naming where it stands, and take the rest`() {
        cases("refused").forEach { name ->
            assertThrows<IllegalArgumentException> {
                ManifestTree.read(ManifestTree.write(Manifests.fragment(name)), ManifestTree.ReadMode.Strict)
            }.message.assert().describedAs(name)
                .startsWith("manifest.contexts[0].name: context name \"$name\" is not valid")
        }
        cases("accepted").forEach { name ->
            val manifest = Manifests.fragment(name)
            ManifestTree.read(ManifestTree.write(manifest), ManifestTree.ReadMode.Strict).assert().isEqualTo(manifest)
        }
    }
}
