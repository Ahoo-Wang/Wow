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
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * #7315: a mounted command's `@Alias` former names are a command's: the generated model mounts the command under them
 * too, the Manifest fragment lists them, and they are checked as a command's are. The compiler dropped them, so a
 * request naming a mounted command by its former name was refused.
 */
@OptIn(ExperimentalCompilerApi::class)
class MountedAliasTest {
    private val options = mapOf(
        ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop",
        ModelSymbolProcessorProvider.MODULE_OPTION to "shop-domain",
    )

    private fun model(mounted: String): SourceFile = SourceFile.kotlin(
        "Model.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.Alias
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.MountedCommand

        @CreateAggregate
        data class Register(val username: String)
        data class Registered(val username: String)

        $mounted
        @MountedCommand(aggregate = "customer", transformsTo = [Register::class])
        data class ImportCustomer(val username: String)

        @AggregateRoot
        class Customer(val id: String) {
            fun onCommand(command: Register): Registered = Registered(command.username)
            fun onSourcing(event: Registered) = Unit
        }
        """.trimIndent(),
    )

    private val scenario = SourceFile.kotlin(
        "Scenario.kt",
        """
        @file:OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)

        package sample

        fun mounted(): String = customerModel("shop").mountedCommandTypes.joinToString { it.name + "=" + it.aliases.sorted() }
        """.trimIndent(),
    )

    @Test
    fun `a mounted command's former names should be in the model and in the fragment`() {
        val (compilation, result) = compileModel(
            "generate",
            options,
            model("""@Alias("LegacyImport", "crm.contact.ImportContact")"""),
            scenario,
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.classLoader.loadClass("sample.ScenarioKt").getMethod("mounted").invoke(null).assert()
            .isEqualTo("shop.customer.ImportCustomer=[crm.contact.ImportContact, shop.customer.LegacyImport]")
        val file = compilation.workingDir.walkTopDown().first { it.isFile && it.name == "shop-domain.json" }
        ManifestTree.read(jacksonObjectMapper().readValue(file, Map::class.java), ManifestTree.REFUSE)
            .contexts.single().aggregates.single().commands.single { it.name == "ImportCustomer" }
            .aliases.assert().containsExactly("LegacyImport", "crm.contact.ImportContact")
    }

    @Test
    fun `a mounted command's former name should be checked as a command's`() {
        val (_, result) = compileModel("generate", options, model("""@Alias("ImportCustomer", "Register", "a.b")"""))
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("mounted command ImportCustomer's @Alias(\"ImportCustomer\") is the type's current name")
            .contains("mounted command ImportCustomer's @Alias(\"a.b\") has exactly one dot")
            .contains(
                "command ImportCustomer's former name \"Register\" is also the name of command Register of " +
                    "sample.Customer",
            )
    }
}
