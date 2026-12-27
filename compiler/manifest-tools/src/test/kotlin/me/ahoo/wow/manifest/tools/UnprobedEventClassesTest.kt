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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize

@Sensitive(level = SensitivityLevel.DISPLAY)
data class GivenDisplayText
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val text: String)

@Sensitive(level = SensitivityLevel.CONFIDENTIAL)
data class GivenConfidentialText
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@get:JsonValue val text: String)

/**
 * A Java class whose members are given at construction is probed by its own constructor, so the build is told of it
 * only where that decides nothing (#10389): not for being read from no `{}` and having no constructor without
 * arguments, which is how an instance to assign a member of is made.
 */
class UnprobedEventClassesTest {
    @ParameterizedTest
    @ValueSource(
        classes = [
            JavaGivenParts.Parts::class,
            JavaGivenParts.KeptHolder::class,
            JavaGivenParts.RestoredTotal::class,
        ],
    )
    fun `a Java class its own constructor builds for the probes is told nothing`(type: Class<*>) {
        warningsOf(type).assert().isEmpty()
    }

    @Test
    fun `the Java classes told nothing are read from no empty body`() {
        listOf(
            JavaGivenParts.Part::class.java,
            JavaGivenParts.Kept::class.java,
            JavaGivenParts.RestoredTotal::class.java,
        ).forEach { type -> assertThrows<Exception>(type.name) { StateJson.mapper.readValue("{}", type) } }
    }

    @Test
    fun `a Java class with a member no probe could decide on is still told`() {
        mapOf(
            JavaGivenParts.CodedParts::class.java to JavaGivenParts.CodedPart::class.java,
            JavaGivenParts.CheckedParts::class.java to JavaGivenParts.CheckedPart::class.java,
            JavaGivenParts.CodedKeptHolder::class.java to JavaGivenParts.CodedKept::class.java,
        ).forEach { (event, unprobed) ->
            warningsOf(event).single().assert().describedAs(event.name).startsWith(
                "The build could not probe ${unprobed.name} by a snapshot round trip: it has no constructor the " +
                    "build can call without arguments, and Wow's JSON reads none from {}.",
            )
        }
    }

    class ThrowingBaselineEvent(
        val id: String,
        @field:JsonInclude(JsonInclude.Include.NON_NULL)
        val tag: String?,
    ) {
        val broken: String
            get() = error("boom")
    }

    class CustomEventWithMutableReader : ValueDeserializer<CustomEventWithMutable>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomEventWithMutable {
            val node = ctxt.readTree(p)
            return CustomEventWithMutable(node.get("id").asString()).apply {
                note = node.get("note").asString()
            }
        }
    }

    @JsonDeserialize(using = CustomEventWithMutableReader::class)
    class CustomEventWithMutable(val id: String) {
        var note: String = ""
    }

    @Test
    fun `an event whose built baseline fails to round-trip warns while a custom-read event with a mutable var passes`() {
        val throwingWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), throwingWarnings::add)
            .complete(eventFragment(ThrowingBaselineEvent::class.java))
        throwingWarnings.any { "Wow's JSON could not write the instance the build made of it" in it }.assert().isTrue()

        val customWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), customWarnings::add)
            .complete(eventFragment(CustomEventWithMutable::class.java))
        customWarnings.assert().isEmpty()
    }

    /** What completing a fragment whose state is of [type], then one whose event is, tells the build. */
    private fun warningsOf(type: Class<*>): List<String> {
        val warnings = mutableListOf<String>()
        listOf(stateFragment(type), eventFragment(type)).forEach { fragment ->
            SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), warnings::add).complete(fragment)
        }
        return warnings
    }
}
