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
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.SubscriptionSource
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/** Compiler regression checks for shared-state stream sources, `@WowGenerated`, and `@OnEvent(aggregates)` (#9849). */
@OptIn(ExperimentalCompilerApi::class)
class CompilerModelFixesTest {
    private val mapper = JsonMapper.builder().build()

    private fun generated(compilation: KotlinCompilation, name: String): String =
        compilation.workingDir.walkTopDown().first { it.isFile && it.name == name }.readText()

    @Test
    fun `a whole-stream handler of a state shared by two aggregates lists every matching aggregate sorted (#9849)`() {
        val shared = SourceFile.kotlin(
            "SharedState.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.subscribe.StateEvent

            @CreateAggregate
            data class Open(val note: String)
            data class Opened(val note: String)

            class LedgerState(val id: String) {
                var note: String = ""
                fun onSourcing(event: Opened) { note = event.note }
            }

            @AggregateRoot
            class ZebraLedger(private val state: LedgerState) {
                fun onCommand(command: Open): Opened = Opened(command.note)
            }

            @AggregateRoot
            class AlphaLedger(private val state: LedgerState) {
                fun onCommand(command: Open): Opened = Opened(command.note)
            }

            @Projection
            object LedgerAudit {
                @OnEvent
                fun onEvent(event: StateEvent<LedgerState>) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", modelOptions("shop"), shared)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val json = generated(compilation, "shop-domain.json")

        @Suppress("UNCHECKED_CAST")
        val manifest = ManifestTree.read(mapper.readValue(json, Map::class.java) as Map<String, Any?>) {}
        val subscription = manifest.contexts.single().subscriptions.single()
        subscription.source.assert().isEqualTo(
            SubscriptionSource(context = "shop", aggregates = listOf("alpha_ledger", "zebra_ledger")),
        )
    }

    @Test
    fun `WowGenerated on model declarations is accepted instead of rejected as a removed 9x annotation (#9849)`() {
        val marked = SourceFile.kotlin(
            "GeneratedModel.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.WowGenerated

            @WowGenerated
            @CreateAggregate
            data class CreateItem(val name: String)

            @WowGenerated
            data class ItemCreated(val name: String)

            @WowGenerated
            class ItemState(val id: String) {
                var name: String = ""
                fun onSourcing(event: ItemCreated) { name = event.name }
            }

            @WowGenerated
            @AggregateRoot
            class Item(private val state: ItemState) {
                fun onCommand(command: CreateItem): ItemCreated = ItemCreated(command.name)
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", modelOptions("shop"), marked)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
    }

    @Test
    fun `OnEvent aggregates enforces ContextName and aggregate NameRules instead of a permissive regex (#9849)`() {
        val invalid = SourceFile.kotlin(
            "BadAggregates.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.subscribe.StateEvent

            data class View(val id: String)

            @Projection
            object BadAggregates {
                @OnEvent(aggregates = ["Shop.cart"])
                fun upperContext(event: StateEvent<View>) = Unit

                @OnEvent(aggregates = ["shop.bad__agg"])
                fun doubleSeparator(event: StateEvent<View>) = Unit

                @OnEvent(aggregates = ["shop.cart/evil"])
                fun slashInAggregate(event: StateEvent<View>) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", modelOptions("shop"), invalid)
        result.exitCode.assert().withFailMessage { result.messages }
            .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("handler BadAggregates.upperContext reads the aggregate \"Shop.cart\"")
            .contains("handler BadAggregates.doubleSeparator reads the aggregate \"shop.bad__agg\"")
            .contains("handler BadAggregates.slashInAggregate reads the aggregate \"shop.cart/evil\"")
    }
}
