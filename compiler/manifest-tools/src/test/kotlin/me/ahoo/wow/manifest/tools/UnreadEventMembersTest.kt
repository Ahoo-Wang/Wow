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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.probe.UnheldEventMembers
import me.ahoo.wow.manifest.tools.probe.WrittenModels
import me.ahoo.wow.manifest.tools.probe.isAnyGetterOf
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** #9839's event: the previous price, which a command function sets, written and never read back. */
data class EvPriceChanged(val sku: String = "", val price: Long = 0) {
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    var previous: Long = 0
}

/** A total given at construction, written and never read back. */
data class EvTotalled(val sku: String = "", @JsonProperty(access = JsonProperty.Access.READ_ONLY) val total: Long = 0)

/** A total given at construction into a final field, written and never read back. */
class EvJvmTotalled(
    val sku: String = "",
    @JvmField @JsonProperty(access = JsonProperty.Access.READ_ONLY) val total: Long = 0,
)

/** Tags an any-getter writes as the event's own properties, which nothing reads back. */
class EvTagged(val sku: String = "") {
    @get:JsonAnyGetter
    var tags: MutableMap<String, String> = mutableMapOf()
}

/** A total computed from what is written, marked read-only so readers of the JSON see it. */
data class EvLine(val qty: Int = 1, val price: Long = 2) {
    @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
    val total: Long get() = qty * price
}

/** A note the class's ignorals write and do not read back. */
@JsonIgnoreProperties(value = ["note"], allowGetters = true)
data class EvNoted(val sku: String = "") {
    var note: String = ""
}

class EvPlainState(val id: String = "")

/**
 * An event's member Wow's JSON writes and never reads back is refused, as a state's is (#9839): marked
 * `@JsonProperty(access = READ_ONLY)`, or an any-getter's map beside no any-setter. The committing node evolves from
 * the event object it decided, every replay from the event read back from the log: each refused shape builds on `main`
 * (as far as this check goes) and the event read back differs from the one written. A read-only computed property,
 * which no field backs, is derived and accepted.
 */
class UnreadEventMembersTest {
    /** An event whose [member] Wow's JSON writes and does not read back, and the [written] event that shows it. */
    class Row(val event: Class<*>, val member: String, val written: () -> Any) {
        override fun toString(): String = "${event.simpleName}#$member"
    }

    @ParameterizedTest
    @MethodSource("refused")
    fun `an event member written and never read back is refused`(row: Row) {
        // What a replay reads back from the log, written again, is not what the committing node evolved from.
        val written = row.written()
        jsonOf(logOf(written)).assert().isNotEqualTo(jsonOf(written))

        UnheldEventMembers.problems("e", row.event, WrittenModels()).map { it.name to it.why.name }
            .assert().containsExactly(row.member to "UNREAD")
    }

    @Test
    fun `an any-getter is a member's by the member's name, a property's of it, or its getter's`() {
        isAnyGetterOf("tags", "tags", emptySet()).assert().isTrue()
        isAnyGetterOf("labels", "tags", setOf("labels")).assert().isTrue()
        isAnyGetterOf("getTags", "tags", emptySet()).assert().isTrue()
        isAnyGetterOf("other", "tags", setOf("labels")).assert().isFalse()
    }

    @Test
    fun `a final field the constructor computes, marked read-only, is refused, as the build cannot tell it from one given`() {
        // A replay computes it again (no loss), but a final field a creator or another constructor fills reads as
        // nothing on a replay, and the check cannot tell the two apart from the class.
        val written = JavaDerivedTotal(3)
        logOf(written).total.assert().isEqualTo(written.total)

        UnheldEventMembers.problems("e", JavaDerivedTotal::class.java, WrittenModels()).map { it.name to it.why.name }
            .assert().containsExactly("total" to "UNREAD")
    }

    @Test
    fun `the refusal names the member and the way out`() {
        val failure = assertThrows<IllegalStateException> { complete(EvPriceChanged::class.java) }

        failure.message.assert().contains(
            "${EvPriceChanged::class.java.name}#previous (written by Wow's JSON and not read back",
            "Have Wow's JSON write it and read it back (remove what ignores it or marks it read-only)",
        )
    }

    @Test
    fun `a read-only computed property, which no field backs, is accepted`() {
        val written = EvLine(qty = 3, price = 4)
        logOf(written).assert().isEqualTo(written)

        UnheldEventMembers.problems("e", EvLine::class.java, WrittenModels()).assert().isEmpty()
        complete(EvLine::class.java)
    }

    @Test
    fun `a member the class's ignorals write and do not read back is a known miss, as the state's static check`() {
        // No mark of its own says it is not read back: only a round trip of an instance would show it.
        val written = EvNoted("a").apply { note = "kept" }
        logOf(written).note.assert().isEqualTo("")

        UnheldEventMembers.problems("e", EvNoted::class.java, WrittenModels()).assert().isEmpty()
    }

    private fun complete(event: Class<*>): Manifest =
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels()).complete(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        name = "shop",
                        aggregates = listOf(
                            AggregateManifest(
                                name = "price",
                                state = StateManifest(schemaRef(EvPlainState::class.java.name)),
                                events = listOf(EventManifest("Changed", schema = schemaRef(event.name))),
                            ),
                        ),
                    ),
                ),
            ),
        )

    companion object {
        private fun jsonOf(event: Any): String = StateJson.mapper.writeValueAsString(event)

        /** The event a replay reads back from the log, where Wow's JSON wrote [event]. */
        private fun <T : Any> logOf(event: T): T =
            StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(event), event.javaClass)

        @JvmStatic
        fun refused(): List<Row> = listOf(
            Row(EvPriceChanged::class.java, "previous") { EvPriceChanged("a", 2).apply { previous = 42 } },
            Row(EvTotalled::class.java, "total") { EvTotalled("a", 5) },
            Row(EvTagged::class.java, "tags") { EvTagged("a").apply { tags["color"] = "red" } },
            Row(JavaReadOnlyNote::class.java, "note") { JavaReadOnlyNote().apply { note("kept") } },
            Row(EvJvmTotalled::class.java, "total") { EvJvmTotalled("a", 5) },
        )
    }
}
