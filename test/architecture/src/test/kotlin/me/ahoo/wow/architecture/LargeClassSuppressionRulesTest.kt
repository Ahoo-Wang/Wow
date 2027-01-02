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
import me.ahoo.wow.architecture.ArchitectureFixtures.writeSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LargeClassSuppressionRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    @Test
    fun `every LargeClass suppression in main sources should carry a cohesive rationale comment`() {
        LargeClassSuppressionRules.scannedFileCount(repositoryRoot).assert().isGreaterThan(500)
        LargeClassSuppressionRules.violations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `sources without a suppression should pass`(@TempDir root: File) {
        val sample = WowProject("sample", "sample")
        LargeClassSuppressionRules.scannedFileCount(root, listOf(sample)).assert().isZero()
        root.writeSource(sample.dir, "me/ahoo/wow/sample/Small.kt", "package me.ahoo.wow.sample\n\nclass Small\n")
        LargeClassSuppressionRules.scannedFileCount(root, listOf(sample)).assert().isOne()
        LargeClassSuppressionRules.sites(root, listOf(sample)).assert().isEmpty()
        LargeClassSuppressionRules.violations(root, listOf(sample)).assert().isEmpty()
    }

    @Test
    fun `only a line comment in the exact form beside the annotation should explain it`(@TempDir root: File) {
        val sample = WowProject("sample", "sample")
        val reason = "LargeClass: one-lock — one monitor"
        listOf(
            """@Suppress("LargeClass") // $reason""" to true,
            """@kotlin.Suppress("LargeClass") // $reason""" to true,
            """@file:kotlin.Suppress("LargeClass") // $reason""" to true,
            """@Suppress("LargeClass") /* a // b */ // $reason""" to true,
            "// $reason\n\n@Suppress(\"LargeClass\")" to true,
            "@Suppress(\n    // $reason\n    \"LargeClass\",\n)" to true,
            "@Suppress(\n    \"LargeClass\",\n) // $reason" to false,
            """@kotlin.Suppress("LargeClass")""" to false,
            """@file:kotlin.Suppress("LargeClass")""" to false,
            """@Suppress("LargeClass") // LargeClass: one-lock -- one monitor""" to false,
            """@Suppress("LargeClass") // LargeClass: one-lock —""" to false,
            """@Suppress("LargeClass") // see // $reason""" to false,
            """@Suppress("LargeClass", "// $reason")""" to false,
            """@Suppress("LargeClass") /* // $reason */""" to false,
            "@Suppress(\"LargeClass\") /* // $reason\n*/" to false,
            "val text = \"// $reason\"\n@Suppress(\"LargeClass\")" to false,
            "val size = 1 // $reason\n@Suppress(\"LargeClass\")" to false,
        ).forEach { (source, explained) ->
            root.writeSource(sample.dir, "me/ahoo/wow/sample/Sample.kt", "$source\nclass Sample\n")
            LargeClassSuppressionRules.sites(root, listOf(sample)).assert().describedAs(source).hasSize(1)
            LargeClassSuppressionRules.violations(root, listOf(sample)).isEmpty()
                .assert().describedAs(source).isEqualTo(explained)
        }

        // The suppression that a comment inside the annotation names is none.
        root.writeSource(
            sample.dir,
            "me/ahoo/wow/sample/Sample.kt",
            "@Suppress(\"LongMethod\" /* previously \"LargeClass\" */)\nclass Sample\n",
        )
        LargeClassSuppressionRules.sites(root, listOf(sample)).assert().isEmpty()
    }

    @Test
    fun `unexplained or invalid LargeClass suppressions should fail while valid rationales and literals pass`(
        @TempDir root: File,
    ) {
        val sample = WowProject("sample", "sample")
        root.writeSource(
            sample.dir,
            "me/ahoo/wow/sample/Allowed.kt",
            """
            package me.ahoo.wow.sample
            @Suppress("LargeClass") // LargeClass: one-lock — single state machine monitor
            class InlineReason
            // LargeClass: one-grammar — recursive SQL filter compiler
            @Suppress("CyclomaticComplexMethod", "LargeClass")
            class PrecedingLineReason
            class LiteralOnly {
                val text = "@Suppress(\"LargeClass\")"
            }
            """.trimIndent(),
        )
        LargeClassSuppressionRules.violations(root, listOf(sample)).assert().isEmpty()

        root.writeSource(
            sample.dir,
            "me/ahoo/wow/sample/Bare.kt",
            """
            package me.ahoo.wow.sample
            @Suppress("LargeClass")
            class Bare
            """.trimIndent(),
        )
        root.writeSource(
            sample.dir,
            "me/ahoo/wow/sample/BadCategory.kt",
            """
            package me.ahoo.wow.sample
            @Suppress("LargeClass") // LargeClass: legacy — split later
            class BadCategory
            """.trimIndent(),
        )
        LargeClassSuppressionRules.violations(root, listOf(sample)).assert().hasSize(2)
    }

    @Test
    fun `file and multi-line suppressions should need a rationale of their own`(@TempDir root: File) {
        val sample = WowProject("sample", "sample")
        root.writeSource(
            sample.dir,
            "me/ahoo/wow/sample/Sites.kt",
            """
            @file:Suppress("LargeClass")
            package me.ahoo.wow.sample
            @Suppress("LargeClass") // LargeClass: one-table — conformance matrix
            @Suppress("LargeClass")
            class NotItsOwn
            @Suppress(
                "LargeClass", // LargeClass: one-lock — the line of the literal counts
            )
            class MultiLine
            // @Suppress("LargeClass")
            @Suppress("LongMethod")
            class NoSite
            """.trimIndent(),
        )
        val path = "sample/src/main/kotlin/me/ahoo/wow/sample/Sites.kt"
        LargeClassSuppressionRules.sites(root, listOf(sample)).assert()
            .containsExactly("$path:1", "$path:3", "$path:4", "$path:7")
        LargeClassSuppressionRules.violations(root, listOf(sample)).map { it.substringBefore(": ") }.assert()
            .containsExactly("$path:1", "$path:4")
    }

    @Test
    fun `a grouped file annotation and a Kotlin source beside Java's should need a rationale`(@TempDir root: File) {
        val sample = WowProject("sample", "sample")
        root.writeSource(
            sample.dir,
            "me/ahoo/wow/sample/Grouped.kt",
            "@file:[JvmName(\"Queries\") Suppress(\"LargeClass\")]\n\npackage me.ahoo.wow.sample\n",
        )
        File(root, "sample/src/main/java/me/ahoo/wow/sample/BesideJava.kt").apply {
            parentFile.mkdirs()
            writeText("package me.ahoo.wow.sample\n\n@Suppress(\"LargeClass\")\nclass BesideJava\n")
        }
        LargeClassSuppressionRules.scannedFileCount(root, listOf(sample)).assert().isEqualTo(2)
        LargeClassSuppressionRules.violations(root, listOf(sample)).map { it.substringBefore(": ") }.assert()
            .containsExactly(
                "sample/src/main/java/me/ahoo/wow/sample/BesideJava.kt:3",
                "sample/src/main/kotlin/me/ahoo/wow/sample/Grouped.kt:1",
            )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
