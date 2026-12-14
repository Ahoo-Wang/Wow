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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

/**
 * #9484: Kotlin `internal var` / `internal val` / `internal set` properties on aggregate states, events, commands, or
 * nested serialized classes compile to public `$module`-mangled JVM accessors, causing Jackson to leak the Gradle
 * module name into persisted JSON keys.
 */
@OptIn(ExperimentalCompilerApi::class)
class InternalSerializedPropertiesTest {
    private val options = mapOf(ModelSymbolProcessorProvider.CONTEXT_OPTION to "finance")

    private fun compile(body: String): JvmCompilationResult {
        val source = SourceFile.kotlin(
            "Sample.kt",
            """
            package sample

            import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
            import com.fasterxml.jackson.annotation.JsonGetter
            import com.fasterxml.jackson.annotation.JsonIgnore
            import com.fasterxml.jackson.annotation.JsonIgnoreProperties
            import com.fasterxml.jackson.annotation.JsonIgnoreType
            import com.fasterxml.jackson.annotation.JsonProperty
            import com.fasterxml.jackson.annotation.JsonSetter
            import com.fasterxml.jackson.annotation.JsonValue
            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            $body
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, source)
        return result
    }

    @Test
    fun `warns on internal var, internal val, and internal set properties on state, event, command, and nested class`() {
        val result = compile(
            """
            @CreateAggregate
            data class OpenInvoice(
                @AggregateId val id: String,
                internal val commandSecret: String = "",
            )

            data class InvoiceOpened(
                val id: String,
                internal val eventFlag: Boolean = false,
            )

            class NestedAllocation {
                internal var ratio: Int = 0
            }

            class InvoiceState(val id: String) {
                internal var invoiceAmountLimit: Int = 0
                internal val internalTag: String = "x"
                internal var privateSetVar: Int = 0
                    private set
                var internalSetVar: Int = 0
                    internal set
                var allocations: List<NestedAllocation> = emptyList()

                fun onSourcing(event: InvoiceOpened) {}
            }

            @AggregateRoot
            class Invoice(private val state: InvoiceState) {
                // Root helper (root != state): never serialized into snapshots, must not warn.
                internal var rootScratch: Int = 0

                fun onCommand(command: OpenInvoice): InvoiceOpened = InvoiceOpened(command.id)
            }
            """.trimIndent(),
        )

        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert()
            .contains("state InvoiceState's internal var invoiceAmountLimit compiles to public JVM getter/setter")
            .contains("var invoiceAmountLimit ... private set")
            .contains("@get:JsonProperty(\"invoiceAmountLimit\") @set:JsonProperty(\"invoiceAmountLimit\")")
            .contains("@Suppress(\"InternalSerializedProperty\")")
            .contains("state InvoiceState's internal val internalTag compiles to a public JVM getter")
            .contains("state InvoiceState's internal var privateSetVar compiles to a public JVM getter")
            .contains("state InvoiceState's var internalSetVar has an internal setter")
            .contains("nested class NestedAllocation's internal var ratio compiles to public JVM getter/setter")
            .contains("event InvoiceOpened's internal val eventFlag compiles to a public JVM getter")
            .contains("command OpenInvoice's internal val commandSecret compiles to a public JVM getter")
            .doesNotContain("rootScratch")
    }

    @Test
    fun `warns when root is its own state and declares internal var`() {
        val result = compile(
            """
            @CreateAggregate
            data class Open(@AggregateId val id: String)
            data class Opened(val id: String)

            @AggregateRoot
            class Ledger(val id: String) {
                internal var limit: Int = 0
                fun onCommand(command: Open): Opened = Opened(command.id)
                fun onSourcing(event: Opened) {}
            }
            """.trimIndent(),
        )

        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().contains("state Ledger's internal var limit compiles to public JVM getter/setter")
    }

    @Test
    fun `warns on inherited internal var from same-module superclass and empty JsonProperty`() {
        val result = compile(
            """
            @CreateAggregate
            data class Open(@AggregateId val id: String)
            data class Opened(val id: String)

            open class BaseState {
                internal var inheritedLimit: Int = 0
                @get:JsonProperty
                internal val emptyName: String = ""
                // Field-targeted @JsonIgnore and @JsonProperty do NOT stop Jackson from serializing mangled accessors.
                @JsonIgnore
                internal var fieldOnlyIgnored: Int = 0
                @JsonProperty("stable")
                internal var fieldOnlyNamed: Int = 0
            }

            @JsonIgnoreProperties("listedOnly")
            class OrderState(val id: String) : BaseState() {
                internal var listedOnly: Int = 0
                fun onSourcing(event: Opened) {}
            }

            @AggregateRoot
            class Order(private val state: OrderState) {
                fun onCommand(command: Open): Opened = Opened(command.id)
            }
            """.trimIndent(),
        )

        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert()
            .contains("state OrderState's internal var inheritedLimit compiles to public JVM getter/setter")
            .contains("state OrderState's internal val emptyName compiles to a public JVM getter")
            .contains("state OrderState's internal var fieldOnlyIgnored compiles to public JVM getter/setter")
            .contains("state OrderState's internal var fieldOnlyNamed compiles to public JVM getter/setter")
            .contains("state OrderState's internal var listedOnly compiles to public JVM getter/setter")
    }

    @Test
    fun `handles partial accessor annotations, java beans Transient(false), typealiases, cycles, and protected setters`() {
        val result = compile(
            """
            @CreateAggregate
            data class Open(@AggregateId val id: String)
            data class Opened(val id: String)

            class CyclicNode {
                var next: CyclicNode? = null
                internal var weight: Int = 0
            }

            typealias NodeAlias = CyclicNode

            open class EdgeState(val id: String) {
                @get:JsonProperty("halfNamed")
                internal var halfNamed: Int = 0

                @set:JsonProperty("halfSetter")
                internal var halfSetter: Int = 0

                @get:JsonGetter
                @set:JsonSetter
                internal var emptyGetterSetter: Int = 0

                @get:java.beans.Transient(false)
                internal val notTransient: Int = 0

                var protectedSet: Int = 0
                    protected set

                var node: NodeAlias? = null

                fun onSourcing(event: Opened) {}
            }

            @AggregateRoot
            class Edge(private val state: EdgeState) {
                fun onCommand(command: Open): Opened = Opened(command.id)
            }
            """.trimIndent(),
        )

        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert()
            .contains("state EdgeState's var halfNamed has an internal setter")
            .contains("state EdgeState's internal var halfSetter compiles to a public JVM getter")
            .contains("state EdgeState's internal var emptyGetterSetter compiles to public JVM getter/setter")
            .contains("state EdgeState's internal val notTransient compiles to a public JVM getter")
            .contains("nested class CyclicNode's internal var weight compiles to public JVM getter/setter")
            .doesNotContain("protectedSet")
    }

    @Test
    fun `does not warn on safe visibilities, computed properties, JvmField, or ignored accessors`() {
        val result = compile(
            """
            @CreateAggregate
            data class Open(@AggregateId val id: String)
            data class Opened(val id: String)

            class CleanState(val id: String) {
                var safePrivateSet: Int = 0
                    private set
                private var totallyPrivate: Int = 0
                val publicVal: String = "ok"
                internal val computedWithoutField: Int get() = safePrivateSet + 1
                internal val String.extLen: Int get() = length

                @JvmField
                internal var jvmFieldVar: Int = 0

                @get:JsonIgnore
                @set:JsonIgnore
                internal var ignoredAccessors: Int = 0

                @get:JsonIgnore
                internal val ignoredVal: Int = 0

                @get:java.beans.Transient
                @set:java.beans.Transient
                internal var beansTransient: Int = 0

                @get:JvmSynthetic
                @set:JvmSynthetic
                internal var syntheticVar: Int = 0

                @set:JsonIgnore
                var ignoredInternalSet: Int = 0
                    internal set

                fun onSourcing(event: Opened) {}
            }

            @AggregateRoot
            class Clean(private val state: CleanState) {
                fun onCommand(command: Open): Opened = Opened(command.id)
            }
            """.trimIndent(),
        )

        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().doesNotContain("InternalSerializedProperty")
    }

    @Test
    fun `does not warn on explicitly named accessors, JvmName, value classes, JsonValue, enums, or JsonIgnoreType`() {
        val result = compile(
            """
            @CreateAggregate data class Open(@AggregateId val id: String)
            data class Opened(val id: String)
            @JacksonAnnotationsInside @JsonProperty("bundled") annotation class BundledName
            @JsonIgnoreType class IgnoredPayload { internal var hidden: Int = 0 }
            @JvmInline value class Money(internal val cents: Long)
            class SingleValue(internal val raw: String) { @JsonValue fun asText(): String = raw }
            class PropertyJsonValue(@get:JsonValue val raw: String, internal var extra: Int = 0)
            enum class Status { ACTIVE; internal val rank: Int = 1 }
            class Box<T>(val value: T)

            class NamedState(val id: String) {
                @get:JsonProperty("namedVar") @set:JsonProperty("namedVar") internal var explicitlyNamedVar: Int = 0
                @get:JsonProperty("namedVal") internal val explicitlyNamedVal: Int = 0
                @get:JsonGetter("getterNamed") @set:JsonSetter("getterNamed") internal var getterSetterNamed: Int = 0
                @get:BundledName internal val bundledVal: Int = 0
                @get:JvmName("getJvmRenamed") @set:JvmName("setJvmRenamed") internal var jvmRenamed: Int = 0
                var money: Money = Money(0)
                var single: SingleValue = SingleValue("a")
                var propJsonValue: PropertyJsonValue = PropertyJsonValue("b")
                var status: Status = Status.ACTIVE
                var ignoredType: IgnoredPayload? = null
                var box: Box<String>? = null
                var ref: me.ahoo.wow.api.aggregate.AggregateRef? = null
                fun onSourcing(event: Opened) {}
            }

            @AggregateRoot
            class Named(private val state: NamedState) {
                fun onCommand(command: Open): Opened = Opened(command.id)
            }
            """.trimIndent(),
        )

        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().doesNotContain("InternalSerializedProperty")
    }

    @Test
    fun `supports @Suppress on property, declaring class, state class, and aggregate root`() {
        val result = compile(
            """
            @CreateAggregate
            data class Open(@AggregateId val id: String)
            data class Opened(val id: String)

            @Suppress("InternalSerializedProperty")
            open class SuppressedBase {
                internal var fromBase: Int = 0
            }

            class PropertySuppressedState(val id: String) : SuppressedBase() {
                @Suppress("InternalSerializedProperty")
                internal var onProp: Int = 0
                fun onSourcing(event: Opened) {}
            }

            @AggregateRoot
            class PropSuppressed(private val state: PropertySuppressedState) {
                fun onCommand(command: Open): Opened = Opened(command.id)
            }

            @Suppress("InternalSerializedProperty")
            class ClassSuppressedState(val id: String) {
                internal var onState: Int = 0
                fun onSourcing(event: Opened) {}
            }

            @AggregateRoot
            class ClassSuppressed(private val state: ClassSuppressedState) {
                fun onCommand(command: Open): Opened = Opened(command.id)
            }

            class RootSuppressedState(val id: String) {
                internal var onRootState: Int = 0
                fun onSourcing(event: Opened) {}
            }

            @Suppress("InternalSerializedProperty")
            @AggregateRoot
            class RootSuppressed(private val state: RootSuppressedState) {
                fun onCommand(command: Open): Opened = Opened(command.id)
            }
            """.trimIndent(),
        )

        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result.messages.assert().doesNotContain("InternalSerializedProperty")
    }

    // Runtime Jackson behavior verification for internal properties with different annotations.
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties("listedOnly")
    class ListedOnlyProbe {
        internal var listedOnly: Int = 1
    }

    class FieldJsonIgnoreProbe {
        @JsonIgnore
        internal var fieldIgnored: Int = 1
    }

    class AccessorJsonIgnoreProbe {
        @get:JsonIgnore
        @set:JsonIgnore
        internal var accessorIgnored: Int = 1
    }

    class FieldJsonPropertyProbe {
        @JsonProperty("limit")
        internal var fieldNamed: Int = 1
    }

    class AccessorJsonPropertyProbe {
        @get:JsonProperty("limit")
        @set:JsonProperty("limit")
        internal var accessorNamed: Int = 1
    }

    @Test
    fun `verifies Jackson KotlinModule wire behavior for internal var annotations`() {
        val mapper = JsonMapper.builder()
            .addModule(KotlinModule.Builder().build())
            .build()
        // Field-targeted @JsonIgnore, @JsonProperty, and @JsonIgnoreProperties still leak $module-mangled keys.
        mapper.writeValueAsString(FieldJsonIgnoreProbe()).assert().contains("fieldIgnored$")
        mapper.writeValueAsString(ListedOnlyProbe()).assert().contains("listedOnly$")
        mapper.writeValueAsString(FieldJsonPropertyProbe()).assert().contains("fieldNamed$", "\"limit\":1")
        // Accessor-targeted @get:/@set: annotations actually control the mangled JVM accessors.
        mapper.writeValueAsString(AccessorJsonIgnoreProbe()).assert().isEqualTo("{}")
        mapper.writeValueAsString(AccessorJsonPropertyProbe()).assert().isEqualTo("""{"limit":1}""")
    }
}
