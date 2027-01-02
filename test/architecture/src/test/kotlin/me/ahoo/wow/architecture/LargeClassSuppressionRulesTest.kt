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
        LargeClassSuppressionRules.scannedFileCount(root).assert().isZero()
        root.writeSource(MODULE, "me/ahoo/wow/sample/Small.kt", "package me.ahoo.wow.sample\n\nclass Small\n")
        LargeClassSuppressionRules.scannedFileCount(root).assert().isOne()
        LargeClassSuppressionRules.sites(root).assert().isEmpty()
        LargeClassSuppressionRules.violations(root).assert().isEmpty()
    }

    @Test
    fun `only a line comment in the exact form beside the annotation should explain it`(@TempDir root: File) {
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
            root.writeSource(MODULE, "me/ahoo/wow/sample/Sample.kt", "$source\nclass Sample\n")
            LargeClassSuppressionRules.sites(root).assert().describedAs(source).hasSize(1)
            LargeClassSuppressionRules.violations(root).isEmpty()
                .assert().describedAs(source).isEqualTo(explained)
        }
    }

    @Test
    fun `only a LargeClass literal that a Suppress annotation takes should be a site`(@TempDir root: File) {
        val raw = "\"\"\""
        listOf(
            "val plain = \"LargeClass\"" to 0,
            "val raw = $raw@Suppress(\"LargeClass\")$raw" to 0,
            "val escaped = \"@Suppress(\\\"LargeClass\\\")\"" to 0,
            "// @Suppress(\"LargeClass\")" to 0,
            "@Suppress(\"LongMethod\" /* previously \"LargeClass\" */)" to 0,
            "@Suppress(\"not \\\"LargeClass\\\"\")" to 0,
            "@JvmName(\"LargeClass\")" to 0,
            "@Suppress(\"LongMethod\") val plain = \"LargeClass\"" to 0,
            "@file:[JvmName(\"LargeClass\") Suppress(\"LongMethod\")]" to 0,
            "@file:[Suppress(\"LongMethod\") JvmName(\"LargeClass\")]" to 0,
            "@sample.Suppress(\"LargeClass\")" to 0,
            "@Suppress(names = [\"LargeClass\"])" to 1,
            "@Suppress(\"\", \"LargeClass\")" to 1,
            "@Suppress(${raw}LargeClass$raw)" to 1,
            "@get:Suppress(\"LargeClass\")" to 1,
            "@file : kotlin . Suppress /* why */ (\"LargeClass\")" to 1,
            "@[Suppress(\"LargeClass\")]" to 1,
            "@file:[JvmName(\"Queries\") kotlin.Suppress(\"LargeClass\")]" to 1,
            "@file:[JvmName(\"]\") JvmMultifileClass Suppress(\"LongMethod\", \"LargeClass\")]" to 1,
        ).forEach { (source, sites) ->
            root.writeSource(MODULE, "me/ahoo/wow/sample/Sample.kt", "$source\n")
            LargeClassSuppressionRules.sites(root).assert().describedAs(source).hasSize(sites)
            LargeClassSuppressionRules.violations(root).assert().describedAs(source).hasSize(sites)
        }
    }

    @Test
    fun `unexplained or invalid LargeClass suppressions should fail while valid rationales and literals pass`(
        @TempDir root: File,
    ) {
        root.writeSource(
            MODULE,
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
                val plain = "LargeClass"
                val raw = ${"\"\"\""}@Suppress("LargeClass")${"\"\"\""}
            }
            """.trimIndent(),
        )
        LargeClassSuppressionRules.violations(root).assert().isEmpty()

        root.writeSource(
            MODULE,
            "me/ahoo/wow/sample/Bare.kt",
            """
            package me.ahoo.wow.sample
            @Suppress("LargeClass")
            class Bare
            """.trimIndent(),
        )
        root.writeSource(
            MODULE,
            "me/ahoo/wow/sample/BadCategory.kt",
            """
            package me.ahoo.wow.sample
            @Suppress("LargeClass") // LargeClass: legacy — split later
            class BadCategory
            """.trimIndent(),
        )
        LargeClassSuppressionRules.violations(root).assert().hasSize(2)
    }

    @Test
    fun `file and multi-line suppressions should need a rationale of their own`(@TempDir root: File) {
        root.writeSource(
            MODULE,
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
        LargeClassSuppressionRules.sites(root).assert()
            .containsExactly("$path:1", "$path:3", "$path:4", "$path:7")
        LargeClassSuppressionRules.violations(root).map { it.substringBefore(": ") }.assert()
            .containsExactly("$path:1", "$path:4")
    }

    @Test
    fun `a grouped file annotation and a Kotlin source beside Java's should need a rationale`(@TempDir root: File) {
        root.writeSource(
            MODULE,
            "me/ahoo/wow/sample/Grouped.kt",
            "@file:[JvmName(\"Queries\") Suppress(\"LargeClass\")]\n\npackage me.ahoo.wow.sample\n",
        )
        File(root, "sample/src/main/java/me/ahoo/wow/sample/BesideJava.kt").apply {
            parentFile.mkdirs()
            writeText("package me.ahoo.wow.sample\n\n@Suppress(\"LargeClass\")\nclass BesideJava\n")
        }
        LargeClassSuppressionRules.scannedFileCount(root).assert().isEqualTo(2)
        LargeClassSuppressionRules.violations(root).map { it.substringBefore(": ") }.assert()
            .containsExactly(
                "sample/src/main/java/me/ahoo/wow/sample/BesideJava.kt:3",
                "sample/src/main/kotlin/me/ahoo/wow/sample/Grouped.kt:1",
            )
    }

    @Test
    fun `standalone src main trees outside root projects should be scanned while evals and build outputs are skipped`(
        @TempDir root: File,
    ) {
        File(root, "test/publication-consumer/catalog-domain/src/main/kotlin/com/example/Product.kt").apply {
            parentFile.mkdirs()
            writeText("package com.example\n@Suppress(\"LargeClass\")\nclass Product\n")
        }
        File(root, "test/benchmarks/axon-server/src/main/kotlin/me/ahoo/wow/benchmark/axon/Account.kt").apply {
            parentFile.mkdirs()
            writeText("package me.ahoo.wow.benchmark.axon\n@Suppress(\"LargeClass\")\nclass Account\n")
        }
        File(root, "skills/wow-migrate/evals/sample/src/main/kotlin/Legacy.kt").apply {
            parentFile.mkdirs()
            writeText("@Suppress(\"LargeClass\")\nclass Legacy\n")
        }
        File(root, "core/kernel/build/generated/src/main/kotlin/Gen.kt").apply {
            parentFile.mkdirs()
            writeText("@Suppress(\"LargeClass\")\nclass Gen\n")
        }
        LargeClassSuppressionRules.scannedFileCount(root).assert().isEqualTo(2)
        LargeClassSuppressionRules.violations(root).map { it.substringBefore(": ") }.assert()
            .containsExactly(
                "test/benchmarks/axon-server/src/main/kotlin/me/ahoo/wow/benchmark/axon/Account.kt:2",
                "test/publication-consumer/catalog-domain/src/main/kotlin/com/example/Product.kt:2",
            )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"

        /** The module the sources of a test are written into. */
        const val MODULE = "sample"
    }
}
