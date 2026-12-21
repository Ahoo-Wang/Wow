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

import com.tschuchort.compiletesting.SourceFile
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * A Java package-private or protected declaration is visible in its own package only (#9847). The model is generated
 * in the root's package and the subscriptions in the processor's, so on `main` a state, a state constructor or a
 * handler of another package with that visibility fails in generated source.
 */
class JavaPackageScopeTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `what the generated code and Jackson build is reachable`(row: ReachabilityRow) = row.check()

    companion object {
        @Suppress("LongMethod") // The table's rows, whole.
        @JvmStatic
        fun rows(): List<ReachabilityRow> = with(ReachabilityFixtures) {
            listOf(
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
                    "a Java state of another package whose package-private constructor is of no form, as before",
                    rootOfJavaState(
                        """
                        public class CartState {
                            CartState(int count) { }
                            public void onSourcing(sample.CartOpened event) { }
                        }
                        """,
                    ),
                    "the state CartState needs a constructor ()",
                ),
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
}
