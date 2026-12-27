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

import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.io.File

/**
 * An `@Upgrade` written on the event's own class, in a dependency (decision D635): the domain module binds it from the
 * class path, so the upgrade travels with the event's api module to its consumers.
 */
@OptIn(ExperimentalCompilerApi::class)
class TravellingUpgradesTest {
    /** An api module holding the `Entered` event, at its [revision], with the further declarations [body] of its class. */
    private fun api(revision: Int, body: String, extra: String = ""): File = compileLibrary(
        SourceFile.kotlin(
            "Entered.kt",
            """
            package ledger.api

            import me.ahoo.wow.api.annotation.Revision
            import me.ahoo.wow.api.annotation.Upgrade
            import tools.jackson.databind.JsonNode
            import tools.jackson.databind.node.ObjectNode

            data class Enter(val amount: Long)

            @Revision($revision)
            data class Entered(val amount: Long, val currency: String, val source: String) {
                $body
            }

            $extra
            """.trimIndent(),
        ),
    )

    /** The domain module of the ledger, sourcing `ledger.api.Entered`, with the further declarations [extra]. */
    private fun domain(extra: String = ""): SourceFile = SourceFile.kotlin(
        "Ledger.kt",
        """
        package sample

        import ledger.api.Enter
        import ledger.api.Entered
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.Upgrade
        import tools.jackson.databind.node.ObjectNode

        @AggregateRoot
        class Ledger(private val state: LedgerState) {
            fun onCommand(command: Enter): Entered = Entered(command.amount, "CNY", "app")
        }

        class LedgerState(val id: String) {
            var total = 0L
            fun onSourcing(event: Entered) { total += event.amount }
        }

        $extra
        """.trimIndent(),
    )

    /** Reads a record of `Entered` at revision 1 through the generated model. */
    private val scenario = SourceFile.kotlin(
        "LedgerScenario.kt",
        """
        @file:OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)

        package sample

        import me.ahoo.wow.kernel.EventCodec
        import me.ahoo.wow.spi.log.EventRecord

        fun read(): Any = EventCodec().decode(ledgerModel("bank"), EventRecord("bank.ledger.Entered", 1, "{\"amount\":5}"))
        """.trimIndent(),
    )

    private fun compile(api: File, vararg sources: SourceFile): Pair<KotlinCompilation, JvmCompilationResult> =
        compileModelAgainst("generate", listOf(api), ManifestFragmentFixtures.context, *sources)

    private fun failed(result: JvmCompilationResult): String {
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        return result.messages
    }

    private fun read(result: JvmCompilationResult): String {
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().doesNotContain("has no @Upgrade")
        return result.classLoader.loadClass("sample.LedgerScenarioKt").getMethod("read").invoke(null).toString()
    }

    @Test
    fun `an upgrade in the companion object of an event of a dependency is bound`() {
        val api = api(
            revision = 3,
            body = """
            companion object {
                @Upgrade(event = Entered::class, from = 1)
                fun addCurrency(node: ObjectNode): ObjectNode = node.put("currency", "CNY")

                @Upgrade(event = Entered::class, from = 2)
                @JvmStatic
                fun addSource(node: JsonNode): JsonNode = (node as ObjectNode).put("source", "unknown")
            }
            """,
        )
        val (compilation, result) = compile(api, domain(), scenario)
        read(result).assert().isEqualTo("Entered(amount=5, currency=CNY, source=unknown)")
        val generated = compilation.workingDir.walkTopDown().single { it.name == "LedgerModel.kt" }.readText()
        generated.assert()
            .contains("upgrade<ledger.api.Entered>(1) { node -> ledger.api.Entered.Companion.addCurrency(")
            .contains("upgrade<ledger.api.Entered>(2) { node -> ledger.api.Entered.Companion.addSource(node) }")
    }

