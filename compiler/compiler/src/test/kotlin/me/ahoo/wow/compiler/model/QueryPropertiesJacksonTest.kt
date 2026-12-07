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

/**
 * `<State>Properties` holds a path for each property Jackson writes of the state, where a mark stands as Jackson reads
 * it (#7704): the nearest mark of each accessor along the declarations a property overrides, a setter's, one an
 * annotation bundles (`@JacksonAnnotationsInside`), a superclass's `@JsonIgnoreProperties`, and none of a superclass's
 * field once the property is declared anew. The manifest tools' `StateQueryFieldsTest` holds the state schema of the
 * same shapes to the same paths, so a reading that drifts from Jackson's fails on one side or the other.
 */
@OptIn(ExperimentalCompilerApi::class)
class QueryPropertiesJacksonTest {
    private val states = SourceFile.kotlin(
        "States.kt",
        """
        package sample

        import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
        import com.fasterxml.jackson.annotation.JsonAnyGetter
        import com.fasterxml.jackson.annotation.JsonAnySetter
        import com.fasterxml.jackson.annotation.JsonIgnore
        import com.fasterxml.jackson.annotation.JsonIgnoreProperties
        import com.fasterxml.jackson.annotation.JsonInclude
        import com.fasterxml.jackson.annotation.JsonProperty
        import me.ahoo.wow.api.annotation.AggregateRoot
        import tools.jackson.databind.PropertyNamingStrategies
        import tools.jackson.databind.annotation.JsonNaming

        @Target(
            AnnotationTarget.PROPERTY_GETTER,
            AnnotationTarget.FIELD,
            AnnotationTarget.FUNCTION,
            AnnotationTarget.ANNOTATION_CLASS,
        )
        @Retention(AnnotationRetention.RUNTIME)
        @JacksonAnnotationsInside
        @JsonIgnore
        annotation class Hidden

        // A bundle of a bundle.
        @Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
        @Retention(AnnotationRetention.RUNTIME)
        @JacksonAnnotationsInside
        @Hidden
        annotation class Concealed

        // A bundle of no @JsonIgnore.
        @Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
        @Retention(AnnotationRetention.RUNTIME)
        @JacksonAnnotationsInside
        @JsonInclude(JsonInclude.Include.NON_NULL)
        annotation class Lenient

        interface Coded {
            @get:JsonIgnore
            val code: String
        }

        open class Noted(@JsonIgnore open val note: String)

        @JsonIgnoreProperties("draft")
        open class Drafted {
            var draft: String = "d"
        }

        class SetterState(val id: String) {
            @set:JsonIgnore
            var secret: String = "s"
            var seen: Int = 0
            fun onSourcing(event: SetterDone) = Unit
        }

        class BundleState(val id: String) {
            @get:Hidden
            var code: String = "c"
            var seen: Int = 0
            fun onSourcing(event: BundleDone) = Unit
        }

        class InheritedState(val id: String) : Coded {
            override val code: String = "c"
            var seen: Int = 0
            fun onSourcing(event: InheritedDone) = Unit
        }

        class SetBackState(val id: String) : Coded {
            @get:JsonIgnore(false)
            override val code: String = "c"
            var seen: Int = 0
            fun onSourcing(event: SetBackDone) = Unit
        }

        class AnewState(val id: String) : Noted("n") {
            override val note: String = "n"
            var seen: Int = 0
            fun onSourcing(event: AnewDone) = Unit
        }

        class DraftedState(val id: String) : Drafted() {
            var seen: Int = 0
            fun onSourcing(event: DraftedDone) = Unit
        }

        @JsonIgnoreProperties(value = ["draft"], allowGetters = true)
        class AllowGettersState(val id: String) {
            var draft: String = "d"
            var seen: Int = 0
            fun onSourcing(event: AllowGettersDone) = Unit
        }

        @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
        open class Snaked

        typealias SnakedBase = Snaked
        typealias DraftedBase = Drafted

        class AliasNamedState(val id: String) : SnakedBase() {
            var seenCount: Int = 0
            fun onSourcing(event: AliasNamedDone) = Unit
        }

        class AliasDraftedState(val id: String) : DraftedBase() {
            var seen: Int = 0
            fun onSourcing(event: AliasDraftedDone) = Unit
        }

        class NestedState(val id: String) {
            @get:Concealed
            var code: String = "c"
            var seen: Int = 0
            fun onSourcing(event: NestedDone) = Unit
        }

        class LenientState(val id: String) {
            @get:Lenient
            var maybe: String? = null
            fun onSourcing(event: LenientDone) = Unit
        }

        class ShownState(val id: String) {
            @set:JsonIgnore
            @get:JsonProperty("shown")
            var hidden: String = "h"
            fun onSourcing(event: ShownDone) = Unit
        }

        class AnyGetterState(val id: String) {
            @get:JsonAnyGetter
            val extras: Map<String, Int> = mapOf("count" to 1)
            var seen: Int = 0
            fun onSourcing(event: AnyGetterDone) = Unit
        }

        class AnyFieldState(val id: String) {
            @JsonAnyGetter
            @JsonAnySetter
            val extras: MutableMap<String, Any?> = linkedMapOf()
            var seen: Int = 0
            fun onSourcing(event: AnyFieldDone) = Unit
        }

        class DisabledAnyState(val id: String) {
            @get:JsonAnyGetter(enabled = false)
            val extras: Map<String, Int> = mapOf("count" to 1)
            fun onSourcing(event: DisabledAnyDone) = Unit
        }

        interface SkuEntries {
            @JsonAnyGetter
            fun sku(): Map<String, Any?>
        }

        class InterfaceAnyState(val id: String, val sku: String) : SkuEntries {
            override fun sku(): Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: InterfaceAnyDone) = Unit
        }

        @Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS)
        @Retention(AnnotationRetention.RUNTIME)
        @JacksonAnnotationsInside
        @JsonAnyGetter
        annotation class Entries

        // A bundle of a bundle.
        @Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
        @Retention(AnnotationRetention.RUNTIME)
        @JacksonAnnotationsInside
        @Entries
        annotation class MoreEntries

        class NestedBundleAnyState(val id: String) {
            @get:MoreEntries
            val extras: Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: NestedBundleAnyDone) = Unit
        }

        class BundledAnyState(val id: String) {
            @get:Entries
            val extras: Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: BundledAnyDone) = Unit
        }

        class RenamedFieldAnyState(val id: String) {
            @field:JsonAnyGetter
            @field:JsonProperty("more")
            val extras: Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: RenamedFieldAnyDone) = Unit
        }

        @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
        class NamedFieldAnyState(val id: String) {
            @field:JsonAnyGetter
            val extraFields: Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: NamedFieldAnyDone) = Unit
        }

        class RenamedGetterAnyState(val id: String) {
            @get:JsonAnyGetter
            @get:JsonProperty("more")
            val extras: Map<String, Any?> = mapOf("card" to "c-1")
            fun onSourcing(event: RenamedGetterAnyDone) = Unit
        }

        class NamedAnyState(val id: String) {
            var seen: Int = 0
            @JsonAnyGetter
            fun seen(): Map<String, Any?> = mapOf("count" to 1)
            fun onSourcing(event: NamedAnyDone) = Unit
        }

        data class SetterDo(val n: Int)
        data class SetterDone(val n: Int)
        data class BundleDo(val n: Int)
        data class BundleDone(val n: Int)
        data class InheritedDo(val n: Int)
        data class InheritedDone(val n: Int)
        data class SetBackDo(val n: Int)
        data class SetBackDone(val n: Int)
        data class AnewDo(val n: Int)
        data class AnewDone(val n: Int)
        data class DraftedDo(val n: Int)
        data class DraftedDone(val n: Int)
        data class AllowGettersDo(val n: Int)
        data class AllowGettersDone(val n: Int)
        data class AliasNamedDo(val n: Int)
        data class AliasNamedDone(val n: Int)
        data class AliasDraftedDo(val n: Int)
        data class AliasDraftedDone(val n: Int)
        data class ShownDo(val n: Int)
        data class ShownDone(val n: Int)
        data class NestedDo(val n: Int)
        data class NestedDone(val n: Int)
        data class LenientDo(val n: Int)
        data class LenientDone(val n: Int)
        data class AnyGetterDo(val n: Int)
        data class AnyGetterDone(val n: Int)
        data class AnyFieldDo(val n: Int)
        data class AnyFieldDone(val n: Int)
        data class DisabledAnyDo(val n: Int)
        data class DisabledAnyDone(val n: Int)
        data class NestedBundleAnyDo(val n: Int)
        data class NestedBundleAnyDone(val n: Int)
        data class InterfaceAnyDo(val n: Int)
        data class InterfaceAnyDone(val n: Int)
        data class BundledAnyDo(val n: Int)
        data class BundledAnyDone(val n: Int)
        data class RenamedFieldAnyDo(val n: Int)
        data class RenamedFieldAnyDone(val n: Int)
        data class NamedFieldAnyDo(val n: Int)
        data class NamedFieldAnyDone(val n: Int)
        data class RenamedGetterAnyDo(val n: Int)
        data class RenamedGetterAnyDone(val n: Int)
        data class NamedAnyDo(val n: Int)
        data class NamedAnyDone(val n: Int)

        @AggregateRoot
        class Setter(private val state: SetterState) { fun onCommand(command: SetterDo): SetterDone = SetterDone(1) }

        @AggregateRoot
        class Bundle(private val state: BundleState) { fun onCommand(command: BundleDo): BundleDone = BundleDone(1) }

        @AggregateRoot
        class Inherited(private val state: InheritedState) {
            fun onCommand(command: InheritedDo): InheritedDone = InheritedDone(1)
        }

        @AggregateRoot
        class SetBack(private val state: SetBackState) { fun onCommand(command: SetBackDo): SetBackDone = SetBackDone(1) }

        @AggregateRoot
        class Anew(private val state: AnewState) { fun onCommand(command: AnewDo): AnewDone = AnewDone(1) }

        @AggregateRoot
        class Drafty(private val state: DraftedState) {
            fun onCommand(command: DraftedDo): DraftedDone = DraftedDone(1)
        }

        @AggregateRoot
        class AllowGetter(private val state: AllowGettersState) {
            fun onCommand(command: AllowGettersDo): AllowGettersDone = AllowGettersDone(1)
        }

        @AggregateRoot
        class AliasNamed(private val state: AliasNamedState) {
            fun onCommand(command: AliasNamedDo): AliasNamedDone = AliasNamedDone(1)
        }

        @AggregateRoot
        class AliasDrafted(private val state: AliasDraftedState) {
            fun onCommand(command: AliasDraftedDo): AliasDraftedDone = AliasDraftedDone(1)
        }

        @AggregateRoot
        class Shown(private val state: ShownState) { fun onCommand(command: ShownDo): ShownDone = ShownDone(1) }

        @AggregateRoot
        class Nested(private val state: NestedState) { fun onCommand(command: NestedDo): NestedDone = NestedDone(1) }

        @AggregateRoot
        class Lax(private val state: LenientState) {
            fun onCommand(command: LenientDo): LenientDone = LenientDone(1)
        }

        @AggregateRoot
        class AnyGetter(private val state: AnyGetterState) {
            fun onCommand(command: AnyGetterDo): AnyGetterDone = AnyGetterDone(1)
        }

        @AggregateRoot
        class AnyField(private val state: AnyFieldState) {
            fun onCommand(command: AnyFieldDo): AnyFieldDone = AnyFieldDone(1)
        }

        @AggregateRoot
        class DisabledAny(private val state: DisabledAnyState) {
            fun onCommand(command: DisabledAnyDo): DisabledAnyDone = DisabledAnyDone(1)
        }

        @AggregateRoot
        class NestedBundleAnyRoot(private val state: NestedBundleAnyState) {
            fun onCommand(command: NestedBundleAnyDo): NestedBundleAnyDone = NestedBundleAnyDone(1)
        }

        @AggregateRoot
        class InterfaceAnyRoot(private val state: InterfaceAnyState) {
            fun onCommand(command: InterfaceAnyDo): InterfaceAnyDone = InterfaceAnyDone(1)
        }

        @AggregateRoot
        class BundledAnyRoot(private val state: BundledAnyState) {
            fun onCommand(command: BundledAnyDo): BundledAnyDone = BundledAnyDone(1)
        }

        @AggregateRoot
        class RenamedFieldAnyRoot(private val state: RenamedFieldAnyState) {
            fun onCommand(command: RenamedFieldAnyDo): RenamedFieldAnyDone = RenamedFieldAnyDone(1)
        }

        @AggregateRoot
        class NamedFieldAnyRoot(private val state: NamedFieldAnyState) {
            fun onCommand(command: NamedFieldAnyDo): NamedFieldAnyDone = NamedFieldAnyDone(1)
        }

        @AggregateRoot
        class RenamedGetterAnyRoot(private val state: RenamedGetterAnyState) {
            fun onCommand(command: RenamedGetterAnyDo): RenamedGetterAnyDone = RenamedGetterAnyDone(1)
        }

        @AggregateRoot
        class NamedAny(private val state: NamedAnyState) {
            fun onCommand(command: NamedAnyDo): NamedAnyDone = NamedAnyDone(1)
        }
        """.trimIndent(),
    )

