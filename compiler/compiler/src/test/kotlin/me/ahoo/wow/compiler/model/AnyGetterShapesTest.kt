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
import me.ahoo.wow.spi.json.StateJson
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/**
 * The shapes of an any-getter whose place the compiler reads otherwise than Jackson (#7779), as they stand: no further
 * shape is matched by hand. Each row gives the constants the compiler generates of the state and the keys Wow's JSON
 * writes of one. A constant the writer does not write fails the build at the generator's check (the manifest tools'
 * `AnyGetterShapesFieldsTest`, which holds the schema of the same shapes); a written property with no constant passes,
 * the constant missing.
 */
@OptIn(ExperimentalCompilerApi::class)
class AnyGetterShapesTest {
    private val states = SourceFile.kotlin(
        "States.kt",
        """
        package sample

        import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
        import com.fasterxml.jackson.annotation.JsonAnyGetter
        import com.fasterxml.jackson.annotation.JsonProperty
        import me.ahoo.wow.api.annotation.AggregateRoot

        @Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
        @Retention(AnnotationRetention.RUNTIME)
        @JacksonAnnotationsInside
        @JsonAnyGetter
        annotation class Entries

        class FieldAndMethodAnyState(val id: String) {
            @field:JsonAnyGetter
            val extras: Map<String, Any?> = mapOf("count" to 1)

            @JsonAnyGetter
            fun more(): Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: FieldAndMethodAnyDone) = Unit
        }

        open class MarkedExtrasBase {
            @field:JsonAnyGetter
            open val extras: Map<String, Any?> = mapOf("count" to 1)
        }

        class RedeclaredAnyState(val id: String) : MarkedExtrasBase() {
            override val extras: Map<String, Any?> = mapOf("count" to 2)
            fun onSourcing(event: RedeclaredAnyDone) = Unit
        }

        class JvmFieldAnyState(val id: String) {
            @JvmField
            @field:JsonAnyGetter
            @field:JsonProperty("more")
            val extras: Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: JvmFieldAnyDone) = Unit
        }

        class JavaInterfaceAnyState(val id: String) : JavaExtrasSource {
            override fun getExtras(): Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: JavaInterfaceAnyDone) = Unit
        }

        interface PlainSku {
            fun sku(): Map<String, Any?>
        }

        interface MarkedSku {
            @JsonAnyGetter
            fun sku(): Map<String, Any?>
        }

        class TwoPathsAnyState(val id: String, val sku: String) : PlainSku, MarkedSku {
            override fun sku(): Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: TwoPathsAnyDone) = Unit
        }

        class DisabledThenBundleAnyState(val id: String) {
            @get:JsonAnyGetter(enabled = false)
            @get:Entries
            val extras: Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: DisabledThenBundleAnyDone) = Unit
        }

        data class FieldAndMethodAnyDo(val n: Int)
        data class FieldAndMethodAnyDone(val n: Int)
        data class RedeclaredAnyDo(val n: Int)
        data class RedeclaredAnyDone(val n: Int)
        data class JvmFieldAnyDo(val n: Int)
        data class JvmFieldAnyDone(val n: Int)
        data class JavaInterfaceAnyDo(val n: Int)
        data class JavaInterfaceAnyDone(val n: Int)
        data class TwoPathsAnyDo(val n: Int)
        data class TwoPathsAnyDone(val n: Int)
        data class DisabledThenBundleAnyDo(val n: Int)
        data class DisabledThenBundleAnyDone(val n: Int)

        @AggregateRoot
        class FieldAndMethodAny(private val state: FieldAndMethodAnyState) {
            fun onCommand(command: FieldAndMethodAnyDo): FieldAndMethodAnyDone = FieldAndMethodAnyDone(1)
        }

        @AggregateRoot
        class RedeclaredAny(private val state: RedeclaredAnyState) {
            fun onCommand(command: RedeclaredAnyDo): RedeclaredAnyDone = RedeclaredAnyDone(1)
        }

        @AggregateRoot
        class JvmFieldAny(private val state: JvmFieldAnyState) {
            fun onCommand(command: JvmFieldAnyDo): JvmFieldAnyDone = JvmFieldAnyDone(1)
        }

        @AggregateRoot
        class JavaInterfaceAny(private val state: JavaInterfaceAnyState) {
            fun onCommand(command: JavaInterfaceAnyDo): JavaInterfaceAnyDone = JavaInterfaceAnyDone(1)
        }

        @AggregateRoot
        class TwoPathsAny(private val state: TwoPathsAnyState) {
            fun onCommand(command: TwoPathsAnyDo): TwoPathsAnyDone = TwoPathsAnyDone(1)
        }

        @AggregateRoot
        class DisabledThenBundleAny(private val state: DisabledThenBundleAnyState) {
            fun onCommand(command: DisabledThenBundleAnyDo): DisabledThenBundleAnyDone = DisabledThenBundleAnyDone(1)
        }
        """.trimIndent(),
    )

