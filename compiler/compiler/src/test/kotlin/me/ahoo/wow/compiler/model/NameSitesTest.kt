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
import org.junit.jupiter.api.Test

/**
 * `@Name` is taken where something reads it, the class of an aggregate, a command, an event or a processor and a
 * subscription handler, and refused at every other site the model's checks see, saying what names the thing there
 * (#7777).
 */
@OptIn(ExperimentalCompilerApi::class)
class NameSitesTest {
    private val imports = """
        package sample

        import me.ahoo.wow.api.annotation.AggregateId
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.Name
        import me.ahoo.wow.api.annotation.OnCommand
        import me.ahoo.wow.api.annotation.OnEvent
        import me.ahoo.wow.api.annotation.OnSourcing
        import me.ahoo.wow.api.annotation.Projection
        import me.ahoo.wow.api.annotation.Revision
        import me.ahoo.wow.api.annotation.RouteMethod
        import me.ahoo.wow.api.annotation.ServiceRoute
        import me.ahoo.wow.api.annotation.Upgrade
        import tools.jackson.databind.node.ObjectNode
    """.trimIndent()

    /**
     * An aggregate built from its state, with [command], [event], [root] and [state] as their further members, the
     * state marked [stateMark] and extending [stateBase], the root extending [base], [upgrade] the event's second upgrade, and [after] after it.
     */
    private fun model(
        command: String = "",
        event: String = "",
        root: String = "",
        state: String = "",
        stateMark: String = "",
        stateBase: String = "",
        base: String = "",
        upgrade: String = "@Upgrade(event = Opened::class, from = 2)\nfun addTag(node: ObjectNode): ObjectNode = node",
        after: String = "",
    ): SourceFile = SourceFile.kotlin(
        "Account.kt",
        """
        |$imports
        |
        |@CreateAggregate
        |data class Open(@AggregateId val id: String) {
        |    $command
        |}
        |
        |@Revision(3)
        |data class Opened(val id: String) {
        |    $event
        |}
        |
        |@AggregateRoot
        |class Account(private val state: AccountState)$base {
        |    @OnCommand fun onOpen(command: Open): Opened = Opened(command.id)
        |    $root
        |}
        |
        |$stateMark
        |class AccountState$stateBase {
        |    @OnSourcing fun onOpened(event: Opened) {}
        |    $state
        |}
        |
        |@Upgrade(event = Opened::class, from = 1)
        |fun addNote(node: ObjectNode): ObjectNode = node.put("note", "")
        |
        |$upgrade
        |
        |$after
        """.trimMargin(),
    )

