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

/** Decision D203: the state's constructor takes the id only when the domain needs it. */
@OptIn(ExperimentalCompilerApi::class)
class StateConstructorTest {
    private fun counter(state: String): SourceFile = SourceFile.kotlin(
        "Counter.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.CreateAggregate

        @CreateAggregate
        data class Start(val by: Int)
        data class Started(val by: Int)

        @AggregateRoot
        class Counter(private val state: CounterState) {
            fun onCommand(command: Start): Started = Started(command.by)
        }

        $state
        """.trimIndent(),
    )

    private val scenario = SourceFile.kotlin(
        "Scenario.kt",
        """
        @file:OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)

        package sample

        import kotlinx.coroutines.runBlocking
        import me.ahoo.wow.api.decide.Command
        import me.ahoo.wow.kernel.CommandOutcome
        import me.ahoo.wow.kernel.memory.InMemoryEventLog
        import me.ahoo.wow.kernel.Kernel

        fun run(): String = runBlocking {
            val model = counterModel("count")
            val kernel = Kernel(InMemoryEventLog())
            val outcome = kernel.execute(model, Command("c1", "r1", model.type.ref("t", "c-1"), Start(3)))
            ((outcome as CommandOutcome.Committed).state as CounterState).describe()
        }
        """.trimIndent(),
    )

    private fun generate(state: String): Pair<JvmCompilationResult, String> {
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, counter(state), scenario)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val source = compilation.workingDir.walkTopDown().single { it.name == "CounterModel.kt" }.readText()
        return result to source
    }

    private fun JvmCompilationResult.run(): Any? {
        val scenario = classLoader.loadClass("sample.ScenarioKt")
        return scenario.getMethod("run").invoke(null)
    }

    @Test
    fun `a state without a constructor parameter is built without arguments`() {
        val (result, source) = generate(
            """
            class CounterState {
                var count = 0
                fun onSourcing(event: Started) { count += event.by }
                fun describe() = "count=" + count
            }
            """,
        )
        source.assert().contains("initial { _ -> sample.CounterState() }")
        result.run().assert().isEqualTo("count=3")
    }

    @Test
    fun `a state whose parameters all have defaults is built without arguments`() {
        val (result, source) = generate(
            """
            class CounterState(var count: Int = 0, val label: String = "n") {
                fun onSourcing(event: Started) { count += event.by }
                fun describe() = label + "=" + count
            }
            """,
        )
        source.assert().contains("initial { _ -> sample.CounterState() }")
        result.run().assert().isEqualTo("n=3")
    }

    @Test
    fun `a state whose String parameters all have defaults keeps them`() {
        val (result, source) = generate(
            """
            class CounterState(var label: String = "NEW") {
                var count = 0
                fun onSourcing(event: Started) { count += event.by }
                fun describe() = label + "=" + count
            }
            """,
        )
        source.assert().contains("initial { _ -> sample.CounterState() }")
        result.run().assert().isEqualTo("NEW=3")
    }

    @Test
    fun `a state whose two String parameters all have defaults keeps them`() {
        val (result, source) = generate(
            """
            class CounterState(val label: String = "NEW", val owner: String = "nobody") {
                var count = 0
                fun onSourcing(event: Started) { count += event.by }
                fun describe() = owner + "/" + label + "=" + count
            }
            """,
        )
        source.assert().contains("initial { _ -> sample.CounterState() }")
        result.run().assert().isEqualTo("nobody/NEW=3")
    }

    @Test
    fun `a state of two String parameters that defaults one is a problem, as the tenant id goes by position`() {
        // #7519: (id, nickname = "") would receive the tenant id in nickname.
        listOf(
            "(val id: String, val tenantId: String = \"none\")" to "(id: String, tenantId: String = …)",
            "(val id: String, val nickname: String = \"\")" to "(id: String, nickname: String = …)",
            "(val id: String = \"\", val tenantId: String)" to "(id: String = …, tenantId: String)",
        ).forEach { (parameters, written) ->
            val (_, result) = compileModel(
                "generate",
                ManifestFragmentFixtures.context,
                counter("class CounterState$parameters {\n    fun onSourcing(event: Started) = Unit\n}"),
            )
            result.exitCode.assert().describedAs(parameters).isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
            result.messages.assert().contains(
                "(id: String) and (id: String, tenantId: String), with no default, are allowed when the domain needs " +
                    "the id, which they receive by position; its constructor is $written",
            )
        }
    }

    @Test
    fun `a primary that defaults one of two Strings should give way to another constructor of a shape`() {
        // On main the primary took the tenant id in nickname; now it is of no shape, and the search goes on (#6838).
        val (result, source) = generate(
            """
            class CounterState(val id: String, val nickname: String = "") {
                constructor(id: String) : this(id, "none")
                var count = 0
                fun onSourcing(event: Started) { count += event.by }
                fun describe() = nickname + "/" + id + "=" + count
            }
            """,
        )
        source.assert().contains("initial { ref -> sample.CounterState(ref.id) }")
        result.run().assert().isEqualTo("none/c-1=3")
    }

    @Test
    fun `a state that takes the id is built with the ref's`() {
        val (result, source) = generate(
            """
            class CounterState(val id: String) {
                var count = 0
                fun onSourcing(event: Started) { count += event.by }
                fun describe() = id + "=" + count
            }
            """,
        )
        source.assert().contains("initial { ref -> sample.CounterState(ref.id) }")
        result.run().assert().isEqualTo("c-1=3")
    }

    @Test
    fun `a state that takes the id and the tenant id is built with the ref's`() {
        val (result, source) = generate(
            """
            class CounterState(val id: String, val tenantId: String) {
                var count = 0
                fun onSourcing(event: Started) { count += event.by }
                fun describe() = tenantId + "/" + id + "=" + count
            }
            """,
        )
        source.assert().contains("initial { ref -> sample.CounterState(ref.id, ref.tenantId) }")
        result.run().assert().isEqualTo("t/c-1=3")
    }

    @Test
    fun `a root whose parameters all have defaults is its own state`() {
        val root = SourceFile.kotlin(
            "Tally.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class Open(val by: Int)
            data class Opened(val by: Int)

            @AggregateRoot
            class Tally(var marks: List<Int> = emptyList()) {
                fun onCommand(command: Open): Opened = Opened(command.by)
                fun onSourcing(event: Opened) { marks = marks + event.by }
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, root)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        compilation.workingDir.walkTopDown().single { it.name == "TallyModel.kt" }.readText().assert()
            .contains("me.ahoo.wow.kernel.aggregate<sample.Tally>(context, \"tally\")")
            .contains("initial { _ -> sample.Tally() }")
            .contains("state.onCommand(command)")
    }

    @Test
    fun `a state constructor of another shape is a problem`() {
        val (_, result) = compileModel(
            "generate",
            ManifestFragmentFixtures.context,
            counter(
                """
                class CounterState(val count: Int) {
                    fun onSourcing(event: Started) = Unit
                }
                """,
            ),
        )
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains(
            "the state CounterState needs a constructor () (recommended: the aggregate's id is in its ref), or one " +
                "whose parameters all have default values; (id: String) and (id: String, tenantId: String), with no " +
                "default, are allowed when the domain needs the id, which they receive by position; its constructor " +
                "is (count: Int)",
        )
    }

    @Test
    fun `a state constructor of a type parameter is a problem, named as written`() {
        val (_, result) = compileModel(
            "generate",
            ManifestFragmentFixtures.context,
            SourceFile.kotlin(
                "Counter.kt",
                """
                package sample

