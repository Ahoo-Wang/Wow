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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SnapshotProperties
import me.ahoo.wow.manifest.tools.codegen.StateFields
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.StateQueryFields
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Optional
import java.util.function.Consumer

// The shapes of the compiler's AnyGetterShapesTest, each with the constants the compiler generates of it (#7779).
@Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@JacksonAnnotationsInside
@JsonAnyGetter
annotation class AnyShapeEntries

class AnyShapeFieldAndMethodState(val id: String) {
    @field:JsonAnyGetter
    val extras: Map<String, Any?> = mapOf("count" to 1)

    @JsonAnyGetter
    fun more(): Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

object AnyShapeFieldAndMethodStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
}

open class AnyShapeMarkedBase {
    @field:JsonAnyGetter
    open val extras: Map<String, Any?> = mapOf("count" to 1)
}

class AnyShapeRedeclaredState(val id: String) : AnyShapeMarkedBase() {
    override val extras: Map<String, Any?> = mapOf("count" to 2)
}

object AnyShapeRedeclaredStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
}

class AnyShapeJvmFieldState(val id: String) {
    @JvmField
    @field:JsonAnyGetter
    @field:JsonProperty("more")
    val extras: Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

object AnyShapeJvmFieldStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__MORE: QueryField<Map<String, Any?>> = QueryField.of("state.more")
}

// Kotlin refuses a property over a Java getter ("overrides nothing"), so the getter is implemented by a function.
class AnyShapeJavaInterfaceState(val id: String) : JavaExtrasSource {
    override fun getExtras(): Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

object AnyShapeJavaInterfaceStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
}

interface AnyShapePlainSku {
    fun sku(): Map<String, Any?>
}

interface AnyShapeMarkedSku {
    @JsonAnyGetter
    fun sku(): Map<String, Any?>
}

class AnyShapeTwoPathsState(val id: String, val sku: String) : AnyShapePlainSku, AnyShapeMarkedSku {
    override fun sku(): Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

object AnyShapeTwoPathsStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__SKU: QueryField<String> = QueryField.of("state.sku")
}

class AnyShapeDisabledThenBundleState(val id: String) {
    @get:JsonAnyGetter(enabled = false)
    @get:AnyShapeEntries
    val extras: Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

object AnyShapeDisabledThenBundleStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__EXTRAS: QueryField<Map<String, Any?>> = QueryField.of("state.extras")
}

// The two-paths shape below the state, in a property, a list's elements and an Optional's value, beside constants
// the mark explains, one in the any-getter's class.
class AnyShapeLine(val sku: String) : AnyShapePlainSku, AnyShapeMarkedSku {
    // A field's mark, which the compiler does not read: a val, as a var Wow's JSON leaves out is refused (#9181).
    @field:JsonIgnore
    val note: String = "n"

    override fun sku(): Map<String, Any?> = mapOf("card" to "c-1")

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

class AnyShapeNestedState(
    val id: String,
    val line: AnyShapeLine,
    val lines: List<AnyShapeLine>,
    val maybe: Optional<AnyShapeLine>,
) {
    @field:JsonIgnore
    val secret: String = "s"
}

object AnyShapeNestedStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__LINE__SKU: QueryField<String> = QueryField.of("state.line.sku")
    val STATE__LINES__SKU: QueryField<String> = QueryField.of("state.lines.sku")
    val STATE__LINE__NOTE: QueryField<String> = QueryField.of("state.line.note")
    val STATE__MAYBE__SKU: QueryField<String> = QueryField.of("state.maybe.sku")
    val STATE__GONE__SKU: QueryField<String> = QueryField.of("state.gone.sku")
    val STATE__SECRET: QueryField<String> = QueryField.of("state.secret")
}

/**
 * What the build does with each shape of an any-getter the compiler reads otherwise than Jackson (#7779), as both
 * stand: the state schema, and the completion's check of the compiler's constants against it ([StateQueryFields]).
 * A constant whose path is the place of its class's any-getter fails, naming the any-getter as the cause; a property
 * Jackson writes and the compiler dropped passes, its constant missing.
 */
class AnyGetterShapesFieldsTest {
    @Test
    fun `a field any-getter beside a method one passes, the written property's constant missing`(@TempDir dir: File) {
        complete(dir, AnyShapeFieldAndMethodState::class.java).assert().isEqualTo(listOf("state.extras", "state.id"))
    }

    @Test
    fun `a property redeclared over a superclass's marked field passes, its constant missing`(@TempDir dir: File) {
        complete(dir, AnyShapeRedeclaredState::class.java).assert().isEqualTo(listOf("state.extras", "state.id"))
    }

    @Test
    fun `a Kotlin function implementing a Java interface's marked getter passes, as both agree`(@TempDir dir: File) {
        complete(dir, AnyShapeJavaInterfaceState::class.java).assert().isEqualTo(listOf("state.id"))
    }

