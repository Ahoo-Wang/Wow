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

package me.ahoo.wow.compiler.model

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import me.ahoo.wow.compiler.model.aggregate.ErrorCodeResolver
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * #7315: a module's `@ErrorCode` reaches the Manifest with its declared code and status whatever its aggregate's
 * package is named and however its source ends its lines. A local code of an aggregate in a package Kotlin quotes (`in`
 * is a keyword) got no code at all, and a source with Windows line endings could have the code of an earlier constant
 * of the same name read for it.
 */
@OptIn(ExperimentalCompilerApi::class)
class ErrorCodeSourcesTest {
    private val context = SourceFile.kotlin(
        "OrdersContext.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.BoundedContext

        @BoundedContext(name = "orders")
        object OrdersContext
        """.trimIndent(),
    )

    private fun fragment(compilation: KotlinCompilation): Manifest {
        val file = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.parentFile.invariantSeparatorsPath.endsWith(Manifest.FRAGMENT_DIRECTORY) }
        return ManifestTree.read(jacksonObjectMapper().readValue(file, Map::class.java), ManifestTree.REFUSE)
    }

    private fun errorsOf(vararg sources: SourceFile): List<ErrorManifest> {
        val (compilation, result) = compileModel("generate", context, *sources)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        return fragment(compilation).contexts.single().errors
    }

    @Test
    fun `a local code of an aggregate in a package Kotlin quotes should be qualified with its aggregate`() {
        val cart = SourceFile.kotlin(
            "Cart.kt",
            """
            package `in`.co.acme

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.ErrorCode
            import me.ahoo.wow.api.decide.Decision

            @CreateAggregate
            data class OpenCart(@me.ahoo.wow.api.annotation.AggregateId val id: String)
            data class CartOpened(val id: String)

            @AggregateRoot
            class Cart {
                fun onCommand(command: OpenCart): Decision = Decision.reject(Errors.EMPTY, "empty")
                fun onSourcing(event: CartOpened) = Unit

                object Errors {
                    @ErrorCode(description = "Nothing in it", status = 409)
                    const val EMPTY = "empty"
                }
            }
            """.trimIndent(),
        )
        errorsOf(cart).assert().containsExactly(ErrorManifest("orders.cart.empty", 409, "Nothing in it"))
    }

    @Test
    fun `a source with Windows line endings should have each code read from its own declaration`() {
        // A hundred lines before an earlier constant of the same name: counted one character short each, the search
        // for the second started before the first.
        val text = "package sample\n\nimport me.ahoo.wow.api.annotation.ErrorCode\n" +
            "// a line\n".repeat(LINES) +
            "object Other { const val EMPTY = \"orders.other\" }\n" +
            "object Errors { @ErrorCode(status = 409) const val EMPTY = \"orders.empty\" }\n"
        // Kept as written: trimming the indent would join the lines with \n again.
        val errors = SourceFile.kotlin("Errors.kt", text.replace("\n", "\r\n"), trimIndent = false)
        errorsOf(errors).assert().containsExactly(ErrorManifest("orders.empty", 409))
    }

    @Test
    fun `a literal should be read at its own line whichever line break the source uses`() {
        val lines = listOf(
            "// a line",
            "object Other { const val EMPTY = \"a.other\" }",
            "object A {",
            "    const val EMPTY = \"a.empty\"",
            "    const val NEXT = \"a.next\"",
            "}",
        )
        val at = lines.size - 2
        listOf("\n", "\r\n", "\r").forEach { lineBreak ->
            val source = (List(LINES) { lines.first() } + lines).joinToString(lineBreak)
            val shown = lineBreak.replace("\r", "CR").replace("\n", "LF")
            ErrorCodeResolver.literal(source, LINES + at, "EMPTY").assert().describedAs(shown).isEqualTo("a.empty")
            ErrorCodeResolver.literal(source, LINES + at + 1, "NEXT").assert().describedAs(shown).isEqualTo("a.next")
        }
    }

    @Test
    fun `a line past the end of the source should read no literal`() {
        ErrorCodeResolver.literal("object A {\r\n    const val X = \"a.x\"\r\n}", LINES, "X").assert().isNull()
    }

    @Test
    fun `a Java error code concatenated across lines should fail the compilation instead of truncating`() {
        val javaErrors = SourceFile.java(
            "OrderErrors.java",
            """
            package sample;

            import me.ahoo.wow.api.annotation.ErrorCode;

            public final class OrderErrors {
                @ErrorCode(description = "Out of stock.")
                public static final String OUT_OF_STOCK = "shop.out"
                    + "_of_stock";

                @ErrorCode(description = "Comment before plus.")
                public static final String COMMENTED = "shop.com" // split
                    + "_mented";

                @ErrorCode(description = "Block comment before plus.")
                public static final String BLOCKED = "shop.block" /* split */ + "_ed";
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", context, javaErrors)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains(
            "@ErrorCode property sample.OrderErrors.OUT_OF_STOCK must be initialized with a string literal without templates",
            "@ErrorCode property sample.OrderErrors.COMMENTED must be initialized with a string literal without templates",
            "@ErrorCode property sample.OrderErrors.BLOCKED must be initialized with a string literal without templates",
        )
        ManifestFragmentFixtures.fragments(compilation).assert().isEmpty()
    }

