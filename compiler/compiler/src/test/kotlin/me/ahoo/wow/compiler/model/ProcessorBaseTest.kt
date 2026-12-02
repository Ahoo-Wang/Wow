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
import me.ahoo.wow.compiler.model.source.ModelProviderSource
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.net.URLClassLoader

/**
 * A processor base class (#7520): only an abstract class or an interface of no processor kind is read through the
 * processors extending it. A class of handlers that is neither final nor abstract is read as a processor, and its
 * refusal says what to do, since annotating a base whose subclasses are processors makes it one more processor.
 */
@OptIn(ExperimentalCompilerApi::class)
class ProcessorBaseTest {
    private val options = mapOf(
        ModelSymbolProcessorProvider.CONTEXT_OPTION to "shop",
        ModelSymbolProcessorProvider.MODULE_OPTION to "shop-domain",
    )

    private fun kindless(name: String): String =
        "processor $name is none of @Projection, @Reactor, @Saga: its class says which kind its handlers are"

    private fun open(name: String): String =
        "processor $name is none of @Projection, @Reactor, @Saga and is neither final nor abstract, so it is read " +
            "as a processor: only an abstract or sealed class or an interface is a base, read through the processors " +
            "extending it. Make $name abstract if it is a base of processors, or annotate it with its kind if it " +
            "is one itself; annotated, a base whose subclasses are processors is one more processor, and each " +
            "event its handlers take is handled by it as well as by each processor extending it"

    private fun enum(name: String): String =
        "processor $name is an enum, which is neither a processor nor a processor base: the generated subscriptions " +
            "construct no enum, and no class extends one. Declare its handlers in a @Projection, @Reactor or @Saga " +
            "class"