    @Test
    fun `a field that is its own accessor under a rename fails, naming the any-getter`(@TempDir dir: File) {
        refusal(dir, AnyShapeJvmFieldState::class.java).assert().isEqualTo(
            "Query fields of states that name paths their state's schema does not hold: " +
                "${AnyShapeJvmFieldState::class.java.name}: AnyShapeJvmFieldStateProperties.STATE__MORE names " +
                "state.more, the place of the entries of AnyShapeJvmFieldState's any-getter. Jackson writes no such " +
                "path, so every query naming the constant is refused: $ANY_GETTER_REMEDY.",
        )
    }

    @Test
    fun `a member over two supertypes' declarations fails, naming the any-getter`(@TempDir dir: File) {
        refusal(dir, AnyShapeTwoPathsState::class.java).assert().contains(
            "AnyShapeTwoPathsStateProperties.STATE__SKU names state.sku, the place of the entries of " +
                "AnyShapeTwoPathsState's any-getter. ",
            ANY_GETTER_REMEDY,
        ).doesNotContain("@JsonIgnore")
    }

    @Test
    fun `a direct disabled any-getter beside a bundle listed after it fails, naming the any-getter`(
        @TempDir dir: File,
    ) {
        refusal(dir, AnyShapeDisabledThenBundleState::class.java).assert().contains(
            "AnyShapeDisabledThenBundleStateProperties.STATE__EXTRAS names state.extras, the place of the entries of " +
                "AnyShapeDisabledThenBundleState's any-getter. ",
            ANY_GETTER_REMEDY,
        ).doesNotContain("@JsonIgnore")
    }

    @Test
    fun `below the state the any-getter's class is named, and a constant not its place keeps the mark's remedy`(
        @TempDir dir: File,
    ) {
        val state = AnyShapeNestedState::class.java.name
        val line = AnyShapeLine::class.java.name
        refusal(dir, AnyShapeNestedState::class.java).assert().isEqualTo(
            "Query fields of states that name paths their state's schema does not hold: " +
                "$state: AnyShapeNestedStateProperties.STATE__LINE__SKU names state.line.sku, the place of the " +
                "entries of AnyShapeLine's any-getter; " +
                "$state: AnyShapeNestedStateProperties.STATE__LINES__SKU names state.lines.sku, the place of the " +
                "entries of AnyShapeLine's any-getter; " +
                "$state: AnyShapeNestedStateProperties.STATE__LINE__NOTE names state.line.note, a property Wow's " +
                "JSON does not write; " +
                "$state: AnyShapeNestedStateProperties.STATE__MAYBE__SKU names state.maybe.sku, the place of the " +
                "entries of AnyShapeLine's any-getter; " +
                "$state: AnyShapeNestedStateProperties.STATE__GONE__SKU names state.gone.sku, a name no property of " +
                "$state goes by, which Wow's JSON does not write; " +
                "$state: AnyShapeNestedStateProperties.STATE__SECRET names state.secret, a property Wow's JSON does " +
                "not write. Jackson writes no such path, so every query naming the constant is refused: " +
                "$ANY_GETTER_REMEDY; ${ignoreRemedy(line, "note", state = false)}; " +
                "end the paths at $state with wow { queryLeaves.add(\"$state\") }, which leaves the state no " +
                "constant of its own and changes nothing Wow's JSON writes or reads; " +
                "${ignoreRemedy(state, "secret", state = true)}.",
        )
    }

    /** The remedy of a property [name] of [owner] that Wow's JSON neither writes nor reads; [state] when it is one. */
    private fun ignoreRemedy(owner: String, name: String, state: Boolean): String =
        "mark $owner's property $name @JsonIgnore where the compiler reads the mark, on the property or its getter, " +
            "which changes nothing Wow's JSON writes or reads, as it reads none either, or end the paths at $owner " +
            "with wow { queryLeaves.add(\"$owner\") }, which " +
            (if (state) "leaves the state no constant of its own and " else "") +
            "changes nothing Wow's JSON writes or reads"

    /**
     * The paths of [state]'s schema, sorted, its fragment completed without the refusal a build asks first: a build lets
     * no state hold an any-getter (`UnsupportedShapesTest`), and what its schema would say is still held here.
     */
    private fun complete(dir: File, state: Class<*>): List<String> {
        val fragment = File(dir, "fragment.json")
        val output = File(dir, "completed.json")
        ManifestJson.write(SchemaIntrospectorFixtures.stateFragment(state), fragment)
        ManifestTools.completeFragment(fragment, output, emptyMap(), Consumer {}, SchemaIntrospector::complete)
        val completed = ManifestJson.read(output)
        return StateFields.of(completed.contexts.single().aggregates.single().state.schema, completed.defs)
            .map { it.path }.sorted()
    }

    /** The failure of [state]'s completion. */
    private fun refusal(dir: File, state: Class<*>): String =
        assertThrows<IllegalStateException> { complete(dir, state) }.message.orEmpty()

    private companion object {
        const val ANY_GETTER_REMEDY = "where a path is the place of its class's any-getter, Wow's JSON writes the " +
            "any-getter's entries there and no key of the property, and the compiler read the any-getter " +
            "otherwise: declare it with @JsonAnyGetter directly on the property's getter (@get:JsonAnyGetter), or " +
            "directly on a function named as no property, which the compiler reads as Jackson does, and it " +
            "generates no constant for it"
    }
}
