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
 * A function of an aggregate is one handler: a command function, an after hook or a sourcing function, never two of
 * them, declared on the function or on the one it overrides (#7750, #7751).
 */
@OptIn(ExperimentalCompilerApi::class)
class HandlerPairsTest {
    private val imports = """
        package sample

        import me.ahoo.wow.api.annotation.AfterCommand
        import me.ahoo.wow.api.annotation.AggregateId
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.OnCommand
        import me.ahoo.wow.api.annotation.OnSourcing

        @CreateAggregate
        data class Open(@AggregateId val id: String)
        data class Opened(val id: String)
        data class Close(@AggregateId val id: String)
        data class Closed(val id: String)
        data class Audited(val id: String)
        data class Noted(val id: String)
    """.trimIndent()

    /** A root that is its own state, with [members] beside its command and sourcing functions, after [before]. */
    private fun ownState(members: String, before: String = "", base: String = ""): SourceFile = SourceFile.kotlin(
        "Account.kt",
        """
        |$imports
        |
        |$before
        |
        |@AggregateRoot
        |class Account$base {
        |    @OnCommand fun onOpen(command: Open): Opened = Opened(command.id)
        |    @OnSourcing fun onOpened(event: Opened) {}
        |    $members
        |}
        """.trimMargin(),
    )

    /** A root built from its state `AccountState`, with [root] and [state] as their further members. */
    private fun separateState(root: String, state: String = "", before: String = ""): SourceFile = SourceFile.kotlin(
        "Account.kt",
        """
        |$imports
        |
        |$before
        |
        |@AggregateRoot
        |class Account(private val state: AccountState) {
        |    @OnCommand fun onOpen(command: Open): Opened = Opened(command.id)
        |    $root
        |}
        |
        |class AccountState {
        |    @OnSourcing fun onOpened(event: Opened) {}
        |    fun onSourcing(event: Closed) {}
        |    fun onSourcing(event: Audited) {}
        |    $state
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
    fun `a root's function that is both OnCommand and AfterCommand should fail, naming both`() {
        failing(
            separateState("@OnCommand @AfterCommand fun onClose(command: Close): Closed = Closed(command.id)"),
        ).assert().contains(
            "the aggregate root Account's function onClose is both @OnCommand and @AfterCommand: $COMMAND and " +
                "$AFTER, so declare them as two functions",
        )
        failing(
            ownState("@OnCommand @AfterCommand fun onClose(command: Close): Closed = Closed(command.id)"),
        ).assert().contains("Account's function onClose is both @OnCommand and @AfterCommand: ")
    }

    @Test
    fun `an own-state root's function that is both OnCommand and OnSourcing should fail, naming both`() {
        failing(ownState("@OnCommand @OnSourcing fun onClosed(event: Closed) {}")).assert().contains(
            "the aggregate root Account's function onClosed is both @OnCommand and @OnSourcing: $COMMAND and " +
                "$SOURCING, so declare them as two functions",
        ).doesNotContain("command Closed has a String property id")
    }

    @Test
    fun `an own-state root's function that is both AfterCommand and OnSourcing should fail, naming both`() {
        failing(ownState("@AfterCommand @OnSourcing fun onAudited(event: Audited) {}")).assert().contains(
            "the aggregate root Account's function onAudited is both @AfterCommand and @OnSourcing: $AFTER and " +
                "$SOURCING, so declare them as two functions",
        ).doesNotContain("which no command function of the aggregate takes")
    }

    @Test
    fun `a function with all three annotations should fail, naming each pair`() {
        failing(ownState("@OnCommand @AfterCommand @OnSourcing fun all(event: Closed) {}")).assert().contains(
            "Account's function all is both @OnCommand and @AfterCommand: ",
            "Account's function all is both @OnCommand and @OnSourcing: ",
            "Account's function all is both @AfterCommand and @OnSourcing: ",
        )
    }

    @Test
    fun `an own-state root's function named onSourcing and annotated OnCommand should fail, naming both`() {
        failing(ownState("@OnCommand fun onSourcing(command: Close): Closed = Closed(command.id)")).assert().contains(
            "the aggregate root Account's function onSourcing is both @OnCommand and named onSourcing: ",
        )
    }

    @Test
    fun `a pair reached through an override should fail as the declared pair does`() {
        val base = """
            abstract class AccountBase {
                @OnCommand @AfterCommand abstract fun onClose(command: Close): Closed
                @OnCommand @OnSourcing abstract fun onClosed(event: Closed)
                @AfterCommand @OnSourcing abstract fun onAudited(event: Audited)
                @OnSourcing open fun mixed(event: Noted) {}
            }
        """.trimIndent()
        failing(
            ownState(
                """
                override fun onClose(command: Close): Closed = Closed(command.id)
                override fun onClosed(event: Closed) {}
                override fun onAudited(event: Audited) {}
                @OnCommand override fun mixed(event: Noted) {}
                """.trimIndent(),
                before = base,
                base = " : AccountBase()",
            ),
        ).assert().contains(
            "Account's function onClose is both @OnCommand and @AfterCommand: ",
            "Account's function onClosed is both @OnCommand and @OnSourcing: ",
            "Account's function onAudited is both @AfterCommand and @OnSourcing: ",
            "Account's function mixed is both @OnCommand and @OnSourcing: ",
        )
    }

    @Test
    fun `a separate-state aggregate should keep its refusals by class, with no pair of its own`() {
        val messages = failing(
            separateState(
                root = "@OnCommand @OnSourcing fun onClose(command: Close): Closed = Closed(command.id)",
                state = "@AfterCommand @OnSourcing fun onAuditedToo(event: Audited) {}",
            ),
        )
        messages.assert().contains(
            "the aggregate root Account's function onClose is annotated @OnSourcing: sourcing functions are the " +
                "state's, so move it to AccountState",
            "the state AccountState's function onAuditedToo is annotated @AfterCommand: after hooks are the " +
                "aggregate root's, so move it to Account",
        ).doesNotContain("is both @")
    }

    @Test
    fun `separate handlers of one command or one event should compile`() {
        compiling(
            separateState(
                """
                @OnCommand fun onClose(command: Close): Closed = Closed(command.id)
                @AfterCommand fun afterClose(command: Close): Audited = Audited(command.id)
                """.trimIndent(),
            ),
        ).assert().doesNotContain("is both @")
        compiling(
            ownState(
                """
                @OnCommand fun onClose(command: Close): Closed = Closed(command.id)
                @AfterCommand fun afterClose(command: Close): Audited = Audited(command.id)
                @OnSourcing fun onClosed(event: Closed) {}
                fun onSourcing(event: Audited) {}
                """.trimIndent(),
            ),
        ).assert().doesNotContain("is both @")
    }

    private companion object {
        const val COMMAND = "a command function decides a command"
        const val AFTER = "an after hook runs once a command function has decided"
        const val SOURCING = "a sourcing function applies an event to the state"
    }
}
