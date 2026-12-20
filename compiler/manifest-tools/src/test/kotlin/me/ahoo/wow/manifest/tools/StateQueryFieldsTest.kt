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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SnapshotProperties
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.codegen.StateFields
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

// The shapes of the compiler's QueryPropertiesJacksonTest, whose constants hold the paths these schemas hold.
@Target(
    AnnotationTarget.PROPERTY_GETTER,
    AnnotationTarget.FIELD,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.ANNOTATION_CLASS,
)
@Retention(AnnotationRetention.RUNTIME)
@JacksonAnnotationsInside
@JsonIgnore
annotation class JacksonHidden

@Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@JacksonAnnotationsInside
@JacksonHidden
annotation class JacksonConcealed

@Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@JacksonAnnotationsInside
@JsonInclude(JsonInclude.Include.NON_NULL)
annotation class JacksonLenient

interface JacksonCoded {
    @get:JsonIgnore
    val code: String
}

open class JacksonNoted(@JsonIgnore open val note: String)

// The members Wow's JSON leaves out are vals: a var it leaves out is in no snapshot, which the build refuses (#9181).
@JsonIgnoreProperties("draft")
open class JacksonDrafted {
    val draft: String = "d"
}

class JacksonSetterState(val id: String) {
    @set:JsonIgnore
    var secret: String = "s"
    var seen: Int = 0
}

class JacksonBundleState(val id: String) {
    @get:JacksonHidden
    val code: String = "c"
    var seen: Int = 0
}

class JacksonInheritedState(val id: String) : JacksonCoded {
    override val code: String = "c"
    var seen: Int = 0
}

class JacksonSetBackState(val id: String) : JacksonCoded {
    @get:JsonIgnore(false)
    override val code: String = "c"
    var seen: Int = 0
}

class JacksonAnewState(val id: String) : JacksonNoted("n") {
    override val note: String = "n"
    var seen: Int = 0
}

class JacksonDraftedState(val id: String) : JacksonDrafted() {
    var seen: Int = 0
}

class JacksonNestedState(val id: String) {
    @get:JacksonConcealed
    val code: String = "c"
    var seen: Int = 0
}

class JacksonLenientState(val id: String) {
    @get:JacksonLenient
    var maybe: String? = null
}

class JacksonShownState(val id: String) {
    @set:JsonIgnore
    @get:JsonProperty("shown")
    var hidden: String = "h"
}

class JacksonAnyGetterState(val id: String) {
    @get:JsonAnyGetter
    val extras: Map<String, Int> = mapOf("count" to 1)
    var seen: Int = 0

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

class JacksonAnyFieldState(val id: String) {
    @JsonAnyGetter
    @JsonAnySetter
    val extras: MutableMap<String, Any?> = linkedMapOf()
    var seen: Int = 0
}

class JacksonDisabledAnyState(val id: String) {
    @get:JsonAnyGetter(enabled = false)
    val extras: Map<String, Int> = mapOf("count" to 1)
}

class JacksonNamedAnyState(val id: String) {
    val seen: Int = 0

    @JsonAnyGetter
    fun seen(): Map<String, Any?> = mapOf("count" to 1)

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

// A state and the constants the compiler would have generated for it by a reading that lets a field's mark through.
class LeakyState(val id: String) {
    @field:JsonIgnore
    val secret: String = "s"
    var seen: Int = 0
}

object LeakyStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__SECRET: QueryField<String> = QueryField.of("state.secret")
    val STATE__SEEN: QueryField<Int> = QueryField.of("state.seen")
}

// A state whose constants leave a path out: a reading the compiler cannot correct (a mix-in, say) passes.
class ShortState(val id: String) {
    var seen: Int = 0
}

object ShortStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
}

// A state of a module that generated no constants.
class BareState(val id: String) {
    var seen: Int = 0
}

object StateQueryFieldsTestNestedStateProperties : SnapshotProperties() {
    val STATE__SECRET: QueryField<String> = QueryField.of("state.secret")
}

/**
 * The generation holds `<State>Properties`, the compiler's query constants of a state, to its state schema (#7704):
 * a constant whose path the schema does not hold, which every query naming it refuses, fails the fragment's completion;
 * a path with no constant does not.
 */
class StateQueryFieldsTest {
    /** A nested state: its constants are `StateQueryFieldsTestNestedStateProperties`, its simple names joined. */
    class NestedState(val id: String) {
        @field:JsonIgnore
        val secret: String = "s"
    }

