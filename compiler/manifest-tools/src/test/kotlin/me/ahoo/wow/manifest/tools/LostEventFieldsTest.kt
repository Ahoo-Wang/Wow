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

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.EventTombstones
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.time.ZoneId

data class LostLine(val sku: String, val qty: Int = 1)
data class LostLineLess(val sku: String)

@JsonIgnoreProperties("qty")
data class LostLineNamed(val sku: String)

data class LostNote(val sku: String, val note: String = "", val line: LostLine? = null)
data class LostNoteGone(val sku: String, val line: LostLine? = null)
data class LostNoteRenamed(val sku: String, val remark: String = "", val line: LostLine? = null)
data class LostNoteAlias(val sku: String, @JsonAlias("note") val remark: String = "", val line: LostLine? = null)
data class LostNoteField(
    val sku: String,
    @field:JsonAlias("note") val remark: String = "",
    val line: LostLine? = null,
)

@JsonIgnoreProperties("note")
data class LostNoteNamed(val sku: String, val line: LostLine? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LostNoteUnknown(val sku: String, val line: LostLine? = null)

data class LostNoteComputed(val sku: String, val line: LostLine? = null) {
    val note: String get() = "of $sku"
}

@JsonIgnoreProperties(value = ["note"], allowGetters = true)
data class LostNoteComputedNamed(val sku: String, val line: LostLine? = null) {
    val note: String get() = "of $sku"
}

data class LostNoteCounted(val sku: String, val line: LostLine? = null) {
    val note: Int get() = sku.length
}

@JsonIgnoreProperties(value = ["note"], allowGetters = true)
data class LostNoteCountedNamed(val sku: String, val line: LostLine? = null) {
    val note: Int get() = sku.length
}

/** Jackson reads a name into the property that lists it, whether the class gives it up or not. */
@JsonIgnoreProperties("note")
data class LostNoteBoth(val sku: String, @JsonAlias("note") val remark: ZoneId? = null, val line: LostLine? = null)

data class LostNeed(val sku: String, val note: String)
data class LostNeedAlias(val sku: String, @JsonAlias("note") val remark: String)

/** Renamed, its former name kept for its readers. */
data class LostNeedKept(val sku: String, @JsonAlias("note") val remark: String) {
    val note: String get() = remark
}

/** [LostNeedKept] as a baseline of before #10338 has it, which tells no alias. */
data class LostNeedUntold(val sku: String, val remark: String) {
    val note: String get() = remark
}

data class LostPair(val sku: String, val note: String = "", val remark: String = "")
data class LostPairAlias(val sku: String, @JsonAlias("note") val remark: String = "")
data class LostHeldPair(val pair: LostPair)
data class LostHeldPairAlias(val pair: LostPairAlias)
data class LostTakenPairAlias(@JsonAlias("pair") val two: LostPairAlias)

data class LostNoteLineLess(val sku: String, val note: String = "", val line: LostLineLess? = null)
data class LostNoteLineNamed(val sku: String, val note: String = "", val line: LostLineNamed? = null)

data class LostPrefixed(val qty: Int = 1, @JsonUnwrapped(prefix = "line_") val line: LostLine)
data class LostPrefixedNamed(val qty: Int = 1, @JsonUnwrapped(prefix = "line_") val line: LostLineNamed)
data class LostLineAlias(val sku: String, @JsonAlias("line_qty") val count: Int = 1)
data class LostPrefixedAlias(val qty: Int = 1, @JsonUnwrapped(prefix = "line_") val line: LostLineAlias)
data class LostPrefixedOwn(@JsonUnwrapped(prefix = "line_") val line: LostLineNamed)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface LostPay {
    @JsonTypeName("card")
    data class Card(val number: String, val holder: String = "") : LostPay

    @JsonTypeName("cash")
    data class Cash(val note: String = "") : LostPay
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface LostPayLess {
    @JsonTypeName("card")
    data class Card(val number: String) : LostPayLess

    @JsonTypeName("cash")
    data class Cash(val note: String = "") : LostPayLess
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonIgnoreProperties("holder")
sealed interface LostPayNamed {
    @JsonTypeName("card")
    data class Card(val number: String) : LostPayNamed

    @JsonTypeName("cash")
    data class Cash(val note: String = "") : LostPayNamed
}

data class LostPaid(val pay: LostPay)
data class LostPaidLess(val pay: LostPayLess)
data class LostPaidNamed(val pay: LostPayNamed)

enum class LostLeafTag { LEAF }
enum class LostNodeTag { NODE }

/** Subtypes that refer back to their type and hold a one-value enum each: no type id tells them in the schema. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface LostTree {
    @JsonTypeName("leaf")
    data class Leaf(val tag: LostLeafTag, val of: LostTree?, val note: String = "") : LostTree

    @JsonTypeName("node")
    data class Node(val tag: LostNodeTag, val children: List<LostTree>) : LostTree
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface LostTreeLess {
    @JsonTypeName("leaf")
    data class Leaf(val tag: LostLeafTag, val of: LostTreeLess?) : LostTreeLess

    @JsonTypeName("node")
    data class Node(val tag: LostNodeTag, val children: List<LostTreeLess>) : LostTreeLess
}

data class LostPlanted(val tree: LostTree)
data class LostPlantedLess(val tree: LostTreeLess)

/**
 * A field an event's class no longer reads at the same revision is refused, unless the class says what becomes of it
 * (#10338): the classes as an author writes them, through the generator to the comparison. [HistoryRows] holds the
 * gate's side of it.
 */
class LostEventFieldsTest {
    private fun completed(type: Class<*>): Manifest =
        SchemaIntrospector(javaClass.classLoader).complete(eventFragment(type))

    private fun lost(before: Class<*>, after: Class<*>): List<ManifestChange> =
        ManifestCompatibility.compare(completed(before), completed(after)).unreadable

    @TestFactory
    fun `what a class says of a name it has no property of should stand in its schema`(): List<DynamicTest> = listOf(
        LostNote::class.java to emptyMap(),
        LostNoteNamed::class.java to mapOf("x-wow-given-up" to listOf("note")),
        LostNoteUnknown::class.java to emptyMap(),
        LostNoteComputedNamed::class.java to mapOf("x-wow-given-up" to listOf("note")),
        LostNoteAlias::class.java to mapOf("x-wow-json-alias" to mapOf("remark" to listOf("note"))),
        LostNoteField::class.java to mapOf("x-wow-json-alias" to mapOf("remark" to listOf("note"))),
        LostNeedKept::class.java to mapOf("x-wow-json-alias" to mapOf("remark" to listOf("note"))),
    ).map { (type, said) ->
        dynamicTest(type.simpleName) {
            defOf(completed(type), type).filterKeys { it in WORDS }.assert().isEqualTo(said)
        }
    }

    @TestFactory
    fun `a field a class no longer reads should be refused where it was, with what to write`(): List<DynamicTest> =
        listOf(
            Triple(LostNote::class.java to LostNoteGone::class.java, "note", "@JsonIgnoreProperties(\"note\")"),
            Triple(LostNote::class.java to LostNoteRenamed::class.java, "note", "@JsonAlias(\"note\")"),
            Triple(LostNote::class.java to LostNoteUnknown::class.java, "note", "@JsonIgnoreProperties(\"note\")"),
            Triple(
                LostNote::class.java to LostNoteComputed::class.java,
                "note",
                "@JsonIgnoreProperties(value = [\"note\"], allowGetters = true)",
            ),
            Triple(
                LostNote::class.java to LostNoteCounted::class.java,
                "note",
                "@JsonIgnoreProperties(value = [\"note\"], allowGetters = true)",
            ),
            Triple(
                LostNote::class.java to LostNoteBoth::class.java,
                "note",
                "remark (@JsonAlias) reads the field now, and not every value stored there",
            ),
            // One property takes one value over, wherever the object stands.
            Triple(LostPair::class.java to LostPairAlias::class.java, "note", INSTEAD),
            Triple(LostHeldPair::class.java to LostHeldPairAlias::class.java, "pair.note", INSTEAD),
            Triple(LostHeldPair::class.java to LostTakenPairAlias::class.java, "two.note", INSTEAD),
            Triple(LostNote::class.java to LostNoteLineLess::class.java, "line.qty", LostLineLess::class.java.name),
            Triple(
                LostPaid::class.java to LostPaidLess::class.java,
                "pay.anyOf[0].holder",
                LostPayLess.Card::class.java.name,
            ),
            // What an unwrapped member gives up is under its prefix, no word for the property beside it.
            Triple(
                LostPrefixed::class.java to LostPrefixedOwn::class.java,
                "qty",
                "say on ${LostPrefixedOwn::class.java.name} what",
            ),
            Triple(LostPlanted::class.java to LostPlantedLess::class.java, "tree.anyOf[0]", "no type id tells"),
        ).map { (types, at, said) ->
            val (before, after) = types
            dynamicTest("${before.simpleName} to ${after.simpleName}") {
                val change = lost(before, after).single()
                change.path.assert().isEqualTo("contexts[shop].aggregates[plan].events[Noted].schema.$at")
                change.description.assert().contains(said, "Raise the event's @Revision")
                change.lostField.assert().isTrue()
            }
        }

    @TestFactory
    fun `a field its class names, or that nothing is lost with, should pass`(): List<DynamicTest> = listOf(
        LostNote::class.java to LostNoteNamed::class.java,
        LostNote::class.java to LostNoteAlias::class.java,
        LostNote::class.java to LostNoteField::class.java,
        LostNote::class.java to LostNoteComputedNamed::class.java,
        LostNote::class.java to LostNoteLineNamed::class.java,
        LostPaid::class.java to LostPaidNamed::class.java,
        LostPrefixed::class.java to LostPrefixedNamed::class.java,
        LostPrefixed::class.java to LostPrefixedAlias::class.java,
        LostNote::class.java to LostNoteCountedNamed::class.java,
        LostNeed::class.java to LostNeedAlias::class.java,
        LostNeed::class.java to LostNeedKept::class.java,
        // Read as before: what the class computes under the former name is no loss of this build's, kept or dropped.
        LostNeedKept::class.java to LostNeedKept::class.java,
        LostNeedKept::class.java to LostNeedAlias::class.java,
        LostNeedUntold::class.java to LostNeedKept::class.java,
        // Nothing ever read a computed property back.
        LostNoteComputed::class.java to LostNoteGone::class.java,
        LostNoteGone::class.java to LostNote::class.java,
        LostPlantedLess::class.java to LostPlanted::class.java,
    ).map { (before, after) ->
        dynamicTest("${before.simpleName} to ${after.simpleName}") { lost(before, after).assert().isEmpty() }
    }

    @Test
    fun `a value another property takes over is read, and one given up is left out while the property is written`() {
        val stored = WowJson.mapper.writeValueAsString(LostNote("s", note = "gift"))
        WowJson.mapper.readValue(stored, LostNoteAlias::class.java).remark.assert().isEqualTo("gift")
        WowJson.mapper.readValue(stored, LostNoteNamed::class.java).assert().isEqualTo(LostNoteNamed("s"))
        val computed = WowJson.mapper.readValue(stored, LostNoteComputedNamed::class.java)
        WowJson.mapper.writeValueAsString(computed).assert().contains("\"note\":\"of s\"")
        val prefixed = WowJson.mapper.writeValueAsString(LostPrefixed(2, LostLine("s", 3)))
        WowJson.mapper.readValue(prefixed, LostPrefixedAlias::class.java).assert()
            .isEqualTo(LostPrefixedAlias(2, LostLineAlias("s", 3)))
        // Of two values one property reads, the later one alone is kept.
        val pair = WowJson.mapper.writeValueAsString(LostPair("s", note = "gift", remark = "blue"))
        WowJson.mapper.readValue(pair, LostPairAlias::class.java).assert().isEqualTo(LostPairAlias("s", "blue"))
    }

    @TestFactory
    fun `a field the baseline already records should be refused until the class names it`(): List<DynamicTest> =
        // Removed in one release, or computed in one and removed in the next: the records hold it either way.
        listOf(LostNoteGone::class.java, LostNoteComputedNamed::class.java).map { type ->
            dynamicTest(type.simpleName) {
                val last = completed(type)
                val recorded = EventTombstones.next(Baseline.of(completed(LostNote::class.java), 10), last)
                recorded.values.single().fields.keys.assert().containsExactly("note")
                fun lost(built: Manifest) =
                    ManifestCompatibility.compare(last, built, emptyList(), "baseline", "current", recorded).unreadable
                val unnamed = completed(LostNoteGone::class.java)
                lost(unnamed).map { it.path.substringAfter(".schema.") }.assert().containsExactly("note")
                val named = completed(LostNoteNamed::class.java)
                lost(named).assert().isEmpty()
                // The name stays taken, by what was stored: it is not free for a value of another shape.
                EventTombstones.next(Baseline.of(last, 10, eventTombstones = recorded), named).assert()
                    .isEqualTo(recorded)
            }
        }

    private companion object {
        val WORDS = setOf("x-wow-given-up", "x-wow-json-alias")
        const val INSTEAD = "@JsonIgnoreProperties(\"note\") on the class, in place of the @JsonAlias, to give it up"
    }
}
