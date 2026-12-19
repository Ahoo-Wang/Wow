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
 * An inner class (a Kotlin `inner class`, a Java nested class that is not `static`) needs an instance of the class
 * around it, which neither the generated code nor Jackson has (#9847). On `main` an inner root, state or processor
 * fails in generated source, and an inner command, event or mounted command builds and then cannot be read.
 */
class InnerClassesTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `what the generated code and Jackson build is reachable`(row: ReachabilityRow) = row.check()

    companion object {
        @Suppress("LongMethod") // The table's rows, whole.
        @JvmStatic
        fun rows(): List<ReachabilityRow> = with(ReachabilityFixtures) {
            listOf(
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
                    "a Java enum nested in a class builds: it is static",
                    listOf(
                        kotlin(
                            """
                            $COMMAND

                            @AggregateRoot
                            class Cart {
                                fun onCommand(command: OpenCart): Events.CartOpened = Events.CartOpened.OPENED
                                fun onSourcing(event: Events.CartOpened) = Unit
                            }
                            """,
                        ),
                        java(
                            "sample/Events.java",
                            """
                            package sample;

                            public class Events {
                                public enum CartOpened { OPENED }
                            }
                            """,
                        ),
                    ),
                    null,
                ),
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
                ReachabilityRow(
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
            )
        }
    }
}