    private val kotlinHandlers = SourceFile.kotlin(
        "Handlers.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.OnEvent
        import me.ahoo.wow.api.annotation.Projection
        import me.ahoo.wow.api.annotation.StatelessSaga
        import me.ahoo.wow.api.subscribe.StateEvent

        open class OpenBase {
            @OnEvent
            open fun onEvent(event: StateEvent<*>) = Unit
        }

        @Projection
        class Extending : OpenBase()

        object Outer {
            open class Nested {
                @OnEvent
                fun onEvent(event: StateEvent<*>) = Unit
            }
        }

        class Kindless {
            @OnEvent
            fun onEvent(event: StateEvent<*>) = Unit
        }

        enum class KotlinEnum {
            ONLY;

            @OnEvent
            fun onEvent(event: StateEvent<*>) = Unit
        }

        // A 9.x kind says it is a processor: its refusal is the removed annotation's.
        @StatelessSaga
        open class Legacy {
            @OnEvent
            fun onEvent(event: StateEvent<*>) = Unit
        }
        """.trimIndent(),
    )

    /** A Java class is open unless it is final. */
    private val javaBase = SourceFile.java(
        "JavaBase.java",
        """
        package sample;

        import me.ahoo.wow.api.annotation.OnEvent;
        import me.ahoo.wow.api.subscribe.StateEvent;

        public class JavaBase {
            @OnEvent
            public void onEvent(StateEvent<?> event) {}
        }
        """.trimIndent(),
    )

    private val javaFinal = SourceFile.java(
        "JavaFinal.java",
        """
        package sample;

        import me.ahoo.wow.api.annotation.OnEvent;
        import me.ahoo.wow.api.subscribe.StateEvent;

        public final class JavaFinal {
            @OnEvent
            public void onEvent(StateEvent<?> event) {}
        }
        """.trimIndent(),
    )

    /** An enum with a constant body is not final, yet no enum is made abstract. */
    private val javaEnum = SourceFile.java(
        "JavaEnum.java",
        """
        package sample;

        import me.ahoo.wow.api.annotation.OnEvent;
        import me.ahoo.wow.api.subscribe.StateEvent;

        public enum JavaEnum {
            PLAIN,
            BODIED {
                @Override
                public String toString() { return "bodied"; }
            };

            @OnEvent
            public void onEvent(StateEvent<?> event) {}
        }
        """.trimIndent(),
    )

    @Test
    fun `a class of handlers that is neither final nor abstract should fail, saying to make it abstract or annotate it`() {
        val (_, result) = compileModel(
            "generate",
            options,
            kotlinHandlers,
            javaBase,
            javaFinal,
            javaEnum,
            *NineXStubs.SOURCES.toTypedArray(),
        )
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        listOf("OpenBase", "Nested", "JavaBase").forEach {
            result.messages.assert().contains(open(it)).doesNotContain(kindless(it))
        }
        listOf("Kindless", "JavaFinal", "Legacy").forEach {
            result.messages.assert().contains(kindless(it))
                .doesNotContain("processor $it is none of @Projection, @Reactor, @Saga and")
        }
        listOf("JavaEnum", "KotlinEnum").forEach {
            result.messages.assert().contains(enum(it)).doesNotContain(kindless(it))
        }
        result.messages.assert()
            .doesNotContain("processor Extending")
    }

    @Test
    fun `an annotated base whose subclass is a processor should be a processor of its own`() {
        // What the refusal of an open base warns of: annotated, the base handles each event its subclass handles.
        val source = SourceFile.kotlin(
            "Twice.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.subscribe.StateEvent

            @Projection
            open class Base {
                @OnEvent
                open fun onEvent(event: StateEvent<*>) = Unit
            }

            @Projection
            class Sub : Base()
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", options, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val services = compilation.workingDir.walkTopDown()
            .first { it.isFile && it.name == ModelProviderSource.MODEL_PROVIDER }
        val root = services.parentFile.parentFile.parentFile
        val provider = ModelProvider.load(URLClassLoader(arrayOf(root.toURI().toURL()), result.classLoader)).single()
        provider.processors(Dependencies.of()).map { "${it.name}:${it.aggregates}" }.assert()
            .containsExactlyInAnyOrder("Base.onEvent:[]", "Sub.onEvent:[]")
    }

    /** Loads the processors [compileModel] generated, each as `processor.function:aggregates`. */
    private fun processors(compilation: KotlinCompilation, result: JvmCompilationResult): List<String> {
        val services = compilation.workingDir.walkTopDown()
            .first { it.isFile && it.name == ModelProviderSource.MODEL_PROVIDER }
        val root = services.parentFile.parentFile.parentFile
        val provider = ModelProvider.load(URLClassLoader(arrayOf(root.toURI().toURL()), result.classLoader)).single()
        return provider.processors(Dependencies.of()).map { "${it.name}:${it.aggregates}" }
    }

    @Test
    fun `a sealed class of handlers should be a processor base, read through the processors extending it`() {
        // KSP reports a sealed class SEALED, not ABSTRACT: it was refused as a processor of no kind (#7752).
        val source = SourceFile.kotlin(
            "Sealed.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.annotation.Reactor
            import me.ahoo.wow.api.subscribe.StateEvent

            sealed class SealedBase {
                @OnEvent
                fun onEvent(event: StateEvent<*>) = Unit
            }

            @Projection
            class Listing : SealedBase()

            @Reactor
            class Notifier : SealedBase()
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", options, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        processors(compilation, result).assert()
            .containsExactlyInAnyOrder("Listing.onEvent:[]", "Notifier.onEvent:[]")
    }

    @Test
    fun `a sealed processor should fail, naming it, before the generated code does`() {
        // Annotated, a sealed class passed every check and failed in the generated code, its constructor protected.
        val source = SourceFile.kotlin(
            "SealedProcessor.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.subscribe.StateEvent

            @Projection
            sealed class SealedProcessor {
                @OnEvent
                fun onEvent(event: StateEvent<*>) = Unit
            }

            @Projection
            class Concrete : SealedProcessor()

            // An enum given a kind is refused as it was: the generated subscriptions construct no enum.
            @Projection
            enum class KindedEnum {
                ONLY;

                @OnEvent
                fun onEvent(event: StateEvent<*>) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains(
                "processor SealedProcessor is not a concrete class or an object: the generated subscriptions " +
                    "construct it",
            )
            .contains("processor KindedEnum is not a concrete class or an object")
            .doesNotContain("Cannot access")
            .doesNotContain("processor Concrete")
    }

    @Test
    fun `a Java enum of an abstract method with constant bodies should be no processor base, its handlers refused`() {
        // javac marks such an enum abstract; nothing extends an enum, so as a base its handlers would bind nowhere.
        val source = SourceFile.java(
            "Operation.java",
            """
            package sample;

            import me.ahoo.wow.api.annotation.OnEvent;
            import me.ahoo.wow.api.subscribe.StateEvent;

            public enum Operation {
                PLUS {
                    @Override
                    public int apply(int left, int right) { return left + right; }
                };

                public abstract int apply(int left, int right);

                @OnEvent
                public void onEvent(StateEvent<?> event) {}
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, source)
        result.exitCode.assert().withFailMessage { result.messages }
            .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains(enum("Operation")).doesNotContain(kindless("Operation"))
    }

