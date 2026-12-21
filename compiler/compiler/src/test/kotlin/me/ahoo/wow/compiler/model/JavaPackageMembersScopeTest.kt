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

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Java package-private and protected reachability across packages (#10019) for the four member sites outside
 * [JavaPackageScopeTest]: `@AggregateId` fields, `@OccurredAt` fields, `@Access` members, and `@Upgrade` static
 * methods.
 */
class JavaPackageMembersScopeTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `java command, access, and upgrade members respect package scope`(row: ReachabilityRow) {
        row.check()
    }

    companion object {
        @Suppress("LongMethod") // The table's rows, whole.
        @JvmStatic
        fun rows(): List<ReachabilityRow> = with(ReachabilityFixtures) {
            listOf(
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
                    "#10019 an unmarked package-private Java id field of another package is reported as not visible",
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

                            import me.ahoo.wow.api.annotation.CreateAggregate;

                            @CreateAggregate
                            public final class OpenCart {
                                String id;
                            }
                            """,
                        ),
                    ),
                    "not visible to the generated model",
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
                    "#10019 a private Java @Upgrade static method of another package reports private once",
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
                                private static ObjectNode fromV1(ObjectNode node) {
                                    return node;
                                }
                            }
                            """,
                        ),
                    ),
                    "upgrade other.CartUpgrades.fromV1 is private: the generated model calls it",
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
