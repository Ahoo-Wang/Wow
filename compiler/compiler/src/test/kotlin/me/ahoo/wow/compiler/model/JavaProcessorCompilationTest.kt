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
 * Verifies KSP2 compiles Java `@Saga`, `@Reactor`, and `@Projection` processors whose `@OnEvent` methods are discovered
 * both via their class-level kind annotation and via their handler's `parentDeclaration` (deduplicated by binary name
 * so `<Processor>Subscriptions.kt` is generated once, not twice).
 */
@OptIn(ExperimentalCompilerApi::class)
class JavaProcessorCompilationTest {
    private val domain = SourceFile.kotlin(
        "Domain.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate

        @CreateAggregate
        data class Open(val owner: String)
        data class Bonus(val amount: Long)
        data class Opened(val owner: String)
        data class BonusGranted(val amount: Long)

        class AccountState {
            var owner: String = ""
            var balance: Long = 0L

            fun onSourcing(event: Opened) {
                owner = event.owner
            }

            fun onSourcing(event: BonusGranted) {
                balance += event.amount
            }
        }

        @AggregateRoot
        class Account(private val state: AccountState) {
            fun onCommand(command: Open): Opened = Opened(command.owner)
            fun onCommand(command: Bonus): BonusGranted = BonusGranted(command.amount)
        }
        """.trimIndent(),
    )

    private val saga = SourceFile.java(
        "WelcomeSaga.java",
        """
        package sample;

        import me.ahoo.wow.api.annotation.OnEvent;
        import me.ahoo.wow.api.annotation.Saga;
        import me.ahoo.wow.api.client.CommandRequest;
        import me.ahoo.wow.api.subscribe.StateTypedEvent;

        @Saga
        public class WelcomeSaga {
            @OnEvent
            public CommandRequest<Bonus> onOpened(StateTypedEvent<AccountState, Opened> event) {
                return CommandRequest.builder(new Bonus(10L)).aggregateId(event.getRef().getId()).build();
            }
        }
        """.trimIndent(),
    )

    private val reactor = SourceFile.java(
        "AuditReactor.java",
        """
        package sample;

        import me.ahoo.wow.api.annotation.OnEvent;
        import me.ahoo.wow.api.annotation.Reactor;
        import me.ahoo.wow.api.subscribe.StateTypedEvent;
        import me.ahoo.wow.api.subscribe.SubscriptionContext;

        @Reactor
        public class AuditReactor {
            @OnEvent
            public void onBonus(StateTypedEvent<AccountState, BonusGranted> event, SubscriptionContext context) {
            }
        }
        """.trimIndent(),
    )

    private val projection = SourceFile.java(
        "BalanceProjection.java",
        """
        package sample;

        import me.ahoo.wow.api.annotation.OnEvent;
        import me.ahoo.wow.api.annotation.Projection;
        import me.ahoo.wow.api.subscribe.StateEvent;

        @Projection
        public class BalanceProjection {
            @OnEvent
            public void onEvent(StateEvent<AccountState> event) {
            }
        }
        """.trimIndent(),
    )

    @Test
    fun `Java @Saga, @Reactor, and @Projection classes should compile without duplicate subscription generation`() {
        val (compilation, result) = compileModel(
            "generate",
            ManifestFragmentFixtures.context,
            domain,
            saga,
            reactor,
            projection,
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val generated = compilation.workingDir.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
        generated.assert().contains(
            "WelcomeSagaSubscriptions.kt",
            "AuditReactorSubscriptions.kt",
            "BalanceProjectionSubscriptions.kt",
        )
    }
}
