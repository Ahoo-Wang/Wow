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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.commandFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.Optional

/**
 * A member marked `@JsonUnwrapped` is written in one place and read in another where its mark, its kind or a reader or
 * a writer of its own makes the two sides differ, and its value is lost (#10530). Each row holds the build's answer to
 * the round trip of its values themselves: a state's and an event's as Wow's JSON stores them, and a command's as a
 * client sends it and as a node writes it again to send it on.
 */
class UnwrappedPlacesTest {
    /**
     * Payloads of one class, a given value and an absent one where it takes both, of the marked [member]: whether they
     * come back [stored] in a state or an event (null where the Jacksons Wow runs on differ, and the build is held to
     * the one at hand), and whether the class is taken as a [command]. With the schemas of [declared].
     */
    class Row(
        val member: String,
        val values: List<Any>,
        val stored: Boolean?,
        val command: Boolean? = stored,
        val declared: List<String> = emptyList(),
    ) {
        val type: Class<*> = values.first().javaClass

        override fun toString(): String = type.name.substringAfterLast('.')
    }

    private fun refusalOf(fragment: Manifest, declared: List<String> = emptyList()): String? = runCatching {
        SchemaIntrospector(javaClass.classLoader, declared.associateWith { ANY_OBJECT }).complete(fragment)
    }.exceptionOrNull()?.message

    /** Whether [value] is what [read] makes of what [write] writes of it: by its own equality, else by its JSON. */
    private fun comesBack(value: Any, write: (Any) -> String, read: (String) -> Any): Boolean {
        val text = write(value)
        val back = runCatching { read(text) }.getOrNull() ?: return false
        val equality = value.javaClass.getMethod("equals", Any::class.java).declaringClass != Any::class.java
        return if (equality) back == value else write(back) == text
    }

    private fun comesBackStored(value: Any): Boolean = comesBack(
        value,
        StateJson.mapper::writeValueAsString,
        { StateJson.mapper.readValue(it, value.javaClass) },
    )

    private fun comesBackSentOn(value: Any): Boolean =
        comesBack(value, CommandBodyJson::text) { WowJson.mapper.readValue(it, value.javaClass) }