    @Test
    fun `a named companion object travels too`() {
        val api = api(
            revision = 2,
            body = """
            companion object Upgrades {
                @Upgrade(event = Entered::class, from = 1)
                fun addFields(node: ObjectNode): ObjectNode = node.put("currency", "CNY").put("source", "unknown")
            }
            """,
        )
        read(compile(api, domain(), scenario).second).assert()
            .isEqualTo("Entered(amount=5, currency=CNY, source=unknown)")
    }

    @Test
    fun `a chain may travel in part, the rest in the domain module`() {
        val api = api(
            revision = 3,
            body = """
            companion object {
                @Upgrade(event = Entered::class, from = 2)
                fun addSource(node: ObjectNode): ObjectNode = node.put("source", "unknown")
            }
            """,
        )
        val domain = domain(
            """
            @Upgrade(event = Entered::class, from = 1)
            fun addCurrency(node: ObjectNode): ObjectNode = node.put("currency", "CNY")
            """,
        )
        read(compile(api, domain, scenario).second).assert()
            .isEqualTo("Entered(amount=5, currency=CNY, source=unknown)")
    }

    @Test
    fun `an upgrade of one revision in the companion object and in the domain module is a duplicate`() {
        val api = api(
            revision = 2,
            body = """
            companion object {
                @Upgrade(event = Entered::class, from = 1)
                fun travelling(node: ObjectNode): ObjectNode = node.put("currency", "CNY").put("source", "unknown")
            }
            """,
        )
        val domain = domain(
            """
            @Upgrade(event = Entered::class, from = 1)
            fun local(node: ObjectNode): ObjectNode = node.put("currency", "CNY").put("source", "unknown")
            """,
        )
        failed(compile(api, domain).second).assert()
            .contains("two upgrades of Entered from revision 1: sample.local, ledger.api.Entered.Companion.travelling")
    }

    @Test
    fun `an internal upgrade of an event of a dependency is a compile error`() {
        val api = api(
            revision = 2,
            body = """
            companion object {
                @Upgrade(event = Entered::class, from = 1)
                internal fun hidden(node: ObjectNode): ObjectNode = node
            }
            """,
        )
        failed(compile(api, domain()).second).assert().contains(
            "upgrade ledger.api.Entered.Companion.hidden is internal, in the module of Entered: the model of each " +
                "module that reads Entered calls it, so it is public",
        )
    }

    @Test
    fun `an upgrade in an internal companion object of an event of a dependency is a compile error`() {
        val api = api(
            revision = 2,
            body = """
            internal companion object {
                @Upgrade(event = Entered::class, from = 1)
                fun shown(node: ObjectNode): ObjectNode = node
            }
            """,
        )
        failed(compile(api, domain()).second).assert().contains(
            "upgrade ledger.api.Entered.Companion.shown is internal in Companion, in the module of Entered",
        )
    }

    @Test
    fun `an upgrade in a private companion object of an event of a dependency is a compile error`() {
        val api = api(
            revision = 2,
            body = """
            private companion object {
                @Upgrade(event = Entered::class, from = 1)
                fun unseen(node: ObjectNode): ObjectNode = node
            }
            """,
        )
        failed(compile(api, domain()).second).assert().contains(
            "upgrade ledger.api.Entered.Companion.unseen is declared in private Companion",
        )
    }

    @Test
    fun `a protected upgrade of an event of a dependency is a compile error that asks for a public one`() {
        val api = api(
            revision = 2,
            body = """
            companion object {
                @Upgrade(event = Entered::class, from = 1)
                @JvmStatic
                protected fun guarded(node: ObjectNode): ObjectNode = node
            }
            """,
        )
        val messages = failed(compile(api, domain()).second)
        messages.assert()
            .contains(
                "upgrade ledger.api.Entered.Companion.guarded is protected, in the module of Entered: the model of " +
                    "each module that reads Entered calls it, so it is public",
            )
            .doesNotContain("so it is public or internal")
    }