    @Test
    fun `the state schema of each shape the compiler reads as Jackson does holds the paths of its constants`() {
        mapOf(
            JacksonBundleState::class.java to listOf("state.id", "state.seen"),
            JacksonInheritedState::class.java to listOf("state.id", "state.seen"),
            JacksonSetBackState::class.java to listOf("state.id", "state.code", "state.seen"),
            JacksonAnewState::class.java to listOf("state.id", "state.note", "state.seen"),
            JacksonDraftedState::class.java to listOf("state.id", "state.seen"),
            JacksonNestedState::class.java to listOf("state.id", "state.seen"),
            JacksonLenientState::class.java to listOf("state.id", "state.maybe"),
            JacksonAnyGetterState::class.java to listOf("state.id", "state.seen"),
            JacksonAnyFieldState::class.java to listOf("state.id", "state.seen"),
            JacksonDisabledAnyState::class.java to listOf("state.id", "state.extras"),
            JacksonNamedAnyState::class.java to listOf("state.id"),
            JavaExtrasByGetter::class.java to listOf("state.sku"),
            // Of AnyGetterSchemasTest: a merged or bundled mark, and a renamed property.
            JacksonInterfaceAnyState::class.java to listOf("state.id"),
            JacksonBundledAnyState::class.java to listOf("state.id"),
            JacksonNestedBundleAnyState::class.java to listOf("state.id"),
            JacksonRenamedFieldAnyState::class.java to listOf("state.id", "state.more"),
            JacksonNamedFieldAnyState::class.java to listOf("state.id", "state.extra_fields"),
            JacksonRenamedGetterAnyState::class.java to listOf("state.id"),
            JavaAnyGetterOverride::class.java to listOf("state.sku"),
        ).forEach { (state, paths) ->
            val introspector = SchemaIntrospector(javaClass.classLoader)
            val completed = introspector.complete(SchemaIntrospectorFixtures.stateFragment(state))
            StateFields.of(completed.contexts.single().aggregates.single().state.schema, completed.defs).map { it.path }
                .assert().describedAs(state.name).containsExactlyInAnyOrderElementsOf(paths)
        }
    }

    @Test
    fun `a shape whose setter Jackson ignores leaves a var no snapshot holds, and the state is refused`() {
        // A setter's mark needs a var; its constants are :compiler's QueryPropertiesJacksonTest's (#9181).
        listOf(JacksonSetterState::class.java to "secret", JacksonShownState::class.java to "hidden")
            .forEach { (state, member) ->
                assertThrows<IllegalStateException> {
                    SchemaIntrospector(javaClass.classLoader).complete(SchemaIntrospectorFixtures.stateFragment(state))
                }.message.assert().describedAs(state.name)
                    .contains(
                        "States whose classes hold a value a sourcing function can assign",
                        "${state.name}#$member",
                    )
            }
    }

    @Test
    fun `a constant whose path the state schema does not hold fails the completion, naming the state and the remedy`(
        @TempDir dir: File,
    ) {
        val refused = assertThrows<IllegalStateException> { complete(dir, LeakyState::class.java) }
        val leaky = LeakyState::class.java.name
        // Jackson writes no such property: marking it changes nothing written, nor read, as it reads none either.
        refused.message.assert().isEqualTo(
            "Query fields of states that name paths their state's schema does not hold: " +
                "$leaky: LeakyStateProperties.STATE__SECRET names state.secret, a property Wow's JSON does not " +
                "write. Jackson writes no such path, so every query naming the constant is refused: mark $leaky's " +
                "property secret @JsonIgnore where the compiler reads the mark, on the property or its getter, " +
                "which changes nothing Wow's JSON writes or reads, as it reads none either, or end the paths at " +
                "$leaky with wow { queryLeaves.add(\"$leaky\") }, which leaves the state no constant of its own " +
                "and changes nothing Wow's JSON writes or reads.",
        )
        assertThrows<IllegalStateException> { complete(dir, NestedState::class.java) }.message.assert()
            .contains("${NestedState::class.java.name}: StateQueryFieldsTestNestedStateProperties.STATE__SECRET")
        // A state of the default package: its constants beside it.
        assertThrows<IllegalStateException> { complete(dir, Class.forName("DefaultPackageState")) }.message.assert()
            .contains("DefaultPackageState: DefaultPackageStateProperties.STATE__GONE names state.gone")
    }

    @Test
    fun `a path with no constant, or a state with no constants at all, passes`(@TempDir dir: File) {
        complete(dir, ShortState::class.java).contexts.single().aggregates.single().state.schema
            .assert().isEqualTo(Manifest.schemaRef("shop.plan"))
        complete(dir, BareState::class.java)
    }

    /** [state]'s fragment, completed as the plugin's worker completes it, read back. */
    private fun complete(dir: File, state: Class<*>): Manifest {
        val fragment = File(dir, "fragment.json")
        val output = File(dir, "completed.json")
        ManifestJson.write(SchemaIntrospectorFixtures.stateFragment(state), fragment)
        ManifestTools.completeFragment(fragment, output, emptyMap())
        return ManifestJson.read(output)
    }
}
