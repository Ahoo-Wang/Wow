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
            "as a processor: only an abstract class or an interface is a base, read through the processors " +
            "extending it. Make $name abstract if it is a base of processors, or annotate it with its kind if it " +
            "is one itself; annotated, a base whose subclasses are processors is one more processor, and each " +
            "event its handlers take is handled by it as well as by each processor extending it"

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
        listOf("Kindless", "JavaFinal", "JavaEnum", "Legacy").forEach {
            result.messages.assert().contains(kindless(it))
                .doesNotContain("processor $it is none of @Projection, @Reactor, @Saga and")
        }
        result.messages.assert().doesNotContain("processor Extending")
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
}