                import me.ahoo.wow.api.annotation.AggregateRoot
                import me.ahoo.wow.api.annotation.CreateAggregate

                @CreateAggregate
                data class Start(val by: Int)
                data class Started(val by: Int)

                @AggregateRoot
                class Counter(private val state: CounterState<String>) {
                    fun onCommand(command: Start): Started = Started(command.by)
                }

                class CounterState<T>(val id: T) {
                    fun onSourcing(event: Started) = Unit
                }
                """.trimIndent(),
            ),
        )
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains("the state CounterState needs a constructor ()")
            .contains("its constructor is (id: T)")
    }

    @Test
    fun `a state without a constructor is a problem`() {
        val (_, result) = compileModel(
            "generate",
            ManifestFragmentFixtures.context,
            counter(
                """
                interface CounterState {
                    fun onSourcing(event: Started) = Unit
                }
                """,
            ),
        )
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains("the state CounterState needs a constructor ()")
    }

    @Test
    fun `a Java state should be built with its constructor of a shape of the fewest arguments, whatever their order`() {
        // A Java class has no primary constructor: its first is not preferred (#7672).
        val root = SourceFile.kotlin(
            "Counter.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class Start(val by: Int)
            data class Started(val by: Int)

            @AggregateRoot
            class Counter(private val state: CounterState) {
                fun onCommand(command: Start): Started = Started(command.by)
            }
            """.trimIndent(),
        )
        listOf(
            "public CounterState(String id, String tenantId) {}\n    public CounterState() {}",
            "public CounterState() {}\n    public CounterState(String id, String tenantId) {}",
        ).forEach { constructors ->
            val state = SourceFile.java(
                "CounterState.java",
                "package sample;\npublic class CounterState {\n    $constructors\n" +
                    "    public void onSourcing(Started event) {}\n}",
            )
            val (compilation, result) = compileModel("generate", ManifestFragmentFixtures.context, root, state)
            result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
            compilation.workingDir.walkTopDown().single { it.name == "CounterModel.kt" }.readText().assert()
                .describedAs(constructors).contains("initial { _ -> sample.CounterState() }")
        }
    }

    @Test
    fun `a state with a secondary no-argument constructor should be built with it`() {
        // Every constructor the generated model can call is read, the primary one or not (#6838).
        val (result, source) = generate(
            """
            class CounterState(var count: Int) {
                constructor() : this(0)
                fun onSourcing(event: Started) { count += event.by }
                fun describe() = "count=" + count
            }
            """,
        )
        source.assert().contains("initial { _ -> sample.CounterState() }")
        result.run().assert().isEqualTo("count=3")
    }

    @Test
    fun `a state whose primary constructor takes the id should keep it beside a secondary one`() {
        // The primary constructor, when it is one of the forms, is still the one called.
        val (result, source) = generate(
            """
            class CounterState(val id: String) {
                constructor() : this("none")
                var count = 0
                fun onSourcing(event: Started) { count += event.by }
                fun describe() = id + "=" + count
            }
            """,
        )
        source.assert().contains("initial { ref -> sample.CounterState(ref.id) }")
        result.run().assert().isEqualTo("c-1=3")
    }

    @Test
    fun `a state whose constructors the generated model cannot call should be a compile error`() {
        val (_, result) = compileModel(
            "generate",
            ManifestFragmentFixtures.context,
            counter(
                """
                class CounterState private constructor() {
                    fun onSourcing(event: Started) = Unit
                }
                """,
            ),
        )
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        // A constructor the model cannot call is not named as the one written: its visibility is what to change.
        result.messages.assert().contains("the state CounterState needs a constructor ()")
            .doesNotContain("its constructor is")
        // A Kotlin protected constructor is out of the generated model's reach too.
        val (_, guarded) = compileModel(
            "generate",
            ManifestFragmentFixtures.context,
            counter(
                """
                open class CounterState protected constructor() {
                    fun onSourcing(event: Started) = Unit
                }
                """,
            ),
        )
        guarded.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        guarded.messages.assert().contains("the state CounterState needs a constructor ()")
            .doesNotContain("its constructor is")
    }
}