    private val javaSource = SourceFile.java(
        "JavaExtrasSource.java",
        """
        package sample;

        import com.fasterxml.jackson.annotation.JsonAnyGetter;
        import java.util.Map;

        public interface JavaExtrasSource {
            @JsonAnyGetter
            Map<String, Object> getExtras();
        }
        """.trimIndent(),
    )

    private val result: JvmCompilationResult by lazy {
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, states, javaSource)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result
    }

    /** The paths of the constants the compiler generates of the state `sample.<state>`. */
    private fun constants(state: String): List<String> {
        val type = result.classLoader.loadClass("sample.${state}Properties")
        val instance = type.getField("INSTANCE").get(null)
        val queryField = result.classLoader.loadClass("me.ahoo.wow.api.query.QueryField")
        val path = queryField.getMethod("getPath")
        return type.declaredFields.filter { it.type == queryField }.map { field ->
            field.isAccessible = true
            path.invoke(field.get(instance)) as String
        }
    }

    /** The keys Wow's JSON of a state writes of an instance of `sample.<state>` made of the strings [arguments]. */
    private fun written(state: String, vararg arguments: String = arrayOf("a-1")): Set<String> {
        val type = result.classLoader.loadClass("sample.$state")
        val instance = type.getConstructor(*arguments.map { String::class.java }.toTypedArray()).newInstance(*arguments)
        return StateJson.mapper.readTree(StateJson.mapper.writeValueAsString(instance)).propertyNames().toSet()
    }

    @Test
    fun `a field any-getter beside a method one`() {
        constants("FieldAndMethodAnyState").assert().isEqualTo(listOf("state.id"))
        written("FieldAndMethodAnyState").assert().isEqualTo(setOf("id", "extras", "card"))
    }

    @Test
    fun `a property redeclared over a superclass's marked field`() {
        constants("RedeclaredAnyState").assert().isEqualTo(listOf("state.id"))
        written("RedeclaredAnyState").assert().isEqualTo(setOf("id", "extras"))
    }

    @Test
    fun `a field that is its property's own accessor, under a rename`() {
        constants("JvmFieldAnyState").assert().isEqualTo(listOf("state.id", "state.more"))
        written("JvmFieldAnyState").assert().isEqualTo(setOf("id", "card"))
    }

    @Test
    fun `a Kotlin member implementing a Java interface's marked getter`() {
        constants("JavaInterfaceAnyState").assert().isEqualTo(listOf("state.id"))
        written("JavaInterfaceAnyState").assert().isEqualTo(setOf("id", "card"))
    }

    @Test
    fun `a member that overrides two supertypes' declarations, the mark on one`() {
        constants("TwoPathsAnyState").assert().isEqualTo(listOf("state.id", "state.sku"))
        written("TwoPathsAnyState", "a-1", "s-1").assert().isEqualTo(setOf("id", "card"))
    }

    @Test
    fun `a direct disabled any-getter beside a bundle listed after it`() {
        constants("DisabledThenBundleAnyState").assert().isEqualTo(listOf("state.id", "state.extras"))
        written("DisabledThenBundleAnyState").assert().isEqualTo(setOf("id", "card"))
    }
}
