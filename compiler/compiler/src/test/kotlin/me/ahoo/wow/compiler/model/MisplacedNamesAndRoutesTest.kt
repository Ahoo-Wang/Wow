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
 * Marks that bind nothing where an aggregate's model carries them: `@Name` on a handler of an aggregate (#7777), and a
 * service route's `@ServiceRoute` and `@RouteQuery`, which Wow 10 has and only a route takes (#7776).
 */
@OptIn(ExperimentalCompilerApi::class)
class MisplacedNamesAndRoutesTest {
    private val imports = """
        package sample

        import me.ahoo.wow.api.annotation.AfterCommand
        import me.ahoo.wow.api.annotation.AggregateId
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.Name
        import me.ahoo.wow.api.annotation.OnCommand
        import me.ahoo.wow.api.annotation.OnSourcing
        import me.ahoo.wow.api.annotation.RouteMethod
        import me.ahoo.wow.api.annotation.RouteQuery
        import me.ahoo.wow.api.annotation.ServiceRoute

        @CreateAggregate
        data class Open(@AggregateId val id: String)
        data class Opened(val id: String)
        data class Close(@AggregateId val id: String)
        data class Closed(val id: String)
        data class Audited(val id: String)
        data class Noted(val id: String)
    """.trimIndent()

    /** A root built from its state `AccountState`, with [root] and [state] as their further members, after [before]. */
    private fun separateState(root: String, state: String = "", before: String = "", base: String = ""): SourceFile =
        SourceFile.kotlin(
            "Account.kt",
            """
            |$imports
            |
            |$before
            |
            |@AggregateRoot
            |class Account(private val state: AccountState)$base {
            |    @OnCommand fun onOpen(command: Open): Opened = Opened(command.id)
            |    $root
            |}
            |
            |class AccountState {
            |    @OnSourcing fun onOpened(event: Opened) {}
            |    @OnSourcing fun onClosed(event: Closed) {}
            |    @OnSourcing fun onAudited(event: Audited) {}
            |    $state
            |}
            """.trimMargin(),
        )

    /** A root that is its own state, with [members] beside its command and sourcing functions. */
    private fun ownState(members: String): SourceFile = SourceFile.kotlin(
        "Account.kt",
        """
        |$imports
        |
        |@AggregateRoot
        |class Account {
        |    @OnCommand fun onOpen(command: Open): Opened = Opened(command.id)
        |    @OnSourcing fun onOpened(event: Opened) {}
        |    $members
        |}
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
    fun `a command function's Name should fail, saying what names a command`() {
        failing(separateState("@OnCommand @Name(\"shut\") fun onClose(command: Close): Closed = Closed(command.id)"))
            .assert().contains(
                "aggregate root Account's function onClose is annotated @Name, which names nothing there: a command " +
                    "function has no name, and a command is named by its class, or by @Name on its class; " +
                    SUBSCRIPTION,
            )
    }

    @Test
    fun `an after hook's Name should fail, saying what names the command it follows`() {
        failing(
            separateState(
                """
                @OnCommand fun onClose(command: Close): Closed = Closed(command.id)
                @Name("audit") @AfterCommand fun afterClose(command: Close): Audited = Audited(command.id)
                """.trimIndent(),
            ),
        ).assert().contains(
            "aggregate root Account's function afterClose is annotated @Name, which names nothing there: an after " +
                "hook has no name, and a command is named by its class, or by @Name on its class; $SUBSCRIPTION",
        )
    }

    @Test
    fun `a sourcing function's Name should fail on the state and on an own-state root, saying what names an event`() {
        failing(separateState("", state = "@Name(\"noted\") fun onSourcing(event: Noted) {}")).assert().contains(
            "state AccountState's function onSourcing is annotated @Name, which names nothing there: a sourcing " +
                "function has no name, and an event is named by its class, or by @Name on its class; $SUBSCRIPTION",
        )
        failing(ownState("@Name(\"closed\") @OnSourcing fun onClosed(event: Closed) {}")).assert().contains(
            "aggregate root Account's function onClosed is annotated @Name, which names nothing there: a sourcing " +
                "function has no name",
        )
    }

    @Test
    fun `a Name reached through an override should fail as the declared one does, once for a paired function`() {
        val base = """
            abstract class AccountBase {
                @OnCommand @Name("shut") abstract fun onClose(command: Close): Closed
            }
        """.trimIndent()
        failing(
            separateState(
                "override fun onClose(command: Close): Closed = Closed(command.id)",
                before = base,
                base = " : AccountBase()",
            ),
        ).assert().contains(
            "aggregate root Account's function onClose is annotated @Name, which names nothing there: a command " +
                "function has no name",
        )
        val messages = failing(ownState("@Name(\"both\") @OnCommand @AfterCommand fun onClose(command: Close) {}"))
        messages.assert().contains("Account's function onClose is both @OnCommand and @AfterCommand: ")
        Regex("is annotated @Name").findAll(messages).count().assert().isEqualTo(1)
    }

    @Test
    fun `a Name on the root, a command or an event should compile, naming it`() {
        compiling(
            SourceFile.kotlin(
                "Account.kt",
                """
                |$imports
                |
                |@Name("shut")
                |data class Shut(@AggregateId val id: String)
                |
                |@Name("account")
                |@AggregateRoot
                |class Account {
                |    @OnCommand fun onOpen(command: Open): Opened = Opened(command.id)
                |    @OnCommand fun onShut(command: Shut): Closed = Closed(command.id)
                |    @OnSourcing fun onOpened(event: Opened) {}
                |    fun onSourcing(event: Closed) {}
                |}
                """.trimMargin(),
            ),
        ).assert().doesNotContain("is annotated @Name")
    }

    @Test
    fun `a ServiceRoute on a root's or a state's function should fail, saying where a route is declared`() {
        val messages = failing(
            separateState(
                "@ServiceRoute(RouteMethod.GET, \"accounts\") suspend fun accounts(): List<Opened> = emptyList()",
                state = "@ServiceRoute(RouteMethod.GET, \"states\") suspend fun states(): List<Opened> = emptyList()",
            ),
        )
        messages.assert().contains(
            "aggregate root Account's function accounts is annotated @ServiceRoute, $ROUTE",
            "state AccountState's function states is annotated @ServiceRoute, $ROUTE",
        ).doesNotContain("which Wow 10 removed")
    }

    @Test
    fun `a RouteQuery on a handler's parameter should fail, naming the function it belongs to`() {
        failing(
            ownState(
                """
                @OnCommand fun onClose(command: Close, @RouteQuery("why") why: String?): Closed = Closed(command.id)
                @OnSourcing fun onClosed(event: Closed) {}
                """.trimIndent(),
            ),
        ).assert().contains(
            "aggregate root Account's function onClose's parameter why is annotated @RouteQuery, which only a " +
                "parameter of a @ServiceRoute function takes",
        ).doesNotContain("which Wow 10 removed")
    }

    private companion object {
        const val SUBSCRIPTION = "@Name names an aggregate, a command, an event or a processor on its class, and a " +
            "subscription handler (@OnEvent, @OnRejected, @OnCommitted, @OnSchedule) in its subscription, so remove it"
        const val ROUTE = "which only a service route takes: declare it on a suspend member of a class of its own " +
            "that the host provides (a bean), not on an aggregate, its state, a processor, a command or an event"
    }
}
