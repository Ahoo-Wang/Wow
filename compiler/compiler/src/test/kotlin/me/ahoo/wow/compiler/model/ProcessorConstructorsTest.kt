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
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The constructor the generated subscriptions build a processor with is the one its source determines (#9848): its
 * Kotlin primary constructor; else its only public constructor; else its only non-private one. A processor whose
 * source determines none, with two public constructors, is refused: on `main` the first declared was called. Each
 * parameter of the constructor is a dependency the host gives, one with a default value included.
 */
@OptIn(ExperimentalCompilerApi::class)
class ProcessorConstructorsTest {
    /**
     * A case: the processor `Totals` as [processor] (Java when [java]), and whether its generated subscription asks the
     * host for a `Clock` ([clock]), or the problem the build reports.
     */
    class Row(
        val name: String,
        val processor: String,
        val java: Boolean,
        val clock: Boolean = true,
        val problem: String? = null,
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a processor is built with the constructor its source determines`(row: Row) {
        val processor = if (row.java) {
            SourceFile.java(
                "sample/Totals.java",
                """
                package sample;

                import java.time.Clock;
                import me.ahoo.wow.api.annotation.OnEvent;
                import me.ahoo.wow.api.annotation.Projection;

                @Projection
                public class Totals {
                    ${row.processor.trimIndent()}

                    @OnEvent
                    public void onEvent(CartOpened event) { }
                }
                """.trimIndent(),
            )
        } else {
            SourceFile.kotlin(
                "Totals.kt",
                """
                package sample

                import java.time.Clock
                import me.ahoo.wow.api.annotation.OnEvent
                import me.ahoo.wow.api.annotation.Projection

                ${row.processor.trimIndent()}
                """.trimIndent(),
            )
        }
        val (compilation, result) = compileModel("generate", modelOptions(), CART, processor)
        if (row.problem != null) {
            result.exitCode.assert().withFailMessage { result.messages }
                .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
            result.messages.assert().contains(row.problem)
            return
        }
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val generated = compilation.workingDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && "ksp" in it.path }
            .joinToString("\n") { it.readText() }
        val asksForClock = "dependencies.get(java.time.Clock::class.javaObjectType" in generated
        asksForClock.assert().withFailMessage { generated }.isEqualTo(row.clock)
    }

    companion object {
        private val CART = SourceFile.kotlin(
            "Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate data class OpenCart(@AggregateId val id: String)
            data class CartOpened(val id: String)

            @AggregateRoot
            class Cart {
                fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
                fun onSourcing(event: CartOpened) = Unit
            }
            """.trimIndent(),
        )

        private const val UNDETERMINED = "processor Totals has the constructors Totals(), Totals(java.time.Clock), and " +
            "its source does not say which the generated subscriptions call"

        @Suppress("LongMethod") // The table's rows, whole.
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(
                "#9848 a Java processor's public constructor, beside a package-private one declared first",
                """
                Totals() { this(Clock.systemUTC()); }
                public Totals(Clock clock) { }
                """,
                java = true,
            ),
            Row(
                "#9848 a Java processor's public constructor, beside a private one declared first",
                """
                private Totals() { this(Clock.systemUTC()); }
                public Totals(Clock clock) { }
                """,
                java = true,
            ),
            Row(
                "#9848 a Java processor's only non-private constructor, beside a private one declared first",
                """
                private Totals(String unused) { this(Clock.systemUTC()); }
                Totals(Clock clock) { }
                """,
                java = true,
            ),
            Row(
                "#9848 a Java processor with two public constructors is refused",
                """
                public Totals() { this(Clock.systemUTC()); }
                public Totals(Clock clock) { }
                """,
                java = true,
                problem = "$UNDETERMINED: leave one public, the others private or package-private",
            ),
            Row(
                "#9848 a Java processor of two package-private constructors and no public one is refused",
                """
                Totals() { this(Clock.systemUTC()); }
                Totals(Clock clock) { }
                """,
                java = true,
                problem = UNDETERMINED,
            ),
            Row(
                "a Java processor's one private constructor is refused, as before",
                "private Totals(Clock clock) { }",
                java = true,
                problem = "processor Totals's constructor is private: the generated subscriptions construct it",
            ),
            Row(
                "a Java processor's one constructor, as before",
                "public Totals(Clock clock) { }",
                java = true,
            ),
            Row(
                "#9848 a Kotlin processor of secondary constructors only: the public one",
                """
                @Projection
                class Totals {
                    internal constructor() : this(Clock.systemUTC())
                    constructor(clock: Clock)

                    @OnEvent
                    fun onEvent(event: CartOpened) = Unit
                }
                """,
                java = false,
            ),
            Row(
                "#9848 a Kotlin processor of two public secondary constructors is refused",
                """
                @Projection
                class Totals {
                    constructor() : this(Clock.systemUTC())
                    constructor(clock: Clock)

                    @OnEvent
                    fun onEvent(event: CartOpened) = Unit
                }
                """,
                java = false,
                problem = "$UNDETERMINED: leave one public, the others private or internal",
            ),
            Row(
                "a Kotlin primary constructor, beside a public secondary one, as before",
                """
                @Projection
                class Totals(private val clock: Clock) {
                    constructor() : this(Clock.systemUTC())

                    @OnEvent
                    fun onEvent(event: CartOpened) = Unit
                }
                """,
                java = false,
            ),
            Row(
                "a parameter with a default value is asked of the host, as before",
                """
                @Projection
                class Totals(private val clock: Clock = Clock.systemUTC()) {
                    @OnEvent
                    fun onEvent(event: CartOpened) = Unit
                }
                """,
                java = false,
            ),
        )
    }
}