    private fun assertAnswer(fragment: Manifest, row: Row, builds: Boolean) {
        val refusal = refusalOf(fragment, row.declared)
        if (builds) {
            refusal.assert().isNull()
        } else {
            refusal.assert().isNotNull()
                .contains("writes in one place and reads in another", "(${row.member}): written")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a state and an event build when all their values come back, and are refused by name when one does not`(
        row: Row,
    ) {
        val stored = row.values.all(::comesBackStored)
        row.stored?.let { stored.assert().isEqualTo(it) }
        assertAnswer(stateFragment(row.type), row, stored)
        assertAnswer(eventFragment(row.type), row, stored)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a command builds when what a client and a node write of it come back`(row: Row) {
        val command = row.command ?: row.values.all(::comesBackStored)
        // One a client's body, written as its schema says, does not give the value of is refused all the same.
        if (command) row.values.all(::comesBackSentOn).assert().isTrue()
        assertAnswer(commandFragment(row.type), row, command)
    }

    @Test
    fun `the refusal says where it is written, where it is read and the ways out`() {
        refusalOf(eventFragment(UpParameter::class.java)).assert().isNotNull()
            .contains("written under its name")
            .contains("read in its owner's place by the constructor and under its name after it")
            .contains("Under its name: leave the mark off", "a new @Revision with an @Upgrade")
        refusalOf(eventFragment(UpNullableOwnReader::class.java)).assert().isNotNull()
            .contains("written in its owner's place, read nowhere by the constructor and under its name after it")
            .contains("In its owner's place: mark what reads it the same way", "(unwrappingDeserializer)")
        refusalOf(commandFragment(UpInPlaceReader::class.java)).assert().isNotNull()
            .contains("written in its owner's place and, by a node that sends it on, under its name")
            .contains("name that on the value's class")
        refusalOf(eventFragment(UpTwoPrefixes::class.java)).assert().isNotNull()
            .contains("written in its owner's place, each name as a_*")
            .contains("each name as b_*")
    }

    @Test
    fun `one the build cannot see come back is refused, though it would`() {
        // Its constructor takes no value the build could give it.
        comesBackStored(UpUnbuiltParameter("sku-1", UpNote("t"))).assert().isTrue()
        refusalOf(eventFragment(UpUnbuiltParameter::class.java)).assert().isNotNull()
            .contains("(${UpUnbuiltParameter::class.java.name}#note): written under its name")
        // Nothing writes the names its parameter reads, as one that is not marked is refused for.
        comesBackStored(UpPassedWord("s", UpNote("t"))).assert().isTrue()
        refusalOf(eventFragment(UpPassedWord::class.java)).assert().isNotNull()
            .contains("(${UpPassedWord::class.java.name}#note): written by no member of its name")
            .contains("by the names it writes")
    }

    @Test
    fun `a write-only one marked apart is refused in a command where its body is read elsewhere`() {
        comesBackSentOn(UpWriteOnlyField("s", UpHome("a", "b"))).assert().isTrue()
        refusalOf(commandFragment(UpWriteOnlyField::class.java), listOf(UpWriteOnlyField::class.java.name))
            .assert().isNull()
        comesBackSentOn(UpWriteOnlyGetter("s", UpHome("a", "b"))).assert().isFalse()
        refusalOf(commandFragment(UpWriteOnlyGetter::class.java), listOf(UpWriteOnlyGetter::class.java.name))
            .assert().isNotNull().contains("(${UpWriteOnlyGetter::class.java.name}#home): written in its owner's place")
    }

    @Test
    fun `an unwrapped polymorphic member whose non-null value fails to write is refused even with a declared schema`() {
        refusalOf(
            stateFragment(UpHoldsKind::class.java),
            listOf(UpHoldsKind::class.java.name),
        ).assert().isNotNull().contains(
            "Declared types whose JSON Wow's JSON cannot write and read back",
            UpHoldsKind::class.java.name,
        )
    }

    private companion object {
        const val ANY_OBJECT = """{"type":"object"}"""

        fun member(type: Class<*>, name: String) = "${type.name}#$name"

        fun lost(value: Any, name: String, vararg others: Any, holder: Class<*> = value.javaClass) =
            Row(member(holder, name), listOf(value, *others), stored = false)

        /** One the build stops for its schema first, unless one is declared. */
        fun lostDeclared(value: Any, name: String) =
            Row(member(value.javaClass, name), listOf(value), stored = false, declared = listOf(value.javaClass.name))

        fun kept(vararg values: Any, declared: List<Class<*>> = emptyList()) =
            Row("", listOf(*values), stored = true, declared = declared.map { it.name })

        val home = UpHome("a", "b")
        val note = UpNote("t")

        @JvmStatic
        fun rows(): List<Row> = lostByMark() + lostOfAParameter() + lostByKind() + lostByReaderOrWriter() +
            lostInAHierarchy() + keptByMark() + keptByReader() + commandsApart()

        private fun lostByMark(): List<Row> = listOf(
            lost(UpParameter("s", home), "home"),
            lost(UpNullableParameter("s", home), "home", UpNullableParameter("s", null)),
            lost(UpKindParameter("s", UpKind.One("t")), "kind"),
            lost(JavaUnwrappedParameter("s", home), "home"),
            lost(UpTwoPrefixes("s", home), "home"),
            lost(UpOffForParameter("s", home), "home"),
            lost(UpBuiltByName("s", home), "home"),
            lost(UpBuiltInPlace("s", home), "home"),
            lost(UpDeep("i", listOf(mapOf("k" to UpParameter("s", home)))), "home", holder = UpParameter::class.java),
        )

        private fun lostOfAParameter(): List<Row> = listOf(
            lost(UpPassedOn("s", home), "home"),
            lost(UpPassedText("s", "t"), "note"),
            lost(UpPassedNote("s", note), "note"),
            lost(UpPrivate("s", note), "note"),
            lost(UpDerived("s", note), "note"),
            lost(UpDerivedReadOnly("s", note), "note"),
            lost(UpDerivedIgnored("s", note), "note"),
            lost(UpPassedHeard("s", UpHeard("t"), home), "heard"),
            lostDeclared(UpWriteOnlyParameter("s", note), "note"),
        )

        private fun lostByKind(): List<Row> = listOf(
            lost(UpText("s", "t"), "note"),
            lost(UpMap("s", mapOf("k" to "v")), "notes"),
            // One Jackson loses a given one, the other an empty one.
            Row(
                member(UpOptional::class.java, "note"),
                listOf(
                    UpHoldsOptional("i", UpOptional("s", Optional.of(note))),
                    UpHoldsOptional("i", UpOptional("s", Optional.empty())),
                ),
                stored = false,
                declared = listOf(member(UpHoldsOptional::class.java, "held")),
            ),
        )

        private fun lostByReaderOrWriter(): List<Row> = listOf(
            lost(UpOwnReader("s", home), "home"),
            lost(UpNullableOwnReader("s", home), "home"),
            lost(UpVarOwnReader("s").also { it.home = home }, "home"),
            lost(UpOwnWriter("s", home), "home"),
            lost(UpInPlaceWriter("s", home), "home"),
            lost(UpHoldsTold("s", UpTold("t")), "told"),
            Row(
                member(UpHoldsSaid::class.java, "said"),
                listOf(UpHoldsSaid("s", UpSaid("t"))),
                stored = false,
                declared = listOf(UpSaid::class.java.name),
            ),
            // The later Jackson unwraps a converter's output, the earlier one does not.
            Row(
                member(UpConvertedOut::class.java, "home"),
                listOf(UpConvertedOut("s", home)),
                stored = null,
                declared = listOf(UpConvertedOut::class.java.name),
            ),
        )

        private fun lostInAHierarchy(): List<Row> = listOf(
            lost(UpStep.Parameter("s", home), "home"),
            lost(UpStep.OwnReader("s", home), "home"),
            lost(UpHoldsStep("i", UpStep.Parameter("s", home)), "home", holder = UpStep.Parameter::class.java),
            lost(UpHoldsStep("i", UpStep.OwnReader("s", home)), "home", holder = UpStep.OwnReader::class.java),
        )

        private fun keptByMark(): List<Row> = listOf(
            kept(UpMark("s", home)),
            kept(UpField("s", home)),
            kept(UpGetter("s", home)),
            kept(UpVar("s").also { it.note = note }),
            kept(UpOptionalParameter("s", note)),
            kept(UpOptionalWithCompanion("s", note)),
            kept(UpDerivedWritten("s", note)),
            kept(UpPassedElsewhere("s", home)),
            kept(UpBuilt("s", home)),
            kept(UpStep.Marked("s", home)),
            kept(UpHoldsMarkedStep("i", UpStep.Marked("s", home))),
            kept(UpNullableText("s", "t"), UpNullableText("s", null), declared = listOf(UpNullableText::class.java)),
            kept(UpGetterText("s", "t"), declared = listOf(UpGetterText::class.java)),
            kept(UpComputed("s")),
        )

        private fun keptByReader(): List<Row> = listOf(
            kept(UpParameterReader("s", home)),
            kept(UpHoldsHeard("s", UpHeard("t")), UpHoldsHeard("s", null)),
            kept(UpOwnBoth("s", home), UpOwnBoth("s", null), declared = listOf(UpOwnBoth::class.java)),
            kept(UpReadAs("s", UpNamed("n")), declared = listOf(UpName::class.java, UpReadAs::class.java)),
            kept(UpConvertedFrom("i", UpStreet("a", "b"))),
        )

        /** Those a command and what is stored differ in. */
        private fun commandsApart(): List<Row> = listOf(
            Row(member(UpInPlaceReader::class.java, "home"), listOf(UpInPlaceReader("s", home)), true, command = false),
            Row(member(UpConvertedIn::class.java, "home"), listOf(UpConvertedIn("s", home)), true, command = false),
            Row(
                member(UpWriteOnly::class.java, "home"),
                listOf(UpWriteOnly("s", home)),
                stored = false,
                command = true,
                declared = listOf(UpWriteOnly::class.java.name),
            ),
            Row(
                member(UpPrivateWriteOnly::class.java, "home"),
                listOf(UpPrivateWriteOnly("s", home)),
                stored = false,
                command = true,
                declared = listOf(UpPrivateWriteOnly::class.java.name),
            ),
        )
    }
}
