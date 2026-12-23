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
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.Optional

/**
 * A member marked `@JsonUnwrapped` is written in one place and read in another where its mark, its kind or a reader or
 * a writer of its own makes the two sides differ, and its value is lost (#10530). Each row holds the build's answer,
 * for a state, an event and a command, to the round trip of its values themselves.
 */
class UnwrappedPlacesTest {
    /** Payloads of one class, a given value and an absent one where it takes both, of the marked [member]. */
    class Row(
        val member: String,
        val comesBack: Boolean?,
        vararg val values: Any,
        val declared: List<String> = emptyList(),
    ) {
        val type: Class<*> = values.first().javaClass

        override fun toString(): String = type.simpleName
    }

    private fun refusalOf(fragment: Manifest, declared: List<String> = emptyList()): String? = runCatching {
        SchemaIntrospector(javaClass.classLoader, declared.associateWith { ANY_OBJECT }).complete(fragment)
    }.exceptionOrNull()?.message

    private fun comesBack(value: Any): Boolean {
        val text = StateJson.mapper.writeValueAsString(value)
        val back = runCatching { StateJson.mapper.readValue(text, value.javaClass) }.getOrNull() ?: return false
        return if (value.isData()) back == value else StateJson.mapper.writeValueAsString(back) == text
    }

    private fun Any.isData(): Boolean = this::class.isData

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a marked member builds when all its values come back, and is refused by name when one does not`(row: Row) {
        val comesBack = row.values.all(::comesBack)
        // None where the Jacksons Wow runs on differ: the build is held to the one at hand.
        row.comesBack?.let { comesBack.assert().isEqualTo(it) }
        listOf(stateFragment(row.type), eventFragment(row.type), commandFragment(row.type)).forEach { fragment ->
            val refusal = refusalOf(fragment, row.declared)
            if (comesBack) {
                refusal.assert().isNull()
            } else {
                refusal.assert().isNotNull()
                    .contains("writes in one place and reads in another", "(${row.member}): written")
            }
        }
    }

    @Test
    fun `the refusal says where it is written, where it is read and the ways out`() {
        refusalOf(eventFragment(UpParameter::class.java)).assert().isNotNull()
            .contains("written under its name")
            .contains("read in its owner's place by the constructor and under its name after it")
            .contains("Under its name: leave the mark off", "@JsonUnwrapped with no use-site target, or @field:")
        refusalOf(eventFragment(UpNullableOwnReader::class.java)).assert().isNotNull()
            .contains("written in its owner's place, read nowhere by the constructor and under its name after it")
            .contains("In its owner's place: mark what reads it the same way", "(unwrappingDeserializer)")
        refusalOf(eventFragment(UpTwoPrefixes::class.java)).assert().isNotNull()
            .contains("written in its owner's place, each name as a_*")
            .contains("each name as b_*")
    }

    @Test
    fun `one the build cannot see come back is refused, though it would`() {
        comesBack(UpUnbuiltParameter("sku-1", UpNote("t"))).assert().isTrue()
        refusalOf(eventFragment(UpUnbuiltParameter::class.java)).assert().isNotNull()
            .contains("(${UpUnbuiltParameter::class.java.name}#note): written under its name")
    }

    @Test
    fun `a command's write-only one is written and read in its owner's place, by the node that runs it`() {
        refusalOf(commandFragment(UpWriteOnly::class.java), listOf(UpWriteOnly::class.java.name)).assert().isNull()
    }

    private companion object {
        const val ANY_OBJECT = """{"type":"object"}"""

        fun member(type: Class<*>, name: String) = "${type.name}#$name"

        fun lost(value: Any, name: String, vararg others: Any, holder: Class<*> = value.javaClass) =
            Row(member(holder, name), false, value, *others)

        fun kept(vararg values: Any, declared: List<Class<*>> = emptyList()) =
            Row("", true, *values, declared = declared.map { it.name })

        val home = UpHome("a", "b")
        val note = UpNote("t")

        @JvmStatic
        fun rows(): List<Row> = lostByMark() + lostByKindOrReader() + keptByMark() + keptByReader()

        private fun lostByMark(): List<Row> = listOf(
            lost(UpParameter("s", home), "home"),
            lost(UpNullableParameter("s", home), "home", UpNullableParameter("s", null)),
            lost(UpKindParameter("s", UpKind.One("t")), "kind"),
            lost(UpPassedOn("s", home), "home"),
            lost(UpPassedText("s", "t"), "note"),
            lost(UpTwoPrefixes("s", home), "home"),
            lost(UpOffForParameter("s", home), "home"),
            lost(UpBuiltByName("s", home), "home"),
            lost(UpBuiltInPlace("s", home), "home"),
            lost(UpDeep("i", listOf(mapOf("k" to UpParameter("s", home)))), "home", holder = UpParameter::class.java),
        )

        private fun lostByKindOrReader(): List<Row> = listOf(
            lost(UpText("s", "t"), "note"),
            lost(UpMap("s", mapOf("k" to "v")), "notes"),
            lost(UpOwnReader("s", home), "home"),
            lost(UpNullableOwnReader("s", home), "home"),
            lost(UpVarOwnReader("s").also { it.home = home }, "home"),
            lost(UpOwnWriter("s", home), "home"),
            lost(UpHoldsTold("s", UpTold("t")), "told"),
            Row(
                member(UpHoldsSaid::class.java, "said"),
                false,
                UpHoldsSaid("s", UpSaid("t")),
                declared = listOf(UpSaid::class.java.name),
            ),
            // One Jackson loses a given one, the other an empty one.
            Row(
                member(UpOptional::class.java, "note"),
                false,
                UpHoldsOptional("i", UpOptional("s", Optional.of(note))),
                UpHoldsOptional("i", UpOptional("s", Optional.empty())),
                declared = listOf(member(UpHoldsOptional::class.java, "held")),
            ),
            // The later Jackson unwraps a converter's output, the earlier one does not.
            Row(
                member(UpConvertedOut::class.java, "home"),
                null,
                UpConvertedOut("s", home),
                declared = listOf(UpConvertedOut::class.java.name),
            ),
        )

        private fun keptByMark(): List<Row> = listOf(
            kept(UpMark("s", home)),
            kept(UpField("s", home)),
            kept(UpGetter("s", home)),
            kept(UpVar("s").also { it.note = note }),
            kept(UpOptionalParameter("s", note)),
            kept(UpPassedNote("s", note)),
            kept(UpBuilt("s", home)),
            kept(UpNullableText("s", "t"), UpNullableText("s", null), declared = listOf(UpNullableText::class.java)),
            kept(UpGetterText("s", "t"), declared = listOf(UpGetterText::class.java)),
            kept(UpComputed("s")),
        )

        private fun keptByReader(): List<Row> = listOf(
            kept(UpInPlaceReader("s", home)),
            kept(UpConvertedIn("s", home)),
            kept(UpHoldsHeard("s", UpHeard("t")), UpHoldsHeard("s", null)),
            kept(UpOwnBoth("s", home), UpOwnBoth("s", null), declared = listOf(UpOwnBoth::class.java)),
            kept(UpReadAs("s", UpNamed("n")), declared = listOf(UpName::class.java, UpReadAs::class.java)),
            kept(UpHoldsKind("s", null), declared = listOf(UpHoldsKind::class.java)),
            kept(UpConvertedFrom("i", UpStreet("a", "b"))),
        )
    }
}
