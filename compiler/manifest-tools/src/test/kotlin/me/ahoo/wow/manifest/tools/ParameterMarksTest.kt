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
import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.constraints.NotNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A Jackson annotation on the constructor parameter of a property whose type is a value class (#7681): Kotlin compiles
 * such a constructor into a private one, which Jackson reads, and a synthetic one, on whose parameter it puts a
 * `@param:` annotation alone, so the mark is lost: a write-only value is written, a renamed property keeps its name.
 * The Manifest's generation refuses it wherever a command, an event, a state or a response reaches the class, and the
 * ways out it names are honoured.
 */
class ParameterMarksTest {
    @JvmInline
    value class Pin(val digits: String)

    data class Account(val balance: Int)

    /** The write-only mark on the constructor's parameter alone (#7681's finding). */
    data class ParamWriteOnly(@param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: Pin)

    /** A rename on the parameter alone: written as `pin`, and `{"code":…}` refused. */
    data class ParamRenamed(@param:JsonProperty("code") val pin: Pin)

    /** A bundle of Jackson's marks. */
    @Target(AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
    @Retention(AnnotationRetention.RUNTIME)
    @JacksonAnnotationsInside
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    annotation class Secret

    /** The bundle on the parameter alone. */
    data class ParamBundled(@param:Secret val pin: Pin)

    /** A value that holds one, which the payload reaches. */
    data class Holder(val pinned: ParamWriteOnly)

    /** The mark with no use-site target, which Kotlin puts on the parameter and the field. */
    data class DefaultTarget(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: Pin)

    /** The mark on the field. */
    data class FieldMarked(@field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: Pin)

    /** The mark on the getter. */
    data class GetterMarked(@get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: Pin)

    /** Two value classes, the second's parameter marked alone: named by its own name. */
    data class TwoPins(val first: Pin, @param:JsonProperty("code") val second: Pin)

    /** A mark that is not Jackson's on the parameter alone: Jackson asks nothing of it. */
    data class ValidatedPin(@param:NotNull val pin: Pin)

    /** A `String`'s parameter, whose constructor Jackson reads with its marks. */
    data class StringParam(@param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String)

    private fun reserve(type: Class<*>) = CommandManifest("Reserve", schema = schemaRef(type.name))

    private fun reserved(type: Class<*>) = EventManifest("Reserved", schema = schemaRef(type.name))

    private fun fragment(command: Class<*>? = null, event: Class<*>? = null, state: Class<*> = Account::class.java) =
        Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "stock",
                            state = StateManifest(schemaRef(state.name)),
                            commands = listOfNotNull(command).map(::reserve),
                            events = listOfNotNull(event).map(::reserved),
                        ),
                    ),
                ),
            ),
        )

    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader).complete(fragment)

    private fun refusal(fragment: Manifest): String =
        assertThrows<IllegalStateException> { complete(fragment) }.message.orEmpty()

    private fun line(type: Class<*>, annotation: String) =
        "${type.name}: its constructor's parameter pin, @$annotation"

    @Test
    fun `a Jackson annotation on a value class's constructor parameter alone should fail the generation`() {
        listOf(
            ParamWriteOnly::class.java to "JsonProperty",
            ParamRenamed::class.java to "JsonProperty",
            ParamBundled::class.java to "Secret",
        ).forEach { (type, annotation) ->
            refusal(fragment(command = type)).assert().describedAs(type.name).contains(
                "Classes whose constructor parameters carry a Jackson annotation Jackson does not read",
                line(type, annotation),
                "Write the annotation with no use-site target, which Kotlin puts on the field too, or with @field: or " +
                    "@get:",
            )
        }
    }

    @Test
    fun `the parameter named should be the one the annotation is on, and a mark not Jackson's should pass`() {
        refusal(fragment(command = TwoPins::class.java)).assert()
            .contains("${TwoPins::class.java.name}: its constructor's parameter second, @JsonProperty")
            .doesNotContain("parameter first")
        SchemaIntrospectorFixtures.defOf(
            complete(fragment(command = ValidatedPin::class.java)),
            ValidatedPin::class.java
        )
            .assert().isNotEmpty()
    }

    @Test
    fun `it should be refused wherever a command, an event, a state or a value reaches the class`() {
        val expected = line(ParamWriteOnly::class.java, "JsonProperty")
        refusal(fragment(event = ParamWriteOnly::class.java)).assert().contains(expected)
        refusal(fragment(state = ParamWriteOnly::class.java)).assert().contains(expected)
        refusal(fragment(command = Holder::class.java)).assert().contains(expected)
    }

    @Test
    fun `the ways out it names should pass the generation and be honoured, the value not written`() {
        listOf(
            DefaultTarget(Pin("7777")),
            FieldMarked(Pin("7777")),
            GetterMarked(Pin("7777")),
            StringParam("7777"),
        ).forEach { value ->
            val type = value.javaClass
            SchemaIntrospectorFixtures.defOf(complete(fragment(command = type)), type).assert()
                .describedAs(type.name).isNotEmpty()
            WowJson.mapper.writeValueAsString(value).assert().describedAs(type.name).isEqualTo("{}")
        }
    }

    @Test
    fun `without the check the mark is lost, the value written and a rename unread`() {
        // Why the generation refuses it: Wow's JSON reads the private constructor, whose parameter carries nothing.
        WowJson.mapper.writeValueAsString(ParamWriteOnly(Pin("7777"))).assert().isEqualTo("""{"pin":"7777"}""")
        WowJson.mapper.writeValueAsString(ParamRenamed(Pin("7777"))).assert().isEqualTo("""{"pin":"7777"}""")
    }
}
