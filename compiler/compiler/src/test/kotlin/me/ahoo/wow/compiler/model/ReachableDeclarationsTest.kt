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
 * What the generated code constructs or calls, and what Jackson builds, is reachable (#9847).
 *
 * - An inner class (a Kotlin `inner class`, a Java nested class that is not `static`) needs an instance of the class
 *   around it. On `main`, an inner root, state or processor fails in generated source, and an inner command or event
 *   builds, and then Jackson cannot read it.
 * - A Java package-private or protected declaration is visible in its own package only. The model is generated in the
 *   root's package and the subscriptions in the processor's, so on `main` a state, a state constructor or a handler of
 *   another package with that visibility fails in generated source.
 */
@OptIn(ExperimentalCompilerApi::class)
class ReachableDeclarationsTest {
    /** A case: the module's [sources], and a fragment of the build's error; none for one that builds. */
    class Row(
        val name: String,
        val sources: List<SourceFile>,
        val problem: String?,
        val library: List<SourceFile> = emptyList(),
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `what the generated code and Jackson build is reachable`(row: Row) {
        val (_, result) = if (row.library.isEmpty()) {
            compileModel("generate", modelOptions(), *row.sources.toTypedArray())
        } else {
            compileModelAgainst("generate", modelOptions(), listOf(compileLibrary(*row.library.toTypedArray())), *row.sources.toTypedArray())
        }
        if (row.problem == null) {
            result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
            return
        }
        result.exitCode.assert().withFailMessage { result.messages }
            .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains(row.problem)
    }

    companion object {
        private const val IMPORTS = """package sample

import me.ahoo.wow.api.annotation.AggregateId
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.CreateAggregate
import me.ahoo.wow.api.annotation.MountedCommand
import me.ahoo.wow.api.annotation.OnEvent
import me.ahoo.wow.api.annotation.Projection
"""

        private fun kotlin(body: String) = SourceFile.kotlin("Cart.kt", IMPORTS + "\n" + body.trimIndent())

        private const val COMMAND = "@CreateAggregate data class OpenCart(@AggregateId val id: String)"
        private const val EVENT = "data class CartOpened(val id: String)"

        private const val ROOT = """
            @AggregateRoot
            class Cart {
                fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
                fun onSourcing(event: CartOpened) = Unit
            }
        """

        /** A root in `sample` built from the state `other.CartState`, written in Java as [state]. */
        private fun rootOfJavaState(state: String) = listOf(
            kotlin(
                """
                $COMMAND
                $EVENT

                @AggregateRoot
                class Cart(private val state: other.CartState) {
                    fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
                }
                """,
            ),
            SourceFile.java("other/CartState.java", "package other;\n\n" + state.trimIndent()),
        )

        private fun java(path: String, body: String) = SourceFile.java(path, body.trimIndent())

        /** A root in `sample` deciding `OpenCart` of [commands] into `CartOpened` of [events], each a nested name. */
        private fun rootOf(commands: String, events: String) = kotlin(
            """
            @AggregateRoot
            class Cart {
                fun onCommand(command: $commands.OpenCart): $events.CartOpened = $events.CartOpened(command.id)
                fun onSourcing(event: $events.CartOpened) = Unit
            }
            """,
        )

        private const val ROOT_OF_MARKS = """
            @AggregateRoot
            class Cart {
                fun onCommand(command: Marks.OpenCart): CartOpened = CartOpened(command.id)
                fun onSourcing(event: CartOpened) = Unit
            }
        """

        private const val ROOT_OF_BATCH = """
            @AggregateRoot
            class Cart {
                fun onCommand(command: Orders.Batch.OpenCart): CartOpened = CartOpened(command.id())
                fun onSourcing(event: CartOpened) = Unit
            }
        """

        private const val INNER_PAYLOAD = "is an inner class: Jackson builds it from its JSON"

        @Suppress("LongMethod") // The table's rows, whole.
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(
                "#9847 a Kotlin inner aggregate root",
                listOf(
                    kotlin(
                        """
                        $COMMAND
                        $EVENT

                        class Scope {
                            @AggregateRoot
                            inner class Cart {
                                fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
                                fun onSourcing(event: CartOpened) = Unit
                            }
                        }
                        """,
                    ),
                ),
                "aggregate root Cart is an inner class: the generated model constructs it",
            ),
            Row(
                "#9847 a Kotlin inner state",
                listOf(
                    kotlin(
                        """
                        $COMMAND
                        $EVENT

                        @AggregateRoot
                        class Cart(private val state: Scope.CartState) {
                            fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
                        }

                        class Scope {
                            inner class CartState {
                                fun onSourcing(event: CartOpened) = Unit
                            }
                        }
                        """,
                    ),
                ),
                "state CartState is an inner class: the generated model constructs it",
            ),
            Row(
                "#9847 a Kotlin inner processor",
                listOf(
                    kotlin(
                        """
                        $COMMAND
                        $EVENT
                        $ROOT

                        class Scope {
                            @Projection
                            inner class Totals {
                                @OnEvent
                                fun onEvent(event: CartOpened) = Unit
                            }
                        }
                        """,
                    ),
                ),
                "is an inner class: the generated subscriptions construct it",
            ),
            Row(
                "#9847 a Kotlin inner command",
                listOf(
                    kotlin(
                        """
                        $EVENT

                        class Commands {
                            @CreateAggregate
                            inner class OpenCart(@AggregateId val id: String)
                        }

                        @AggregateRoot
                        class Cart {
                            fun onCommand(command: Commands.OpenCart): CartOpened = CartOpened(command.id)
                            fun onSourcing(event: CartOpened) = Unit
                        }
                        """,
                    ),
                ),
                "OpenCart $INNER_PAYLOAD",
            ),
            Row(
                "#9847 a Kotlin inner event",
                listOf(
                    kotlin(
                        """
                        $COMMAND

                        class Events {
                            inner class CartOpened(val id: String)
                        }

                        @AggregateRoot
                        class Cart {
                            fun onCommand(command: OpenCart): Events.CartOpened = Events().CartOpened(command.id)
                            fun onSourcing(event: Events.CartOpened) = Unit
                        }
                        """,
                    ),
                ),
                "CartOpened $INNER_PAYLOAD",
            ),
            Row(
                "#9847 a Java nested command that is not static",
                listOf(
                    kotlin(
                        """
                        $EVENT

                        @AggregateRoot
                        class Cart {
                            fun onCommand(command: Orders.OpenCart): CartOpened = CartOpened(command.id)
                            fun onSourcing(event: CartOpened) = Unit
                        }
                        """,
                    ),
                    SourceFile.java(
                        "sample/Orders.java",
                        """
                        package sample;

                        import me.ahoo.wow.api.annotation.AggregateId;
                        import me.ahoo.wow.api.annotation.CreateAggregate;

                        public class Orders {
                            @CreateAggregate
                            public final class OpenCart {
                                @AggregateId public final String id;
                                public OpenCart(String id) { this.id = id; }
                            }
                        }
                        """.trimIndent(),
                    ),
                ),
                "OpenCart $INNER_PAYLOAD",
            ),
            Row(
                "a Java static nested command builds",
                listOf(
                    kotlin(
                        """
                        $EVENT

                        @AggregateRoot
                        class Cart {
                            fun onCommand(command: Orders.OpenCart): CartOpened = CartOpened(command.id)
                            fun onSourcing(event: CartOpened) = Unit
                        }
                        """,
                    ),
                    SourceFile.java(
                        "sample/Orders.java",
                        """
                        package sample;

                        import me.ahoo.wow.api.annotation.AggregateId;
                        import me.ahoo.wow.api.annotation.CreateAggregate;

                        public class Orders {
                            @CreateAggregate
                            public static final class OpenCart {
                                @AggregateId public final String id;
                                public OpenCart(String id) { this.id = id; }
                            }
                        }
                        """.trimIndent(),
                    ),
                ),
                null,
            ),
            Row(
                "a Java nested record command builds: a record is static",
                listOf(
                    kotlin(
                        """
                        $EVENT

                        @AggregateRoot
                        class Cart {
                            fun onCommand(command: Orders.OpenCart): CartOpened = CartOpened(command.id())
                            fun onSourcing(event: CartOpened) = Unit
                        }
                        """,
                    ),
                    SourceFile.java(
                        "sample/Orders.java",
                        """
                        package sample;

                        import me.ahoo.wow.api.annotation.AggregateId;
                        import me.ahoo.wow.api.annotation.CreateAggregate;

                        public class Orders {
                            @CreateAggregate
                            public record OpenCart(@AggregateId String id) { }
                        }
                        """.trimIndent(),
                    ),
                ),
                null,
            ),
            Row(
                "a Java class nested in an interface builds: it is static",
                listOf(
                    kotlin(
                        """
                        $EVENT

                        @AggregateRoot
                        class Cart {
                            fun onCommand(command: Orders.OpenCart): CartOpened = CartOpened(command.id)
                            fun onSourcing(event: CartOpened) = Unit
                        }
                        """,
                    ),
                    SourceFile.java(
                        "sample/Orders.java",
                        """
                        package sample;

                        import me.ahoo.wow.api.annotation.AggregateId;
                        import me.ahoo.wow.api.annotation.CreateAggregate;

                        public interface Orders {
                            @CreateAggregate
                            final class OpenCart {
                                @AggregateId public final String id;
                                public OpenCart(String id) { this.id = id; }
                            }
                        }
                        """.trimIndent(),
                    ),
                ),
                null,
            ),
            Row(
                "Java static nested classes of a library build: a command and an event read from the class path",
                listOf(rootOf("lib.Commands", "lib.Events")),
                null,
                library = listOf(
                    java(
                        "lib/Commands.java",
                        """
                        package lib;

                        import me.ahoo.wow.api.annotation.AggregateId;
                        import me.ahoo.wow.api.annotation.CreateAggregate;

                        public class Commands {
                            @CreateAggregate
                            public static final class OpenCart {
                                @AggregateId public final String id;
                                public OpenCart(String id) { this.id = id; }
                            }
                        }
                        """,
                    ),
                    java(
                        "lib/Events.java",
                        """
                        package lib;

                        public class Events {
                            public static final class CartOpened {
                                public final String id;
                                public CartOpened(String id) { this.id = id; }
                            }
                        }
                        """,
                    ),
                ),
            ),
            Row(
                "#9847 a Java nested command of a library that is not static",
                listOf(rootOf("lib.Commands", "sample")),
                "OpenCart $INNER_PAYLOAD",
                library = listOf(
                    java(
                        "lib/Commands.java",
                        """
                        package lib;

                        import me.ahoo.wow.api.annotation.AggregateId;
                        import me.ahoo.wow.api.annotation.CreateAggregate;

                        public class Commands {
                            @CreateAggregate
                            public final class OpenCart {
                                @AggregateId public final String id;
                                public OpenCart(String id) { this.id = id; }
                            }
                        }
                        """,
                    ),
                    java(
                        "sample/CartOpened.java",
                        """
                        package sample;

                        public final class CartOpened {
                            public final String id;
                            public CartOpened(String id) { this.id = id; }
                        }
                        """,
                    ),
                ),
            ),
            Row(
                "a Java class nested in an annotation type builds: it is static",
                listOf(
                    kotlin(EVENT + "\n" + ROOT_OF_MARKS),
                    java(
                        "sample/Marks.java",
                        """
                        package sample;

                        import me.ahoo.wow.api.annotation.AggregateId;
                        import me.ahoo.wow.api.annotation.CreateAggregate;

                        public @interface Marks {
                            @CreateAggregate
                            final class OpenCart {
                                @AggregateId public final String id;
                                public OpenCart(String id) { this.id = id; }
                            }
                        }
                        """,
                    ),
                ),
                null,
            ),
            Row(
                "a Java record nested in an inner class builds: it is static",
                listOf(
                    kotlin(EVENT + "\n" + ROOT_OF_BATCH),
                    java(
                        "sample/Orders.java",
                        """
                        package sample;

                        import me.ahoo.wow.api.annotation.AggregateId;
                        import me.ahoo.wow.api.annotation.CreateAggregate;

                        public class Orders {
                            public class Batch {
                                @CreateAggregate
                                public record OpenCart(@AggregateId String id) { }
                            }
                        }
                        """,
                    ),
                ),
                null,
            ),
            Row(
                "#9847 a Kotlin inner mounted command",
                listOf(
                    kotlin(
                        """
                        $COMMAND
                        $EVENT
                        $ROOT

                        class Mounts {
                            @MountedCommand(aggregate = "cart")
                            inner class MarkCart(val id: String)
                        }
                        """,
                    ),
                ),
                "mounted command MarkCart is an inner class: Jackson builds it from its JSON",
            ),
            Row(
                "#9847 a Kotlin inner event of a sealed type",
                listOf(
                    kotlin(
                        """
                        $COMMAND

                        sealed interface CartEvent
                        class Events {
                            inner class CartOpened(val id: String) : CartEvent
                        }

                        @AggregateRoot
                        class Cart {
                            fun onCommand(command: OpenCart): CartEvent = Events().CartOpened(command.id)
                            fun onSourcing(event: CartEvent) = Unit
                        }
                        """,
                    ),
                ),
                "CartOpened $INNER_PAYLOAD",
            ),
            Row(
                "a public Java state of another package builds: its implicit constructor is public",
                rootOfJavaState(
                    """
                    public class CartState {
                        public void onSourcing(sample.CartOpened event) { }
                    }
                    """,
                ),
                null,
            ),
            Row(
                "a processor's default handler of a Java interface of another package builds: it is public",
                listOf(
                    kotlin(
                        """
                        $COMMAND
                        $EVENT
                        $ROOT

                        @Projection
                        class Totals : base.Counting
                        """,
                    ),
                    java(
                        "base/Counting.java",
                        """
                        package base;

                        import me.ahoo.wow.api.annotation.OnEvent;

                        public interface Counting {
                            @OnEvent
                            default void onEvent(sample.CartOpened event) { }
                        }
                        """,
                    ),
                ),
                null,
            ),
            Row(
                "#9847 a package-private Java state of another package",
                rootOfJavaState(
                    """
                    class CartState {
                        public CartState() { }
                        public void onSourcing(sample.CartOpened event) { }
                    }
                    """,
                ),
                "state CartState is package-private in package other: the generated model constructs it",
            ),
            Row(
                "#9847 a Java state declared in a package-private class of another package",
                listOf(
                    kotlin(
                        """
                        $COMMAND
                        $EVENT

                        @AggregateRoot
                        class Cart(private val state: other.Scope.CartState) {
                            fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
                        }
                        """,
                    ),
                    java(
                        "other/Scope.java",
                        """
                        package other;

                        class Scope {
                            public static class CartState {
                                public CartState() { }
                                public void onSourcing(sample.CartOpened event) { }
                            }
                        }
                        """,
                    ),
                ),
                "state CartState is declared in Scope, package-private in package other: the generated model " +
                    "constructs it",
            ),
            Row(
                "#9847 a Java state of another package with a package-private constructor",
                rootOfJavaState(
                    """
                    public class CartState {
                        CartState() { }
                        public void onSourcing(sample.CartOpened event) { }
                    }
                    """,
                ),
                "state CartState's constructor CartState() is package-private in package other: the generated model, " +
                    "in package sample, calls it",
            ),
            Row(
                "#9847 a Java state of another package with a package-private sourcing function",
                rootOfJavaState(
                    """
                    public class CartState {
                        void onSourcing(sample.CartOpened event) { }
                    }
                    """,
                ),
                "onSourcing is package-private in package other: the generated model, in package sample, calls it",
            ),
            Row(
                "#9847 a Java state of another package with a protected sourcing function",
                rootOfJavaState(
                    """
                    public class CartState {
                        protected void onSourcing(sample.CartOpened event) { }
                    }
                    """,
                ),
                "onSourcing is protected in package other: the generated model, in package sample, calls it",
            ),
            Row(
                "a Java state of the root's package with package-private members builds, as before",
                listOf(
                    kotlin(
                        """
                        $COMMAND
                        $EVENT

                        @AggregateRoot
                        class Cart(private val state: CartState) {
                            fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
                        }
                        """,
                    ),
                    SourceFile.java(
                        "sample/CartState.java",
                        """
                        package sample;

                        public class CartState {
                            CartState() { }
                            void onSourcing(CartOpened event) { }
                        }
                        """.trimIndent(),
                    ),
                ),
                null,
            ),
            Row(
                "#9847 a processor's handler inherited from a Java base of another package, protected",
                listOf(
                    kotlin(
                        """
                        $COMMAND
                        $EVENT
                        $ROOT

                        @Projection
                        class Totals : base.Counting()
                        """,
                    ),
                    SourceFile.java(
                        "base/Counting.java",
                        """
                        package base;

                        import me.ahoo.wow.api.annotation.OnEvent;

                        public abstract class Counting {
                            @OnEvent
                            protected void onEvent(sample.CartOpened event) { }
                        }
                        """.trimIndent(),
                    ),
                ),
                "onEvent is protected in package base: the generated subscriptions, in package sample, call it",
            ),
        )
    }
}