    private val result: JvmCompilationResult by lazy {
        val (_, result) = compileModel("generate", ManifestFragmentFixtures.context, states)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result
    }

    private fun paths(state: String): List<String> = result.paths("sample.${state}Properties")

    @Test
    fun `a setter's mark, and one an annotation bundles, leave the property out, as Jackson writes none of it`() {
        paths("SetterState").assert().isEqualTo(listOf("state.id", "state.seen"))
        paths("BundleState").assert().isEqualTo(listOf("state.id", "state.seen"))
    }

    @Test
    fun `the nearest mark along the declarations a property overrides decides, so one set back keeps it`() {
        paths("InheritedState").assert().isEqualTo(listOf("state.id", "state.seen"))
        paths("SetBackState").assert().isEqualTo(listOf("state.id", "state.code", "state.seen"))
    }

    @Test
    fun `a superclass's field mark does not reach a property declared anew, and its JsonIgnoreProperties does`() {
        paths("AnewState").assert().isEqualTo(listOf("state.id", "state.note", "state.seen"))
        paths("DraftedState").assert().isEqualTo(listOf("state.id", "state.seen"))
        paths("AllowGettersState").assert().isEqualTo(listOf("state.id", "state.draft", "state.seen"))
    }

    @Test
    fun `a supertype written through a type alias is read as its class, its JsonNaming and JsonIgnoreProperties too`() {
        paths("AliasNamedState").assert().isEqualTo(listOf("state.id", "state.seen_count"))
        paths("AliasDraftedState").assert().isEqualTo(listOf("state.id", "state.seen"))
    }

