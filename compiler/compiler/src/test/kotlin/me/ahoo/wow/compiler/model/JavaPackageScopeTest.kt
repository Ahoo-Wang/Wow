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
 * A Java package-private or protected declaration is visible in its own package only (#9847, #10019). The model is
 * generated in the root's package and the subscriptions in the processor's, so a state, constructor, handler,
 * `@AggregateId`/`@OccurredAt` field without a public getter, `@Access` member, or `@Upgrade` static method of another
 * package with that visibility is refused by the compiler before generated source would fail.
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
                ReachabilityRow(
                    "#10019 a package-private Java @AggregateId field of another package without a getter",
                    listOf(
                        kotlin(
                            """
                            $EVENT

                            @AggregateRoot
                            class Cart {
                                fun onCommand(command: cmds.OpenCart): CartOpened = CartOpened("1")
                                fun onSourcing(event: CartOpened) = Unit
                            }
                            """,
                        ),
                        java(
                            "cmds/OpenCart.java",
                            """
                            package cmds;

                            import me.ahoo.wow.api.annotation.AggregateId;
                            import me.ahoo.wow.api.annotation.CreateAggregate;

                            @CreateAggregate
                            public final class OpenCart {
                                @AggregateId
                                String id;
                            }
                            """,
                        ),
                    ),
                    "command OpenCart's @AggregateId property id is package-private in package cmds: the generated " +
                        "model, in package sample, reads it, so it is public",
                ),
                ReachabilityRow(
                    "#10019 a protected Java @AggregateId field of another package without a getter",
                    listOf(
                        kotlin(
                            """
                            $EVENT

                            @AggregateRoot
                            class Cart {
                                fun onCommand(command: cmds.OpenCart): CartOpened = CartOpened("1")
                                fun onSourcing(event: CartOpened) = Unit
                            }
                            """,
                        ),
                        java(
                            "cmds/OpenCart.java",
                            """
                            package cmds;

                            import me.ahoo.wow.api.annotation.AggregateId;
                            import me.ahoo.wow.api.annotation.CreateAggregate;

                            @CreateAggregate
                            public final class OpenCart {
                                @AggregateId
                                protected String id;
                            }
                            """,
                        ),
                    ),
                    "command OpenCart's @AggregateId property id is protected in package cmds: the generated " +
                        "model, in package sample, reads it, so it is public",
                ),
                ReachabilityRow(
                    "a package-private Java @AggregateId field of another package with a public getter builds",
                    listOf(
                        kotlin(
                            """
                            $EVENT

                            @AggregateRoot
                            class Cart {
                                fun onCommand(command: cmds.OpenCart): CartOpened = CartOpened(command.id)
                                fun onSourcing(event: CartOpened) = Unit
                            }
                            """,
                        ),
                        java(
                            "cmds/OpenCart.java",
                            """
                            package cmds;

                            import me.ahoo.wow.api.annotation.AggregateId;
                            import me.ahoo.wow.api.annotation.CreateAggregate;

                            @CreateAggregate
                            public final class OpenCart {
                                @AggregateId
                                String id;

                                public String getId() {
                                    return id;
                                }
                            }
                            """,
                        ),
                    ),
                    null,
                ),
                ReachabilityRow(
                    "#10019 a package-private Java @OccurredAt field of another package without a getter",
                    listOf(
                        kotlin(
                            """
                            $EVENT

                            @AggregateRoot
                            class Cart {
                                fun onCommand(command: cmds.OpenCart): CartOpened = CartOpened(command.id)
                                fun onSourcing(event: CartOpened) = Unit
                            }
                            """,
                        ),
                        java(
                            "cmds/OpenCart.java",
                            """
                            package cmds;

                            import me.ahoo.wow.api.annotation.AggregateId;
                            import me.ahoo.wow.api.annotation.CreateAggregate;
                            import me.ahoo.wow.api.annotation.OccurredAt;

                            @CreateAggregate
                            public final class OpenCart {
                                @AggregateId
                                public String id;
                                @OccurredAt
                                long occurredAt;
                            }
                            """,
                        ),
                    ),
                    "command OpenCart's @OccurredAt property occurredAt is package-private in package cmds: the " +
                        "generated model, in package sample, reads it, so it is public",
                ),
                ReachabilityRow(
                    "a package-private Java @OccurredAt field of another package with a public getter builds",
                    listOf(
                        kotlin(
                            """
                            $EVENT

                            @AggregateRoot
                            class Cart {
                                fun onCommand(command: cmds.OpenCart): CartOpened = CartOpened(command.id)
                                fun onSourcing(event: CartOpened) = Unit
                            }
                            """,
                        ),
                        java(
                            "cmds/OpenCart.java",
                            """
                            package cmds;

                            import me.ahoo.wow.api.annotation.AggregateId;
                            import me.ahoo.wow.api.annotation.CreateAggregate;
                            import me.ahoo.wow.api.annotation.OccurredAt;

                            @CreateAggregate
                            public final class OpenCart {
                                @AggregateId
                                public String id;
                                @OccurredAt
                                long occurredAt;

                                public long getOccurredAt() {
                                    return occurredAt;
                                }
                            }
                            """,
                        ),
                    ),
                    null,
                ),
                ReachabilityRow(
                    "#10019 a package-private Java @Access function of another package",
                    rootOfJavaState(
                        """
                        import me.ahoo.wow.api.annotation.Access;

                        public class CartState {
                            @Access
                            String region() {
                                return "eu";
                            }

                            public void onSourcing(sample.CartOpened event) { }
                        }
                        """,
                    ),
                    "@Access function region is package-private in package other: the generated model, in package " +
                        "sample, calls it, so it is public",
                ),
                ReachabilityRow(
                    "#10019 a protected Java @Access function of another package",
                    rootOfJavaState(
                        """
                        import me.ahoo.wow.api.annotation.Access;

                        public class CartState {
                            @Access
                            protected String region() {
                                return "eu";
                            }

                            public void onSourcing(sample.CartOpened event) { }
                        }
                        """,
                    ),
                    "@Access function region is protected in package other: the generated model, in package sample, " +
                        "calls it, so it is public",
                ),
                ReachabilityRow(
                    "a public Java @Access getter of another package reading a package-private field builds",
                    rootOfJavaState(
                        """
                        import me.ahoo.wow.api.annotation.Access;

                        public class CartState {
                            String region = "eu";

                            @Access
                            public String getRegion() {
                                return region;
                            }

                            public void onSourcing(sample.CartOpened event) { }
                        }
                        """,
                    ),
                    null,
                ),
                ReachabilityRow(
                    "#10019 a package-private Java @Upgrade static method of another package",
                    listOf(
                        kotlin(
                            """
                            import me.ahoo.wow.api.annotation.Revision

                            $COMMAND
                            @Revision(2) data class CartOpened(val id: String)
                            $ROOT
                            """,
                        ),
                        java(
                            "other/CartUpgrades.java",
                            """
                            package other;

                            import me.ahoo.wow.api.annotation.Upgrade;
                            import tools.jackson.databind.node.ObjectNode;

                            public class CartUpgrades {
                                @Upgrade(event = sample.CartOpened.class, from = 1)
                                static ObjectNode fromV1(ObjectNode node) {
                                    return node;
                                }
                            }
                            """,
                        ),
                    ),
                    "upgrade other.CartUpgrades.fromV1 is package-private in package other: the generated model, in " +
                        "package sample, calls it, so it is public",
                ),
                ReachabilityRow(
                    "#10019 a public Java @Upgrade static method in a package-private class of another package",
                    listOf(
                        kotlin(
                            """
                            import me.ahoo.wow.api.annotation.Revision

                            $COMMAND
                            @Revision(2) data class CartOpened(val id: String)
                            $ROOT
                            """,
                        ),
                        java(
                            "other/CartUpgrades.java",
                            """
                            package other;

                            import me.ahoo.wow.api.annotation.Upgrade;
                            import tools.jackson.databind.node.ObjectNode;

                            class CartUpgrades {
                                @Upgrade(event = sample.CartOpened.class, from = 1)
                                public static ObjectNode fromV1(ObjectNode node) {
                                    return node;
                                }
                            }
                            """,
                        ),
                    ),
                    "upgrade other.CartUpgrades.fromV1 is declared in CartUpgrades, package-private in package " +
                        "other: the generated model, in package sample, calls it, so it is public",
                ),
                ReachabilityRow(
                    "a package-private Java @Upgrade static method in the root's own package builds",
                    listOf(
                        kotlin(
                            """
                            import me.ahoo.wow.api.annotation.Revision

                            $COMMAND
                            @Revision(2) data class CartOpened(val id: String)
                            $ROOT
                            """,
                        ),
                        java(
                            "sample/CartUpgrades.java",
                            """
                            package sample;

                            import me.ahoo.wow.api.annotation.Upgrade;
                            import tools.jackson.databind.node.ObjectNode;

                            public class CartUpgrades {
                                @Upgrade(event = CartOpened.class, from = 1)
                                static ObjectNode fromV1(ObjectNode node) {
                                    return node;
                                }
                            }
                            """,
                        ),
                    ),
                    null,
                ),
            )
        }
    }
}
