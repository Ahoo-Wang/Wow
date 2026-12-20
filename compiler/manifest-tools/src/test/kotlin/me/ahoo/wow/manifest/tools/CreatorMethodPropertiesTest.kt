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
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Method-backed properties that Jackson reads back — Kotlin closed ranges via `jackson-module-kotlin`'s
 * `ClosedRangeMixin`, custom `@JsonCreator` constructors/factories, and getter/setter pairs — are not marked
 * `readOnly`, while true computed getters stay `readOnly: true` (#8048).
 */
class CreatorMethodPropertiesTest {
    data class DeliveryTime(
        val type: String,
        val deliveryCycle: IntRange,
    )

    data class RangeHolder(
        val ints: IntRange,
        val longs: LongRange,
        val chars: CharRange,
        val delivery: DeliveryTime,
    )

    /** A class whose getter-only properties are read back through a `@JsonCreator` factory, one with a default. */
    class FactoryWindow private constructor(
        private val low: Int,
        private val high: Int,
        private val tag: String?,
    ) {
        val start: Int get() = low

        @get:JsonProperty("end")
        val finish: Int get() = high

        val label: String? get() = tag

        /** True computed getter: written on output, never read back. */
        val span: Int get() = high - low

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(
                @JsonProperty("start") start: Int,
                @JsonProperty("end") end: Int = 10,
                @JsonProperty("label") label: String? = null,
            ): FactoryWindow = FactoryWindow(start, end, label)
        }
    }

    data class FactoryWindowHolder(val window: FactoryWindow)

    /** A getter/setter pair with no matching backing field: read back via its setter, optional on input. */
    class SetterBacked {
        @JsonIgnore
        private var raw: String = ""

        var note: String
            get() = raw
            set(value) {
                raw = value
            }

        val length: Int get() = raw.length
    }

    data class SetterBackedHolder(val item: SetterBacked)

    /** A setter-backed getter ignored for deserialization (`allowGetters = true`) stays read-only. */
    @JsonIgnoreProperties(value = ["note"], allowGetters = true)
    class GetterOnlyIgnored {
        @JsonIgnore
        private var raw: String = ""

        var note: String
            get() = raw
            set(value) {
                raw = value
            }
    }

    data class GetterOnlyIgnoredHolder(val item: GetterOnlyIgnored)

    private fun complete(state: Class<*>) =
        SchemaIntrospector(javaClass.classLoader).complete(stateFragment(state))

    @Test
    fun `Kotlin closed ranges describe start and end as required and not readOnly, matching WowJson`() {
        val completed = complete(RangeHolder::class.java)

        // Wire check: WowJson writes {"start":1,"end":5}, reads it back, and rejects {}.
        val json = WowJson.mapper.writeValueAsString(1..5)
        json.assert().isEqualTo("""{"start":1,"end":5}""")
        WowJson.mapper.readValue(json, IntRange::class.java).assert().isEqualTo(1..5)
        assertThrows<Exception> { WowJson.mapper.readValue("{}", IntRange::class.java) }

        val intRange = defOf(completed, IntRange::class.java)
        val intProps = intRange["properties"] as Map<*, *>
        intProps.keys.assert().containsExactlyInAnyOrder("start", "end")
        (intProps["start"] as Map<*, *>).containsKey("readOnly").assert().isFalse()
        (intProps["end"] as Map<*, *>).containsKey("readOnly").assert().isFalse()
        (intRange["required"] as List<*>).assert().containsExactlyInAnyOrder("start", "end")

        val longRange = Polymorphs.property(completed.defs, RangeHolder::class.java, "longs")
        val longProps = longRange["properties"] as Map<*, *>
        longProps.keys.assert().containsExactlyInAnyOrder("start", "end")
        (longProps["start"] as Map<*, *>).containsKey("readOnly").assert().isFalse()
        (longProps["end"] as Map<*, *>).containsKey("readOnly").assert().isFalse()
        (longRange["required"] as List<*>).assert().containsExactlyInAnyOrder("start", "end")

        val charRange = Polymorphs.property(completed.defs, RangeHolder::class.java, "chars")
        val charProps = charRange["properties"] as Map<*, *>
        charProps.keys.assert().containsExactlyInAnyOrder("start", "end")
        (charProps["start"] as Map<*, *>).containsKey("readOnly").assert().isFalse()
        (charProps["end"] as Map<*, *>).containsKey("readOnly").assert().isFalse()
        (charRange["required"] as List<*>).assert().containsExactlyInAnyOrder("start", "end")
    }

    @Test
    fun `custom JsonCreator method properties drop readOnly and follow creator requiredness while computed getters stay readOnly`() {
        val completed = complete(FactoryWindowHolder::class.java)

        // Wire check: start is required, end defaults to 10, label defaults to null, span is computed.
        val read = WowJson.mapper.readValue("""{"start":2}""", FactoryWindow::class.java)
        read.start.assert().isEqualTo(2)
        read.finish.assert().isEqualTo(10)
        read.span.assert().isEqualTo(8)
        assertThrows<Exception> { WowJson.mapper.readValue("""{"end":5}""", FactoryWindow::class.java) }

        val window = Polymorphs.property(completed.defs, FactoryWindowHolder::class.java, "window")
        val props = window["properties"] as Map<*, *>
        (props["start"] as Map<*, *>).containsKey("readOnly").assert().isFalse()
        (props["end"] as Map<*, *>).containsKey("readOnly").assert().isFalse()
        (props["label"] as Map<*, *>).containsKey("readOnly").assert().isFalse()
        (props["span"] as Map<*, *>)["readOnly"].assert().isEqualTo(true)
        (window["required"] as List<*>).assert().containsExactlyInAnyOrder("start", "span")
    }

    @Test
    fun `setter-backed method properties are writable and optional unless deserialization ignores them`() {
        val setterCompleted = complete(SetterBackedHolder::class.java)
        val read = WowJson.mapper.readValue("""{"note":"hi"}""", SetterBacked::class.java)
        read.note.assert().isEqualTo("hi")
        WowJson.mapper.readValue("""{}""", SetterBacked::class.java).note.assert().isEqualTo("")

        val setterDef = Polymorphs.property(setterCompleted.defs, SetterBackedHolder::class.java, "item")
        val setterProps = setterDef["properties"] as Map<*, *>
        (setterProps["note"] as Map<*, *>).containsKey("readOnly").assert().isFalse()
        (setterProps["length"] as Map<*, *>)["readOnly"].assert().isEqualTo(true)
        (setterDef["required"] as List<*>).assert().containsExactly("length")

        // A command: the ignored member is refused on states (#9181) and events (#9188).
        val ignoredCompleted = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.commandFragment(GetterOnlyIgnoredHolder::class.java))
        val ignoredDef = Polymorphs.property(ignoredCompleted.defs, GetterOnlyIgnoredHolder::class.java, "item")
        val ignoredProps = ignoredDef["properties"] as Map<*, *>
        (ignoredProps["note"] as Map<*, *>)["readOnly"].assert().isEqualTo(true)
        (ignoredDef["required"] as List<*>).assert().containsExactly("note")
    }
}
