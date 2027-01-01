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

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.CustomInclusionProbe
import me.ahoo.wow.manifest.tools.probe.ProbeValueEquality
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.module.kotlin.readValue
import java.io.File
import java.math.BigDecimal
import java.time.Instant
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/** What the build says of a filter (`@JsonInclude(CUSTOM)`) of a state, an event or a command: lossy, kept or unknown. */
class CustomInclusionProbeTest {
    @TempDir
    lateinit var directory: File

    enum class Role { UNKNOWN, BUYER, SELLER }

    /** Leaves [Role.UNKNOWN] out; internal, as a filter beside its one user is. */
    internal class UnknownRoleFilter {
        override fun equals(other: Any?): Boolean = other == Role.UNKNOWN
        override fun hashCode(): Int = 0
    }

    data class Contact(val name: String, val phone: String) {
        companion object {
            const val KIND = "contact"

            @JvmField
            val ALSO_EMPTY = Contact("", "")
            val EMPTY = Contact("", "")
        }
    }

    /** Leaves [Contact.EMPTY] out. */
    internal class EmptyContactFilter {
        override fun equals(other: Any?): Boolean = other == Contact.EMPTY
        override fun hashCode(): Int = 0
    }

    /** What is left out is the property's default. */
    data class WithContact(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = EmptyContactFilter::class)
        val contact: Contact = Contact.EMPTY,
    )

    /** What is left out is not: its default is another. */
    data class WithOtherContact(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = EmptyContactFilter::class)
        val contact: Contact = Contact("front desk", "1"),
    )

    /** One party is another by its id alone, whatever its role. */
    class Party(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRoleFilter::class)
        val role: Role = Role.UNKNOWN,
    ) {
        override fun equals(other: Any?): Boolean = other is Party && other.id == id
        override fun hashCode(): Int = id.hashCode()
    }

    /** As [Party], whose filter leaves out another role than its default: its `equals` tells no loss. */
    class LossyParty(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRoleFilter::class)
        val role: Role = Role.BUYER,
    ) {
        override fun equals(other: Any?): Boolean = other is LossyParty && other.id == id
        override fun hashCode(): Int = id.hashCode()
    }

    data class WithParty(val party: Party, val others: List<Party>)
    data class WithLossyParty(val party: LossyParty)

    /** A state whose value object holds the role in a `val`, which no sourcing function assigns. */
    class PartyState(val id: String) {
        var party: LossyParty = LossyParty("p")
    }

    /** A grade whose `equals` passes over its note, left out by a filter that goes by it. */
    class Grade(val level: Int, val note: String) {
        override fun equals(other: Any?): Boolean = other is Grade && other.level == level
        override fun hashCode(): Int = level
    }

    internal class LowestGradeFilter {
        override fun equals(other: Any?): Boolean = other == Grade(0, "")
        override fun hashCode(): Int = 0
    }

    data class Graded(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = LowestGradeFilter::class)
        val grade: Grade = Grade(0, ""),
    )

    /** Nothing stands for the role the JSON has not. */
    data class RequiredRole(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRoleFilter::class)
        val role: Role,
    )

    /** No valueFilter class: Jackson's BeanPropertyWriter omits nothing (writes null as null). */
    data class NullUnfiltered(
        @get:JsonInclude(JsonInclude.Include.CUSTOM)
        val note: String? = "a note",
    )

    /** Leaves null out when used as a valueFilter. */
    internal class NullFilter {
        override fun equals(other: Any?): Boolean = other == null
        override fun hashCode(): Int = 0
    }

    /** Filter omits null while constructor default is non-null. */
    data class NullFilteredOut(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NullFilter::class)
        val note: String? = "a note",
    )

    /** No contentFilter class: Jackson's MapSerializer omits null entries. */
    data class NullEntryLeftOut(
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM)
        val notes: Map<String, String?> = emptyMap(),
    )

    internal class NoneTextFilter {
        override fun equals(other: Any?): Boolean = other == "none"
        override fun hashCode(): Int = 0
    }

    /** A filter of one text, which no value the build makes is. */
    data class NamedNone(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneTextFilter::class)
        val label: String = "some",
    )

    data class Entries(
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = UnknownRoleFilter::class)
        val roles: Map<String, Role> = emptyMap(),
    )

    internal class FailingFilter {
        override fun equals(other: Any?): Boolean = if (other == null) false else error("not one of mine")
        override fun hashCode(): Int = 0
    }

    data class Failing(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = FailingFilter::class)
        val label: String = "",
    )

    /** Takes no value the build makes of its code. */
    data class Strict(
        val code: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRoleFilter::class)
        val role: Role = Role.BUYER,
    ) {
        init {
            require(code.startsWith("A-")) { "a code starts with A-" }
        }
    }

    /** Written in a command's body alone. */
    data class HiddenRole(
        val id: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRoleFilter::class)
        val role: Role = Role.BUYER,
    )

    class PlainState(val id: String)

    private val warnings = mutableListOf<String>()

    private fun complete(
        state: Class<*> = PlainState::class.java,
        event: Class<*>? = null,
        command: Class<*>? = null,
    ) {
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    "trade",
                    aggregates = listOf(
                        AggregateManifest(
                            "deal",
                            state = StateManifest(schemaRef(state.name)),
                            commands = listOfNotNull(command).map {
                                CommandManifest("Do", schema = schemaRef(it.name))
                            },
                            events = listOfNotNull(event).map { EventManifest("Done", schema = schemaRef(it.name)) },
                        ),
                    ),
                ),
            ),
        )
        val input = File(directory, "fragment.json").also { ManifestJson.write(fragment, it) }
        ManifestTools.completeFragment(input, File(directory, "completed.json"), emptyMap(), Consumer(warnings::add))
    }

    private fun refusal(build: () -> Unit): String =
        assertThrows<IllegalStateException> { build() }.message.orEmpty()

    /** Asserts that [type] is refused as a state, an event and a command, naming [place], and [said] of it. */
    private fun assertRefused(type: Class<*>, place: String, said: String) {
        listOf({ complete(state = type) }, { complete(event = type) }, { complete(command = type) }).forEach { build ->
            refusal(build).assert().describedAs(type.simpleName).contains(
                "@JsonInclude(CUSTOM) filters that leave out a value the class does not give back",
                place,
                said,
            )
        }
    }

    private fun assertAccepted(type: Class<*>) {
        complete(state = type)
        complete(event = type)
        complete(command = type)
        warnings.filter { "filter" in it }.assert().describedAs(type.simpleName).isEmpty()
    }

    private inline fun <reified T : Any> readBack(value: T): T =
        StateJson.mapper.readValue<T>(StateJson.mapper.writeValueAsString(value))

    @Test
    fun `a filter that leaves out the sentinel the property defaults to should be accepted`() {
        assertAccepted(WithContact::class.java)
        readBack(WithContact("a")).assert().isEqualTo(WithContact("a"))
        StateJson.mapper.writeValueAsString(WithContact("a")).assert().doesNotContain("contact")
        val other = WithContact("a", Contact("b", "2"))
        readBack(other).assert().isEqualTo(other)
    }

    @Test
    fun `a filter that leaves out the default role should be accepted, whatever its owner's equals passes over`() {
        assertAccepted(WithParty::class.java)
        Role.entries.forEach { readBack(Party("p", it)).role.assert().isEqualTo(it) }
    }

    @Test
    fun `a filter that leaves out a constant other than the default should be refused`() {
        readBack(WithOtherContact("a", Contact.EMPTY)).contact.assert().isNotEqualTo(Contact.EMPTY)
        assertRefused(
            WithOtherContact::class.java,
            "${WithOtherContact::class.java.name}#contact",
            EmptyContactFilter::class.java.name,
        )
        refusal { complete(event = WithOtherContact::class.java) }.assert()
            .doesNotContain("EMPTY", "ALSO_EMPTY", "front desk")
    }

    @Test
    fun `a loss its owner's equals passes over should be refused`() {
        val lost = LossyParty("p", Role.UNKNOWN)
        readBack(lost).assert().isEqualTo(lost)
        readBack(lost).role.assert().isEqualTo(Role.BUYER)
        assertRefused(
            WithLossyParty::class.java,
            "${LossyParty::class.java.name}#role",
            UnknownRoleFilter::class.java.name,
        )
        refusal { complete(event = WithLossyParty::class.java) }.assert()
            .doesNotContain("UNKNOWN", "BUYER")
    }

    @Test
    fun `a val of a value object that a state holds should be asked as well`() {
        refusal { complete(state = PartyState::class.java) }.assert().contains("${LossyParty::class.java.name}#role")
    }

    @Test
    fun `a loss the value's own equals passes over should be refused`() {
        val lost = Graded(Grade(0, "seen"))
        readBack(lost).assert().isEqualTo(lost)
        readBack(lost).grade.note.assert().isEqualTo("")
        assertRefused(
            Graded::class.java,
            "${Graded::class.java.name}#grade",
            LowestGradeFilter::class.java.name,
        )
    }

    @Test
    fun `a value left out of a class that requires it, and a null a filter or content mark leaves out, should be refused`() {
        assertRefused(
            RequiredRole::class.java,
            "${RequiredRole::class.java.name}#role",
            "the class does not read without it",
        )
        // Value-level CUSTOM without a valueFilter omits nothing in Jackson 3: null survives round trip.
        readBack(NullUnfiltered(null)).note.assert().isNull()
        complete(event = NullUnfiltered::class.java)
        // Value-level CUSTOM with a filter omitting null loses null against a non-null default.
        readBack(NullFilteredOut(null)).note.assert().isEqualTo("a note")
        assertRefused(NullFilteredOut::class.java, "${NullFilteredOut::class.java.name}#note", "it leaves out null")
        // Content-level CUSTOM without a contentFilter omits null map entries in Jackson 3.
        readBack(NullEntryLeftOut(mapOf("a" to null))).notes.assert().isEmpty()
        assertRefused(
            NullEntryLeftOut::class.java,
            "${NullEntryLeftOut::class.java.name}#notes",
            "contentFilter none, which leaves out null",
        )
    }

    @Test
    fun `an entry a content filter leaves out should be refused`() {
        readBack(Entries(mapOf("a" to Role.UNKNOWN))).roles.assert().isEmpty()
        assertRefused(
            Entries::class.java,
            "${Entries::class.java.name}#roles",
            "contentFilter ${UnknownRoleFilter::class.java.name}",
        )
    }

    @Test
    fun `a filter that fails on a value should be refused`() {
        val message = refusal {
            CustomInclusionProbe.refuse(listOf(Failing::class.java), emptyList(), WrittenModels(), warnings::add)
        }
        message.assert().contains("${Failing::class.java.name}#label", "its equals fails on")
    }

    @Test
    fun `a write-only role should be asked of a command, whose own body alone writes it`() {
        refusal { complete(command = HiddenRole::class.java) }.assert().contains("${HiddenRole::class.java.name}#role")
        CustomInclusionProbe.refuse(listOf(HiddenRole::class.java), emptyList(), WrittenModels(), {})
    }

    @Test
    fun `a filter nothing could be seen of should be told to the build, which goes on`() {
        complete(event = NamedNone::class.java)
        warnings.single { "${NamedNone::class.java.name}#label" in it }.assert()
            .contains("leaves out none of the values the build can make")
        complete(event = Strict::class.java)
        warnings.single { "${Strict::class.java.name}#role" in it }.assert()
            .contains("could not make an instance of ${Strict::class.java.name}")
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Choice {
        @JsonTypeName("empty")
        data object None : Choice

        @JsonTypeName("named")
        data class Named(val text: String) : Choice
    }

    internal class NoneChoiceFilter {
        override fun equals(other: Any?): Boolean = other == Choice.None
        override fun hashCode(): Int = 0
    }

    data class LossyChoice(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = NoneChoiceFilter::class)
        val choice: Choice = Choice.Named("fallback"),
    )

    class NodeLink(val id: String) {
        var next: NodeLink? = null
        val cached: String by lazy { id }
    }

    @Test
    fun `a sealed subtype filter that leaves out an object branch against another default should be refused`() {
        assertRefused(
            LossyChoice::class.java,
            "${LossyChoice::class.java.name}#choice",
            NoneChoiceFilter::class.java.name,
        )
    }

    data class ScalarContentFilter(
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = UnknownRoleFilter::class)
        val label: String = "a",
    )

    class AlwaysFailsRead(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRoleFilter::class)
        val role: Role = Role.UNKNOWN,
    ) {
        @get:JsonProperty("tag")
        val tag: String get() = "x"

        @Suppress("UnusedParameter")
        @com.fasterxml.jackson.annotation.JsonSetter("tag")
        fun rejectTag(value: String): Unit = error("cannot read")
    }

    @JvmInline
    value class InlineRole(val value: Role)

    data class WithInlineRole(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRoleFilter::class)
        val role: InlineRole = InlineRole(Role.BUYER),
    )

    internal class ZeroIntFilter {
        override fun equals(other: Any?): Boolean = other == 0
        override fun hashCode(): Int = 0
    }

    data class LossyPrimitive(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = ZeroIntFilter::class)
        val count: Int = 1,
    )

    @Test
    fun `scalar content filter, unreadable class, primitive filter, and inline value class should behave cleanly`() {
        val localWarnings = mutableListOf<String>()
        CustomInclusionProbe.refuse(
            listOf(
                ScalarContentFilter::class.java,
                AlwaysFailsRead::class.java,
            ),
            emptyList(),
            WrittenModels(),
            localWarnings::add,
        )
        localWarnings.any { "leaves out none of the values the build can make" in it }.assert().isTrue()
        localWarnings.any { "reads back no instance the build makes of its class" in it }.assert().isTrue()
        refusal {
            CustomInclusionProbe.refuse(listOf(WithInlineRole::class.java), emptyList(), WrittenModels(), {})
        }.assert().contains("${WithInlineRole::class.java.name}#role")
        refusal {
            CustomInclusionProbe.refuse(listOf(LossyPrimitive::class.java), emptyList(), WrittenModels(), {})
        }.assert().contains("${LossyPrimitive::class.java.name}#count")
    }

    class CustomReadRoleDeserializer : tools.jackson.databind.ValueDeserializer<CustomReadCommand>() {
        override fun deserialize(
            p: tools.jackson.core.JsonParser,
            ctxt: tools.jackson.databind.DeserializationContext,
        ): CustomReadCommand {
            val tree = ctxt.readTree(p)
            val role = tree.get("role")?.asString()?.let(Role::valueOf) ?: Role.BUYER
            return CustomReadCommand(tree.get("id").asString(), role)
        }
    }

    @tools.jackson.databind.annotation.JsonDeserialize(using = CustomReadRoleDeserializer::class)
    data class CustomReadCommand(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRoleFilter::class)
        val role: Role = Role.BUYER,
    )

    class UnwritableOnOmitted(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = UnknownRoleFilter::class)
        val role: Role = Role.BUYER,
    ) {
        val guard: String
            get() = if (role == Role.UNKNOWN) error("cannot write omitted trial") else "ok"
    }

    @Test
    fun `custom class-level reader should be probed and unwritable omitted trials should warn`() {
        refusal {
            CustomInclusionProbe.refuse(emptyList(), listOf(CustomReadCommand::class.java), WrittenModels(), {})
        }.assert().contains("${CustomReadCommand::class.java.name}#role", UnknownRoleFilter::class.java.name)
            .doesNotContain("UNKNOWN", "BUYER")

        val localWarnings = mutableListOf<String>()
        CustomInclusionProbe.refuse(
            listOf(UnwritableOnOmitted::class.java),
            emptyList(),
            WrittenModels(),
            localWarnings::add,
        )
        localWarnings.single { "${UnwritableOnOmitted::class.java.name}#role" in it }.assert()
            .contains("could not write an instance holding a value the filter leaves out")
    }

    @Test
    fun `values should be held equal by their fields alone`() {
        fun equal(actual: Any?, expected: Any?) = ProbeValueEquality.heldEqual(actual, expected)
        equal(null, Grade(1, "a")).assert().isFalse()
        equal(Grade(1, "a"), null).assert().isFalse()
        equal(BigDecimal("1.00"), "1.00").assert().isFalse()
        equal(mapOf("k" to 1), "not-a-map").assert().isFalse()
        equal(setOf(1), "not-a-set").assert().isFalse()
        equal(Grade(1, "a"), Contact("a", "1")).assert().isFalse()
        equal(Grade(1, "a"), Grade(1, "b")).assert().isFalse()
        equal(NodeLink("a"), NodeLink("b")).assert().isFalse()
        equal(listOf(Grade(1, "a")), listOf(Grade(1, "a"))).assert().isTrue()
        equal(listOf(Grade(1, "a")), listOf(Grade(1, "a"), Grade(2, "b"))).assert().isFalse()
        equal(listOf(Grade(1, "a")), "not-a-list").assert().isFalse()
        equal(mapOf("k" to Grade(1, "a")), mapOf("k" to Grade(1, "a"))).assert().isTrue()
        equal(mapOf("k" to Grade(1, "a")), mapOf("k" to Grade(1, "b"))).assert().isFalse()
        equal(mapOf("k" to Grade(1, "a")), mapOf("other" to Grade(1, "a"))).assert().isFalse()
        equal(mapOf("k" to Grade(1, "a")), emptyMap<String, Grade>()).assert().isFalse()
        equal(
            setOf(Contact("a", "1"), Contact("b", "2")),
            setOf(Contact("b", "2"), Contact("a", "1")),
        ).assert().isTrue()
        equal(setOf(Contact("a", "1")), setOf(Contact("a", "1"), Contact("b", "2"))).assert().isFalse()
        equal(setOf(Contact("a", "1")), setOf(Contact("b", "2"))).assert().isFalse()
        equal(arrayOf(Grade(1, "a")), arrayOf(Grade(1, "b"))).assert().isFalse()
        equal(Optional.of(Grade(1, "a")), Optional.of(Grade(1, "a"))).assert().isTrue()
        equal(Optional.of(Grade(1, "a")), Optional.of(Grade(1, "b"))).assert().isFalse()
        equal(AtomicReference(Grade(1, "a")), AtomicReference(Grade(1, "a"))).assert().isTrue()
        equal(AtomicReference(Grade(1, "a")), AtomicReference(Grade(1, "b"))).assert().isFalse()
        equal(BigDecimal("0.00"), BigDecimal.ZERO).assert().isTrue()
        equal(BigDecimal("1.00"), BigDecimal("2.00")).assert().isFalse()
        equal(Instant.EPOCH, Instant.EPOCH).assert().isTrue()
        equal(Role.BUYER, Role.SELLER).assert().isFalse()
        equal("a" to Grade(1, "a"), "a" to Grade(1, "b")).assert().isFalse()
        val left = NodeLink("a").apply { next = this }
        val right = NodeLink("a").apply { next = this }
        left.cached.assert().isEqualTo("a")
        equal(left, right).assert().isTrue()
    }
}