    @Test
    fun `a Java error code with trailing comments or a semicolon on the next line should still be read`() {
        val javaErrors = SourceFile.java(
            "FormattedErrors.java",
            """
            package sample;

            import me.ahoo.wow.api.annotation.ErrorCode;

            public final class FormattedErrors {
                @ErrorCode(status = 409)
                public static final String HELD = "orders.held"
                    // trailing comment
                    ;

                @ErrorCode(status = 400)
                public static final String CLOSED = "orders.closed" /* inline */ ;
            }
            """.trimIndent(),
        )
        errorsOf(javaErrors).assert().containsExactly(
            ErrorManifest("orders.closed", 400),
            ErrorManifest("orders.held", 409),
        )
    }

    @Test
    fun `literal end detection should handle trivia, comments, and EOF for both Kotlin and Java`() {
        // Kotlin: trailing tab/block comment/newline/EOF/brace accepted; block comment before + or unclosed rejected.
        ErrorCodeResolver.literal("const val X = \"a.x\"\t/* ok */", 1, "X").assert().isEqualTo("a.x")
        ErrorCodeResolver.literal("const val X = \"a.x\" /* ok */\nconst val Y = \"a.y\"", 1, "X").assert()
            .isEqualTo("a.x")
        ErrorCodeResolver.literal("const val X = \"a.x\" /* split */ + \"b\"", 1, "X").assert().isNull()
        ErrorCodeResolver.literal("const val X = \"a.x\" /* unclosed", 1, "X").assert().isNull()

        // Java: multiline semicolon after CR/LF and comments accepted; missing semicolon, brace, or + rejected.
        ErrorCodeResolver.literal("String X = \"a.x\"\r\n\t// note\r\n\t;", 1, "X", java = true).assert()
            .isEqualTo("a.x")
        ErrorCodeResolver.literal("String X = \"a.x\"\r\n+ \"b\";", 1, "X", java = true).assert().isNull()
        ErrorCodeResolver.literal("String X = \"a.x\" // note", 1, "X", java = true).assert().isNull()
        ErrorCodeResolver.literal("String X = \"a.x\" }", 1, "X", java = true).assert().isNull()
        ErrorCodeResolver.literal("String X = \"a.x\" /* unclosed", 1, "X", java = true).assert().isNull()
    }

    @Test
    fun `a Java error code field with multiple declarators should read every declarator`() {
        val javaErrors = SourceFile.java(
            "PairedErrors.java",
            """
            package sample;

            import me.ahoo.wow.api.annotation.ErrorCode;

            public final class PairedErrors {
                @ErrorCode(status = 409)
                public static final String HELD = "orders.held", CLOSED = "orders.closed";

                @ErrorCode(status = 400)
                public static final String
                    FIRST = "orders.first", // SECOND = "orders.fake"
                    /* SECOND = "orders.fake2" */
                    SECOND = "orders.second",
                    THIRD =
                        "orders.third";

                @ErrorCode(description = "Named like the annotation parameter", status = 422)
                public static final String description = "orders.description";
            }
            """.trimIndent(),
        )
        errorsOf(javaErrors).assert().containsExactly(
            ErrorManifest("orders.closed", 409),
            ErrorManifest("orders.description", 422, "Named like the annotation parameter"),
            ErrorManifest("orders.first", 400),
            ErrorManifest("orders.held", 409),
            ErrorManifest("orders.second", 400),
            ErrorManifest("orders.third", 400),
        )
    }