    @Test
    fun `a bundle of a bundle is read through, and one of no JsonIgnore leaves the property written`() {
        paths("NestedState").assert().isEqualTo(listOf("state.id", "state.seen"))
        paths("LenientState").assert().isEqualTo(listOf("state.id", "state.maybe"))
    }

    @Test
    fun `an ignored setter beside a named getter leaves the property written, under the getter's name`() {
        paths("ShownState").assert().isEqualTo(listOf("state.id", "state.shown"))
    }

    @Test
    fun `a property whose getter or field is the any-getter is left out, as Jackson writes its entries in its place`() {
        paths("AnyGetterState").assert().isEqualTo(listOf("state.id", "state.seen"))
        paths("AnyFieldState").assert().isEqualTo(listOf("state.id", "state.seen"))
        // A disabled any-getter is a property as any other.
        paths("DisabledAnyState").assert().isEqualTo(listOf("state.id", "state.extras"))
        // A function of the any-getter, named as a property, takes that property's place.
        paths("NamedAnyState").assert().isEqualTo(listOf("state.id"))
    }

    @Test
    fun `a mark merged from an overridden member or a bundle counts, and a field any-getter of another name is written`() {
        paths("InterfaceAnyState").assert().isEqualTo(listOf("state.id"))
        paths("BundledAnyState").assert().isEqualTo(listOf("state.id"))
        paths("NestedBundleAnyState").assert().isEqualTo(listOf("state.id"))
        // Jackson writes the renamed property, the field any-getter's entries beside it.
        paths("RenamedFieldAnyState").assert().isEqualTo(listOf("state.id", "state.more"))
        paths("NamedFieldAnyState").assert().isEqualTo(listOf("state.id", "state.extra_fields"))
        // A getter any-getter takes its renamed property's place.
        paths("RenamedGetterAnyState").assert().isEqualTo(listOf("state.id"))
    }

    /** The paths of the generated object's own constants, in declaration order. */
    private fun JvmCompilationResult.paths(name: String): List<String> {
        val type = classLoader.loadClass(name)
        val instance = type.getField("INSTANCE").get(null)
        val queryField = classLoader.loadClass("me.ahoo.wow.api.query.QueryField")
        val path = queryField.getMethod("getPath")
        return type.declaredFields.filter { it.type == queryField }.map { field ->
            field.isAccessible = true
            path.invoke(field.get(instance)) as String
        }
    }
}
