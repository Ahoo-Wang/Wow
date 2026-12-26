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
import me.ahoo.wow.manifest.Manifest
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/**
 * `@AggregateRoot(accessRevision)` (#7379) reaches the generated model alone: the Manifest fragment does not hold it,
 * so the Manifest compatibility gate sees no change when it is raised or lowered.
 */
@OptIn(ExperimentalCompilerApi::class)
class AccessRevisionTest {
    private fun ledger(arguments: String) = SourceFile.kotlin(
        "Ledger.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.Access
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.BoundedContext

        @BoundedContext(name = "bank")
        object BankContext

        data class Open(val id: String, val branch: String)
        data class Opened(val id: String, val branch: String)

        class LedgerState(val id: String) {
            @Access
            var branch: String = ""
                private set

            fun onSourcing(event: Opened) {
                branch = event.branch
            }
        }

        @AggregateRoot($arguments)
        class Ledger(private val state: LedgerState) {
            fun onCommand(command: Open): Opened = Opened(command.id, command.branch)
        }

        @AggregateRoot
        class Account(val id: String) {
            fun onCommand(command: Open): Opened = Opened(command.id, command.branch)
            fun onSourcing(event: Opened) = Unit
        }
        """.trimIndent(),
    )

    private fun KotlinCompilation.generated(name: String): String =
        workingDir.walkTopDown().single { it.name == name }.readText()

    private fun KotlinCompilation.fragment(): String = workingDir.walkTopDown()
        .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
        .readText()

    @Test
    fun `@AggregateRoot(accessRevision) should reach the generated model, and the fragment not at all`() {
        val (raised, raisedResult) = compileModel("generate", ledger("accessRevision = 2"))
        raisedResult.exitCode.assert().withFailMessage { raisedResult.messages }
            .isEqualTo(KotlinCompilation.ExitCode.OK)
        raised.generated("LedgerModel.kt").assert().contains("accessRevision(2)")
        raised.generated("AccountModel.kt").assert().doesNotContain("accessRevision(")

        val (plain, plainResult) = compileModel("generate", ledger(""))
        plainResult.exitCode.assert().withFailMessage { plainResult.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        plain.generated("LedgerModel.kt").assert().doesNotContain("accessRevision(")
        raised.fragment().assert().isEqualTo(plain.fragment())
    }

    @Test
    fun `an access revision below 1 should be a problem`() {
        val (_, result) = compileModel("generate", ledger("accessRevision = 0"))
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains("@AggregateRoot(accessRevision) is 0: an access revision starts at 1")
    }
}