    private fun failing(source: SourceFile): String {
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }
            .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        return result.messages
    }

    private fun compiling(source: SourceFile): String {
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        return result.messages
    }

    @Test
    fun `a separate state class's Name should fail, saying what names a state`() {
        failing(model(stateMark = "@Name(\"acct\")")).assert().contains(
            "state AccountState is annotated @Name, which names nothing there: a state is named by its aggregate, " +
                "and @Name on the aggregate root names it; $TAIL",
        )
    }

    @Test
    fun `a Name on a function of the root or the state that is no handler should fail`() {
        failing(
            model(
                root = "@Name(\"tag\") fun tag(): String = \"t\"",
                state = "@Name(\"size\") fun size(): Int = 0",
            ),
        ).assert().contains(
            "aggregate root Account's function tag is annotated @Name, which names nothing there: $NO_HANDLER; $TAIL",
            "state AccountState's function size is annotated @Name, which names nothing there: $NO_HANDLER; $TAIL",
        )
    }

    @Test
    fun `a Name on a function of a command or an event class should fail, saying what names the class`() {
        failing(
            model(command = "@Name(\"key\") fun key(): String = id", event = "@Name(\"key\") fun key(): String = id"),
        ).assert().contains(
            "command Open's function key is annotated @Name, which names nothing there: a command's function has no " +
                "name, and the command is named by its class, or by @Name on its class; $TAIL",
            "event Opened's function key is annotated @Name, which names nothing there: an event's function has no " +
                "name, and the event is named by its class, or by @Name on its class; $TAIL",
        )
    }

    @Test
    fun `a Name on a processor's function that is no handler should fail, and on its handler compile`() {
        val projection = """
            @Name("audit")
            @Projection
            class AuditProjection {
                @Name("opened")
                @OnEvent
                fun onOpened(event: Opened) {}

                @Name("helper")
                fun helper(): String = "h"
            }
        """.trimIndent()
        val messages = failing(model(after = projection))
        messages.assert().contains(
            "processor AuditProjection's function helper is annotated @Name, which names nothing there: a " +
                "processor's function that is no handler has no name; $TAIL",
        )
        Regex("is annotated @Name").findAll(messages).count().assert().isEqualTo(1)
    }

    @Test
    fun `a Name on a service route's function should fail, saying the route's name is its annotation's`() {
        val routes = """
            class AccountRoutes {
                @Name("list")
                @ServiceRoute(RouteMethod.GET, "accounts")
                suspend fun accounts(): List<Opened> = emptyList()
            }
        """.trimIndent()
        failing(model(after = routes)).assert().contains(
            "service route AccountRoutes.accounts is annotated @Name, which names nothing there: a service route is " +
                "named by its @ServiceRoute's name, else by its function's name; $TAIL",
        )
    }

    @Test
    fun `a Name on an upgrade function should fail, saying what an upgrade is read by`() {
        val upgrade = """
            object Upgrades {
                @Name("note")
                @Upgrade(event = Opened::class, from = 2)
                @JvmStatic
                fun noted(node: ObjectNode): ObjectNode = node
            }
        """.trimIndent()
        failing(model(upgrade = upgrade)).assert().contains(
            "upgrade sample.Upgrades.noted is annotated @Name, which names nothing there: an upgrade has no name, " +
                "and its @Upgrade's event and from say which payload it upgrades; $TAIL",
        )
    }

    @Test
    fun `a handler inherited from a base class with its Name should fail as a declared one does`() {
        val base = """
            open class AccountBase {
                @Name("tagged")
                @OnCommand
                fun onTag(command: Tag): Opened = Opened(command.id)
            }

            data class Tag(@AggregateId val id: String)
        """.trimIndent()
        failing(model(base = " : AccountBase()", after = base)).assert().contains(
            "aggregate root Account's function onTag is annotated @Name, which names nothing there: a command " +
                "function has no name, and a command is named by its class, or by @Name on its class; $TAIL",
        )
    }

    @Test
    fun `a sourcing function the state inherits from a base class with its Name should fail as the state's`() {
        val base = """
            open class AccountStateBase {
                @Name("tagged")
                @OnSourcing
                fun onTagged(event: Tagged) {}
            }

            data class Tag(@AggregateId val id: String)
            data class Tagged(val id: String)
        """.trimIndent()
        failing(
            model(
                root = "@OnCommand fun onTag(command: Tag): Tagged = Tagged(command.id)",
                stateBase = " : AccountStateBase()",
                after = base,
            ),
        ).assert().contains(
            "state AccountState's function onTagged is annotated @Name, which names nothing there: a sourcing " +
                "function has no name, and an event is named by its class, or by @Name on its class; $TAIL",
        )
    }

    @Test
    fun `a Name on a command, an event, a processor and its handler should compile`() {
        val named = """
            @Name("shut")
            data class Shut(@AggregateId val id: String)

            @Name("shutDown")
            data class ShutDown(val id: String)

            @Name("audit")
            @Projection
            class AuditProjection {
                @Name("opened")
                @OnEvent
                fun onOpened(event: Opened) {}
            }
        """.trimIndent()
        compiling(
            model(
                root = "@OnCommand fun onShut(command: Shut): ShutDown = ShutDown(command.id)",
                state = "@OnSourcing fun onShutDown(event: ShutDown) {}",
                after = named,
            ),
        ).assert().doesNotContain("is annotated @Name")
    }

    private companion object {
        const val TAIL = "@Name names an aggregate, a command, an event or a processor on its class, and a " +
            "subscription handler (@OnEvent, @OnRejected, @OnCommitted, @OnSchedule) in its subscription, so remove it"
        const val NO_HANDLER = "a function of an aggregate that is no handler has no name"
    }
}
