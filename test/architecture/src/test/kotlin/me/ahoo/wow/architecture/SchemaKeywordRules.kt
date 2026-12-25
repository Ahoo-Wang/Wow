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

import me.ahoo.wow.architecture.ArchitectureRules.productionSources
import java.io.File

/**
 * Every `x-wow-*` JSON Schema keyword literal in production sources has one owner:
 * - the Manifest `$defs` dialect keywords live in `api/manifest/.../SchemaDialect.kt`;
 * - the 5 OpenAPI-only extension names live in `edge/openapi/.../Json.kt`;
 * - `test/test-dsl` does not depend on `:manifest`, so its 3 keywords live in one internal file
 *   (`test/test-dsl/.../ManifestKeywords.kt`), whose values [unregisteredLocalKeywords] holds against `SchemaDialect.kt`.
 *
 * Any other `"x-wow-*"` string literal in production sources is refused so no module can drift from the single
 * vocabulary.
 */
object SchemaKeywordRules {
    /**
     * Matches an `x-wow-` prefix or `x-wow-<name>` keyword at literal start or immediately after `"` (such as embedded
     * JSON keys in raw strings) and ending at literal end, `"`, `\"`, or `$` (string templates), while ignoring prose.
     */
    private val KEYWORD_LITERAL = Regex("""(?:^|")x-wow-[a-z0-9-]*(?:$|\\?"|\$)""")

    /** Exact `x-wow-` prefix or `x-wow-<name>` constant value used when checking the `:test-dsl` mirror subset. */
    private val EXACT_KEYWORD = Regex("""^x-wow-[a-z0-9-]*$""")

    /** The canonical `SchemaDialect` owner path. */
    const val DIALECT_OWNER: String = "api/manifest/src/main/kotlin/me/ahoo/wow/manifest/SchemaDialect.kt"

    /** The `:test-dsl` local mirror, verified against [DIALECT_OWNER] because `:test-dsl` builds on `:kernel` alone. */
    const val TEST_DSL_MIRROR: String = "test/test-dsl/src/main/kotlin/me/ahoo/wow/test/ManifestKeywords.kt"

    /** Files allowed to declare `x-wow-*` string literals, by repository-relative path, each with its reason. */
    val ALLOWED: Map<String, String> = mapOf(
        DIALECT_OWNER to "single source of truth for the Manifest \$defs x-wow-* keyword vocabulary",
        "edge/openapi/src/main/kotlin/me/ahoo/wow/openapi/Json.kt" to
            "single home for the OpenAPI-only x-wow-* extension names",
        TEST_DSL_MIRROR to "test-dsl builds on :kernel alone and does not depend on :manifest",
    )

    /**
     * Production string literals equal to `x-wow-*` outside [allowed], as `path:line: "literal"`.
     */
    fun violations(repositoryRoot: File, allowed: Map<String, String> = ALLOWED): List<String> =
        keywordLiterals(repositoryRoot)
            .filter { (path, _) -> path !in allowed }
            .map { (path, entry) -> "$path:${entry.first}: \"${entry.second}\"" }

    /** Paths in [allowed] that no longer contain any `x-wow-*` string literal (stale exemptions). */
    fun staleExemptions(repositoryRoot: File, allowed: Map<String, String> = ALLOWED): List<String> {
        val present = keywordLiterals(repositoryRoot).map { it.first }.toSet()
        return allowed.keys.filter { it !in present }.sorted()
    }

    /** Literals in [TEST_DSL_MIRROR] that are not declared in [DIALECT_OWNER]. */
    fun unregisteredLocalKeywords(repositoryRoot: File): List<String> {
        val dialectFile = File(repositoryRoot, DIALECT_OWNER)
        val mirrorFile = File(repositoryRoot, TEST_DSL_MIRROR)
        if (!dialectFile.isFile || !mirrorFile.isFile) return emptyList()
        val dialectKeywords = SourceLiteralRules.stringLiterals(dialectFile.readText())
            .map { it.second }
            .filter { EXACT_KEYWORD.matches(it) }
            .toSet()
        return SourceLiteralRules.stringLiterals(mirrorFile.readText())
            .filter { (_, text) -> EXACT_KEYWORD.matches(text) && text !in dialectKeywords }
            .map { (line, text) -> "$TEST_DSL_MIRROR:$line: \"$text\" is not declared in $DIALECT_OWNER" }
    }

    private fun keywordLiterals(repositoryRoot: File): List<Pair<String, Pair<Int, String>>> =
        productionSources(repositoryRoot).flatMap { file ->
            val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
            SourceLiteralRules.stringLiterals(file.readText())
                .filter { (_, text) -> KEYWORD_LITERAL.containsMatchIn(text) }
                .map { path to it }
        }
}