    @Test
    fun `a package-private static method of a Java event of a dependency is a compile error`() {
        val api = compileLibrary(
            SourceFile.java(
                "Entered.java",
                """
                package sample;

                import me.ahoo.wow.api.annotation.Revision;
                import me.ahoo.wow.api.annotation.Upgrade;
                import tools.jackson.databind.node.ObjectNode;

                @Revision(2)
                public record Entered(long amount) {
                    @Upgrade(event = Entered.class, from = 1)
                    static ObjectNode near(ObjectNode node) {
                        return node;
                    }
                }
                """.trimIndent(),
            ),
        )
        val domain = SourceFile.kotlin(
            "Ledger.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot

            data class Enter(val amount: Long)

            @AggregateRoot
            class Ledger(private val state: LedgerState) {
                fun onCommand(command: Enter): Entered = Entered(command.amount)
            }

            class LedgerState(val id: String) {
                fun onSourcing(event: Entered) {}
            }
            """.trimIndent(),
        )
        failed(compile(api, domain).second).assert().contains(
            "upgrade sample.Entered.near is package-private, in the module of Entered: the model of each module " +
                "that reads Entered calls it, so it is public",
        )
    }

    @Test
    fun `an object event of a dependency carries its own upgrade`() {
        val api = compileLibrary(
            SourceFile.kotlin(
                "Cleared.kt",
                """
                package ledger.api

                import me.ahoo.wow.api.annotation.Revision
                import me.ahoo.wow.api.annotation.Upgrade
                import tools.jackson.databind.node.ObjectNode

                data object Clear

                @Revision(2)
                data object Cleared {
                    @Upgrade(event = Cleared::class, from = 1)
                    fun dropReason(node: ObjectNode): ObjectNode = node.apply { remove("reason") }
                }
                """.trimIndent(),
            ),
        )
        val domain = SourceFile.kotlin(
            "Ledger.kt",
            """
            package sample

            import ledger.api.Clear
            import ledger.api.Cleared
            import me.ahoo.wow.api.annotation.AggregateRoot

            @AggregateRoot
            class Ledger(private val state: LedgerState) {
                fun onCommand(command: Clear): Cleared = Cleared
            }

            class LedgerState(val id: String) {
                fun onSourcing(event: Cleared) {}
            }
            """.trimIndent(),
        )
        val (compilation, result) = compile(api, domain)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        compilation.workingDir.walkTopDown().single { it.name == "LedgerModel.kt" }.readText().assert()
            .contains("upgrade<ledger.api.Cleared>(1) { node -> ledger.api.Cleared.dropReason(")
    }

    @Test
    fun `an upgrade in the companion object of an event of the module is the module's, internal or not`() {
        val source = SourceFile.kotlin(
            "Ledger.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.Revision
            import me.ahoo.wow.api.annotation.Upgrade
            import tools.jackson.databind.node.ObjectNode

            data class Enter(val amount: Long)

            @Revision(2)
            data class Entered(val amount: Long, val currency: String, val source: String) {
                companion object {
                    @Upgrade(event = Entered::class, from = 1)
                    internal fun addFields(node: ObjectNode): ObjectNode =
                        node.put("currency", "CNY").put("source", "unknown")
                }
            }

            @AggregateRoot
            class Ledger(private val state: LedgerState) {
                fun onCommand(command: Enter): Entered = Entered(command.amount, "CNY", "app")
            }

            class LedgerState(val id: String) {
                fun onSourcing(event: Entered) {}
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, source, scenario)
        read(result).assert().isEqualTo("Entered(amount=5, currency=CNY, source=unknown)")
        compilation.workingDir.walkTopDown().single { it.name == "LedgerModel.kt" }.readText()
            .split("upgrade<sample.Entered>(1)").size.assert().isEqualTo(2)
    }

    @Test
    fun `an upgrade of another event in the companion object of an event of a dependency is a compile error`() {
        val api = api(
            revision = 2,
            body = """
            companion object {
                @Upgrade(event = Entered::class, from = 1)
                fun addFields(node: ObjectNode): ObjectNode = node.put("currency", "CNY").put("source", "unknown")

                @Upgrade(event = Noted::class, from = 1)
                fun misplaced(node: ObjectNode): ObjectNode = node
            }
            """,
            extra = """
            @Revision(2)
            data class Noted(val text: String)
            """,
        )
        failed(compile(api, domain()).second).assert().contains(
            "upgrade ledger.api.Entered.Companion.misplaced upgrades ledger.api.Noted but is declared in Entered: " +
                "put it on ledger.api.Noted itself, in its companion object",
        )
    }

    @Test
    fun `an upgrade's signature is checked in a dependency too`() {
        val api = api(
            revision = 2,
            body = """
            companion object {
                @Upgrade(event = Entered::class, from = 1)
                fun addFields(node: String): String = node
            }
            """,
        )
        failed(compile(api, domain()).second).assert().contains(
            "upgrade ledger.api.Entered.Companion.addFields must take one JsonNode or ObjectNode",
        )
    }

    @Test
    fun `a static method of a Java event of a dependency is bound`() {
        val api = compileLibrary(
            SourceFile.java(
                "Entered.java",
                """
                package ledger.api;

                import me.ahoo.wow.api.annotation.Revision;
                import me.ahoo.wow.api.annotation.Upgrade;
                import tools.jackson.databind.node.ObjectNode;

                @Revision(2)
                public record Entered(long amount, String currency, String source) {
                    @Upgrade(event = Entered.class, from = 1)
                    public static ObjectNode addFields(ObjectNode node) {
                        return node.put("currency", "CNY").put("source", "unknown");
                    }
                }
                """.trimIndent(),
            ),
            SourceFile.java(
                "Enter.java",
                """
                package ledger.api;

                public record Enter(long amount) {}
                """.trimIndent(),
            ),
        )
        val domain = SourceFile.kotlin(
            "Ledger.kt",
            """
            package sample

            import ledger.api.Enter
            import ledger.api.Entered
            import me.ahoo.wow.api.annotation.AggregateRoot

            @AggregateRoot
            class Ledger(private val state: LedgerState) {
                fun onCommand(command: Enter): Entered = Entered(command.amount(), "CNY", "app")
            }

            class LedgerState(val id: String) {
                var total = 0L
                fun onSourcing(event: Entered) { total += event.amount() }
            }
            """.trimIndent(),
        )
        read(compile(api, domain, scenario).second).assert()
            .isEqualTo("Entered[amount=5, currency=CNY, source=unknown]")
    }

    @Test
    fun `an event of a dependency above revision 1 with no upgrade names the companion object`() {
        failed(compile(api(revision = 2, body = ""), domain()).second).assert().contains(
            "event Entered is at revision 2 but has no @Upgrade: declare one from revision 1, as " +
                "@Upgrade(event = Entered::class, from = 1) on a function from JsonNode to JsonNode, in Entered's " +
                "companion object, where it travels with the event to the " +
                "modules that read it, or in this module",
        )
    }

    /** The floors the compilation listed for the Manifest gate (`META-INF/wow/event-upgrades/shop.json`), null for none. */
    private fun floors(compilation: KotlinCompilation): String? = compilation.workingDir.walkTopDown()
        .filter { it.isFile && it.invariantSeparatorsPath.endsWith("META-INF/wow/event-upgrades/shop.json") }
        .singleOrNull()?.readText()?.replace(Regex("\\s"), "")

    @Test
    fun `the floor of a chain that travels whole is its first revision`() {
        val api = api(
            revision = 3,
            body = """
            companion object {
                @Upgrade(event = Entered::class, from = 1)
                fun addCurrency(node: ObjectNode): ObjectNode = node.put("currency", "CNY")

                @Upgrade(event = Entered::class, from = 2)
                fun addSource(node: ObjectNode): ObjectNode = node.put("source", "unknown")
            }
            """,
        )
        val (compilation, result) = compile(api, domain())
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        floors(compilation).assert().isEqualTo("""{"shop.ledger.Entered":1}""")
    }

    @Test
    fun `the floor of a chain that travels in part starts after the domain module's upgrades`() {
        val api = api(
            revision = 3,
            body = """
            companion object {
                @Upgrade(event = Entered::class, from = 2)
                fun addSource(node: ObjectNode): ObjectNode = node.put("source", "unknown")
            }
            """,
        )
        val domain = domain(
            """
            @Upgrade(event = Entered::class, from = 1)
            fun addCurrency(node: ObjectNode): ObjectNode = node.put("currency", "CNY")
            """,
        )
        val (compilation, result) = compile(api, domain)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        floors(compilation).assert().isEqualTo("""{"shop.ledger.Entered":2}""")
    }

    @Test
    fun `the floor of a chain whose last upgrade stayed in the domain module is the revision`() {
        val api = api(
            revision = 3,
            body = """
            companion object {
                @Upgrade(event = Entered::class, from = 1)
                fun addCurrency(node: ObjectNode): ObjectNode = node.put("currency", "CNY")
            }
            """,
        )
        val domain = domain(
            """
            @Upgrade(event = Entered::class, from = 2)
            fun addSource(node: ObjectNode): ObjectNode = node.put("source", "unknown")
            """,
        )
        val (compilation, result) = compile(api, domain)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        floors(compilation).assert().isEqualTo("""{"shop.ledger.Entered":3}""")
    }

    @Test
    fun `the floor of a chain written in the domain module alone is the revision`() {
        val domain = domain(
            """
            @Upgrade(event = Entered::class, from = 1)
            fun addFields(node: ObjectNode): ObjectNode = node.put("currency", "CNY").put("source", "unknown")
            """,
        )
        val (compilation, result) = compile(api(revision = 2, body = ""), domain)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        floors(compilation).assert().isEqualTo("""{"shop.ledger.Entered":2}""")
    }

    @Test
    fun `floors are written under the bounded context and module path when wow manifest module is set`() {
        val domain = domain(
            """
            @Upgrade(event = Entered::class, from = 1)
            fun addFields(node: ObjectNode): ObjectNode = node.put("currency", "CNY").put("source", "unknown")
            """,
        )
        val (compilation, result) = compileModelAgainst(
            "generate",
            mapOf("wow.manifest.module" to "domain"),
            listOf(api(revision = 2, body = "")),
            ManifestFragmentFixtures.context,
            domain,
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val nested = compilation.workingDir.walkTopDown()
            .single { it.invariantSeparatorsPath.endsWith("META-INF/wow/event-upgrades/shop/domain.json") }
        nested.readText().replace(Regex("\\s+"), "").assert().isEqualTo("""{"shop.ledger.Entered":2}""")
    }

    @Test
    fun `no floor is listed for an event whose class the module compiles`() {
        val (compilation, result) = compileModelAgainst(
            "generate",
            emptyList(),
            ManifestFragmentFixtures.context,
            ownLedger,
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        floors(compilation).assert().isNull()
        val fragment = compilation.workingDir.walkTopDown()
            .any { it.invariantSeparatorsPath.endsWith("META-INF/wow/manifest/shop.json") }
        fragment.assert().isTrue()
    }

    /** The ledger with its event compiled in the module itself, at revision 2 with its upgrade beside it. */
    private val ownLedger = SourceFile.kotlin(
        "OwnLedger.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.Revision
        import me.ahoo.wow.api.annotation.Upgrade
        import tools.jackson.databind.node.ObjectNode

        data class Enter(val amount: Long)

        @Revision(2)
        data class Entered(val amount: Long, val currency: String) {
            companion object {
                @Upgrade(event = Entered::class, from = 1)
                fun addCurrency(node: ObjectNode): ObjectNode = node.put("currency", "CNY")
            }
        }

        @AggregateRoot
        class Ledger(private val state: LedgerState) {
            fun onCommand(command: Enter): Entered = Entered(command.amount, "CNY")
        }

        class LedgerState(val id: String) {
            var total = 0L
            fun onSourcing(event: Entered) { total += event.amount }
        }
        """.trimIndent(),
    )
}
