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
 * `@ExperimentalWowApi` is a Wow 10 mark, which a domain that uses an experimental surface may carry to pass its
 * opt-in on: the model's checks take it as they take `@InternalWowApi`, not as an annotation Wow 10 removed.
 */
@OptIn(ExperimentalCompilerApi::class)
class ExperimentalMarksTest {
    @Test
    fun `a command, an event, a handler and a processor marked ExperimentalWowApi should compile`() {
        val source = SourceFile.kotlin(
            "Account.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.ExperimentalWowApi
            import me.ahoo.wow.api.annotation.OnCommand
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.OnSourcing
            import me.ahoo.wow.api.annotation.Projection

            @ExperimentalWowApi
            @CreateAggregate
            data class Open(@AggregateId val id: String)

            @ExperimentalWowApi
            data class Opened(val id: String)

            @OptIn(ExperimentalWowApi::class)
            @AggregateRoot
            class Account {
                @ExperimentalWowApi
                @OnCommand
                fun onOpen(command: Open): Opened = Opened(command.id)

                @ExperimentalWowApi
                @OnSourcing
                fun onOpened(event: Opened) {}
            }

            @ExperimentalWowApi
            @Projection
            class AccountProjection {
                @OnEvent
                fun onOpened(event: Opened) {}
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().doesNotContain("@ExperimentalWowApi, which Wow 10 removed")
    }
}