    @Test
    fun `a Java multi-declarator field should refuse only non-literal or uninitialized declarators`() {
        val javaErrors = SourceFile.java(
            "MixedDeclarators.java",
            """
            package sample;

            import me.ahoo.wow.api.annotation.ErrorCode;

            public final class MixedDeclarators {
                @ErrorCode(status = 409)
                public static final String BAD_FIRST = "orders." + "bad", GOOD_SECOND = "orders.good";

                @ErrorCode(status = 409)
                public static final String GOOD_FIRST = "orders.ok", BAD_SECOND = "orders."
                    + "split";

                @ErrorCode(status = 409)
                public static final String DEFERRED;

                static {
                    DEFERRED = "orders.deferred";
                }
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", context, javaErrors)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains(
                "@ErrorCode property sample.MixedDeclarators.BAD_FIRST must be initialized with a string literal without templates"
            )
            .contains(
                "@ErrorCode property sample.MixedDeclarators.BAD_SECOND must be initialized with a string literal without templates"
            )
            .contains(
                "@ErrorCode property sample.MixedDeclarators.DEFERRED must be initialized with a string literal without templates"
            )
            .doesNotContain("GOOD_FIRST")
            .doesNotContain("GOOD_SECOND")
        ManifestFragmentFixtures.fragments(compilation).assert().isEmpty()
    }

    @Test
    fun `Java declarator scanner should skip literals, text blocks, chars, calls and reject malformed sources`() {
        val quote = "\""
        val triple = quote.repeat(3)
        val bs = "\\"
        // Skips escaped quotes in strings, text blocks with escapes, and char literals inside calls before finding B.
        ErrorCodeResolver.literal(
            "String A = ${quote}B = ${bs}${quote}fake${bs}${quote}$quote, B = ${quote}orders.b$quote;",
            1,
            "B",
            java = true,
        ).assert().isEqualTo("orders.b")
        ErrorCodeResolver.literal(
            "String A = $triple\nB = ${bs}${quote}fake${bs}${quote}\n$triple, B = ${quote}orders.b$quote;",
            1,
            "B",
            java = true,
        ).assert().isEqualTo("orders.b")
        ErrorCodeResolver.literal(
            "String A = String.valueOf(')'), B = ${quote}orders.b$quote;",
            1,
            "B",
            java = true,
        ).assert().isEqualTo("orders.b")
        ErrorCodeResolver.literal(
            "String A = String.valueOf('$bs''), B = ${quote}orders.b$quote;",
            1,
            "B",
            java = true,
        ).assert().isEqualTo("orders.b")
        // Skips identifiers inside parenthesized expressions (such as same-line annotations or calls).
        ErrorCodeResolver.literal(
            "@ErrorCode(description = ${quote}ignored$quote) public static final String description = ${quote}orders.d$quote;",
            1,
            "description",
            java = true,
        ).assert().isEqualTo("orders.d")
        // Same-name enclosing token before the field does not stop scanning; uninitialized declarator does.
        ErrorCodeResolver.literal("class X { String X = ${quote}orders.x$quote; }", 1, "X", java = true)
            .assert().isEqualTo("orders.x")
        ErrorCodeResolver.literal("String X;", 1, "X", java = true).assert().isNull()
        ErrorCodeResolver.literal("String X, Y = ${quote}orders.y$quote;", 1, "X", java = true).assert().isNull()
        // Unclosed trivia, strings, text blocks, or missing/truncated declarator return null cleanly.
        ErrorCodeResolver.literal("/* unclosed", 1, "X", java = true).assert().isNull()
        ErrorCodeResolver.literal("String X /* unclosed", 1, "X", java = true).assert().isNull()
        ErrorCodeResolver.literal("String X = /* unclosed", 1, "X", java = true).assert().isNull()
        ErrorCodeResolver.literal("String X", 1, "X", java = true).assert().isNull()
        ErrorCodeResolver.literal("String A = ${quote}unclosed", 1, "B", java = true).assert().isNull()
        ErrorCodeResolver.literal("String A = ${triple}unclosed", 1, "B", java = true).assert().isNull()
        ErrorCodeResolver.literal("String A = ${quote}orders.a$quote;   ", 1, "B", java = true).assert().isNull()
        ErrorCodeResolver.literal("String A = ${quote}orders.a$quote;", 1, "B", java = true).assert().isNull()
    }

    private companion object {
        const val LINES = 100
    }
}
