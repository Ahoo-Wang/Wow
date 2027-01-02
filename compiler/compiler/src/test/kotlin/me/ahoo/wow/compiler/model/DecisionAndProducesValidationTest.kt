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
import me.ahoo.wow.manifest.ManifestTree
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

/** Decide return validation for concrete `Decision` subtypes and `@OnCommand(produces)` combinations (#9356). */
@OptIn(ExperimentalCompilerApi::class)
class DecisionAndProducesValidationTest {
    @Suppress("LongMethod")
    @Test
    fun `decide functions returning concrete Decision subtypes should be accepted`() {
        val source = SourceFile.kotlin(
            "DecisionCase.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnCommand
            import me.ahoo.wow.api.decide.Decision
            import me.ahoo.wow.api.decide.Rejection
            import reactor.core.publisher.Mono

            @CreateAggregate
            data class CreateItem(val owner: String)
            data class PingItem(val note: String)
            data class AsyncPing(val note: String)
            data class DeprecatedOp(val note: String)
            data class BatchCreate(val owner: String)
            data class ItemCreated(val owner: String)
            data class ItemFlagged(val reason: String)

            @AggregateRoot
            class Item {
                fun onCommand(command: CreateItem): ItemCreated = ItemCreated(command.owner)
                fun onCommand(command: PingItem) = Decision.NoOp
                fun onCommand(command: AsyncPing): Mono<Decision.NoOp> = Mono.just(Decision.NoOp)

                @OnCommand(produces = [ItemFlagged::class])
                fun onCommand(command: DeprecatedOp): Decision.Rejected =
                    Decision.Rejected.of(Rejection.of("deprecated", "no longer supported"), listOf(ItemFlagged("old")))

                @OnCommand(produces = [ItemCreated::class])
                fun onCommand(command: BatchCreate): Decision.Events =
                    Decision.Events.of(listOf(ItemCreated(command.owner)))

                fun onSourcing(event: ItemCreated) = Unit
                fun onSourcing(event: ItemFlagged) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().doesNotContain("names no event it produces")
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
        val commands = ManifestTree.read(
            jacksonObjectMapper().readValue(fragment, Map::class.java),
            ManifestTree.ReadMode.Strict,
        ).contexts.single().aggregates.single().domainCommands.associate { it.name to it.produces }
        commands.assert().isEqualTo(
            mapOf(
                "AsyncPing" to emptyList(),
                "BatchCreate" to listOf("ItemCreated"),
                "CreateItem" to listOf("ItemCreated"),
                "DeprecatedOp" to listOf("ItemFlagged"),
                "PingItem" to emptyList(),
            ),
        )
    }

    @Test
    fun `Decision Rejected without produces should compile with an UnlistedEvents warning`() {
        val source = SourceFile.kotlin(
            "RejectedOnly.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.decide.Decision
            import me.ahoo.wow.api.decide.Rejection

            @CreateAggregate
            data class CreateItem(val owner: String)
            data class DeprecatedOp(val note: String)
            data class ItemCreated(val owner: String)

            @AggregateRoot
            class Item {
                fun onCommand(command: CreateItem): ItemCreated = ItemCreated(command.owner)
                fun onCommand(command: DeprecatedOp): Decision.Rejected =
                    Decision.Rejected.of(Rejection.of("deprecated", "no longer supported"))
                fun onSourcing(event: ItemCreated) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().contains("names no event it produces")
    }

    @Test
    fun `unsourced return-type event should still be refused when @OnCommand(produces) lists another event`() {
        val source = SourceFile.kotlin(
            "Order.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnCommand

            @CreateAggregate
            data class CreateOrder(val owner: String)
            data class UpdateOrder(val owner: String)
            data class UnsourcedEvent(val owner: String)
            data class StrayEvent(val reason: String)
            data class OrderRejected(val reason: String)

            @AggregateRoot
            class Order(private val state: OrderState) {
                @OnCommand(produces = [OrderRejected::class])
                fun onCommand(command: CreateOrder): UnsourcedEvent = UnsourcedEvent(command.owner)

                @OnCommand(produces = [StrayEvent::class])
                fun onCommand(command: UpdateOrder): UnsourcedEvent = UnsourcedEvent(command.owner)
            }

            class OrderState {
                fun onSourcing(event: OrderRejected) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains(
                "onCommand(sample.CreateOrder) produces sample.UnsourcedEvent, which is not an event of the aggregate",
            )
            .contains(
                "onCommand(sample.UpdateOrder) produces sample.UnsourcedEvent, which is not an event of the aggregate",
            )
            .contains(
                "@OnCommand(produces) of onCommand(sample.UpdateOrder) lists sample.StrayEvent, which is not an event",
            )
            .doesNotContain("onCommand(sample.UpdateOrder) produces sample.StrayEvent")
    }
}