    @Test
    fun `an aggregate root with a processor's handler should fail, saying it is an aggregate root and where it goes`() {
        // It was refused as a processor of no kind, which had the author give an aggregate root a processor kind (#7753).
        val source = SourceFile.kotlin(
            "Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.schedule.ScheduleTick
            import me.ahoo.wow.api.subscribe.StateEvent

            @CreateAggregate
            data class Create(@AggregateId val id: String)
            data class Created(val id: String)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: Create): Created = Created(command.id)

                @OnEvent
                fun onShipped(event: StateEvent<*>) = Unit

                @OnSchedule(name = "sweep", cron = "@daily")
                fun sweep(tick: ScheduleTick) = Unit
            }

            class CartState {
                fun onSourcing(event: Created) {}
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains(
                "class Cart is an @AggregateRoot, not a processor, yet its function onShipped is annotated @OnEvent: " +
                    "an aggregate applies its own events in @OnSourcing functions, and an @OnEvent handler is a " +
                    "member of a @Projection, @Reactor or @Saga class. Move it there",
                "class Cart is an @AggregateRoot, not a processor, yet its function sweep is annotated @OnSchedule: " +
                    "an aggregate applies its own events in @OnSourcing functions, and an @OnSchedule handler is a " +
                    "member of a @Saga class. Move it there",
            )
            .doesNotContain("processor Cart is none of @Projection, @Reactor, @Saga")
    }

    @Test
    fun `a local abstract class of handlers should be no base, its handler reported as bound by nothing`() {
        // Nothing outside its function extends a local class: as a base, its handler would be skipped in silence.
        val source = SourceFile.kotlin(
            "Local.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.subscribe.StateEvent

            fun outer() {
                abstract class LocalBase {
                    @OnEvent
                    fun onLocal(event: StateEvent<*>) = Unit
                }
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, source)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains(
            "function onLocal (local to LocalBase (local to sample.outer)) is annotated @OnEvent, but no model of " +
                "the module binds it",
        )
    }

    @Test
    fun `bases of every kind and a saga of handlers and jobs should still compile`() {
        // Controls: an abstract base, an interface base and a job of its ticks only, beside @OnEvent handlers.
        val source = SourceFile.kotlin(
            "Controls.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Projection
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.schedule.ScheduleTick
            import me.ahoo.wow.api.subscribe.StateEvent

            abstract class AbstractBase {
                @OnEvent
                open fun onAbstract(event: StateEvent<*>) = Unit
            }

            interface InterfaceBase {
                @OnEvent
                fun onInterface(event: StateEvent<*>) = Unit
            }

            abstract class Scheduled {
                @OnSchedule(name = "nightly", cron = "@daily")
                abstract fun nightly(tick: ScheduleTick)
            }

            @Projection
            class Both : AbstractBase(), InterfaceBase

            @Saga
            class Sweeper : Scheduled() {
                override fun nightly(tick: ScheduleTick) = Unit

                @OnEvent
                fun onEvent(event: StateEvent<*>) = Unit
            }
            """.trimIndent(),
        )
        val (compilation, result) = compileModel("generate", options, source)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        processors(compilation, result).assert()
            .contains("Both.onAbstract:[]", "Both.onInterface:[]", "Sweeper.onEvent:[]")
    }
}
