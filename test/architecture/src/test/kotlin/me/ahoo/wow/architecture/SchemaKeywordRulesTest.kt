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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Enforces a single source of truth for `x-wow-*` JSON Schema keyword literals ([SchemaKeywordRules]). */
class SchemaKeywordRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `production sources should declare no x-wow-* keyword literals outside the single owners`() {
        SchemaKeywordRules.violations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `every allowed x-wow-* owner or exemption should still hold a literal`() {
        SchemaKeywordRules.staleExemptions(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `test-dsl local keyword mirror should stay a subset of SchemaDialect`() {
        SchemaKeywordRules.unregisteredLocalKeywords(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `an x-wow-* keyword literal in another production file should be caught, while comments and prose are ignored`(
        @TempDir root: File,
    ) {
        val file = File(root, "${ArchitectureRules.QUERY.dir}/src/main/kotlin/me/ahoo/wow/query/Sample.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package me.ahoo.wow.query

                // "x-wow-sensitive" in a comment is ignored.
                object Sample {
                    const val KEY = "x-wow-sensitive"
                    const val PREFIX = "x-wow-"
                    const val PROSE = "Drop the x-wow-index declaration from the state."
                    fun dynamic(name: String) = "x-wow-${'$'}{name}"
                    val rawJson = ${"\"\"\""}{"x-wow-sensitive": true}${"\"\"\""}
                    const val ESCAPED_JSON = "{\"x-wow-mask\": \"email\"}"
                }
                """.trimIndent(),
            )
        }
        val path = file.relativeTo(root).invariantSeparatorsPath
        SchemaKeywordRules.violations(root).assert().containsExactly(
            "$path:5: \"x-wow-sensitive\"",
            "$path:6: \"x-wow-\"",
            "$path:8: \"x-wow-\${name}\"",
            "$path:9: \"{\"x-wow-sensitive\": true}\"",
            "$path:10: \"{\\\"x-wow-mask\\\": \\\"email\\\"}\"",
        )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
