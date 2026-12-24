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
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.EventTombstone
import me.ahoo.wow.manifest.tools.compat.EventTombstones
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers.Why
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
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

@JsonIgnoreProperties("note")
data class LostNoteRenamedNamed(val sku: String, val remark: String = "", val line: LostLine? = null)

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

data class LostNoteZone(val sku: String, @JsonAlias("note") val remark: ZoneId? = null, val line: LostLine? = null)

/** Renamed, its former name kept for its callers alone: a getter Wow's JSON does not write. */
data class LostNoteIgnored(val sku: String, @JsonAlias("note") val remark: String = "", val line: LostLine? = null) {
    @get:JsonIgnore
    val note: String get() = remark
}

/** Renamed, its former name kept for the event's readers too. */
data class LostNoteKept(val sku: String, @JsonAlias("note") val remark: String = "", val line: LostLine? = null) {
    val note: String get() = remark
}

interface LostNoted {
    val remark: String
    val note: String get() = remark
}

data class LostNoteInherited(val sku: String, @JsonAlias("note") override val remark: String = "") : LostNoted

@JsonIgnoreProperties("note")
data class LostNoteBoth(val sku: String, @JsonAlias("note") val remark: String = "")

@JsonIncludeProperties("sku", "remark")
data class LostNoteIncluded(val sku: String, @JsonAlias("note") val remark: String = "")
data class LostNoteHolding(@field:JsonIgnoreProperties("note") val held: LostPairAlias)

/** Set after construction, through which Jackson reads a name the class computes itself. */
class LostNoteAssigned(val sku: String) {
    @JsonAlias("note")
    var remark: String = ""
    val note: String get() = "of $remark"
}

/** Jackson reads a name into the constructor's property that lists it before the class's own of that name. */
class LostNoteOwn(val sku: String, @JsonAlias("note") val remark: String = "") {
    var note: String = ""
}

/** A Java record, which Jackson 3.1 reads no name into that it ignores on an accessor. */
@JvmRecord
data class LostNoteRecord(val sku: String, @JsonAlias("note") val remark: String = "") {
    @JsonIgnore
    fun getNote() = remark
}

data class LostNoteLine(val sku: String, @JsonAlias("line_note") val remark: String = "") {
    val note: String get() = "of $remark"
}

data class LostNotePrefixed(@JsonUnwrapped(prefix = "line_") val line: LostNoteLine)

/** Read through a builder, which lists no other name. */
@JsonDeserialize(builder = LostNoteBuilt.Builder::class)
class LostNoteBuilt(val sku: String, @JsonAlias("note") val remark: String) {
    @JsonPOJOBuilder(withPrefix = "")
    class Builder {
        private var sku = ""
        private var remark = ""
        fun sku(value: String) = apply { sku = value }
        fun remark(value: String) = apply { remark = value }
        fun build() = LostNoteBuilt(sku, remark)
    }
}

data class LostNeed(val sku: String, val note: String)
data class LostNeedAlias(val sku: String, @JsonAlias("note") val remark: String)
data class LostNeedKept(val sku: String, @JsonAlias("note") val remark: String) {
    val note: String get() = remark
}

@JsonIgnoreProperties("note")
data class LostNeedGiven(val sku: String, val remark: String)

@JsonIgnoreProperties("note")
data class LostNeedCaption(val sku: String, @JsonAlias("remark") val caption: String)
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
        LostNoteIgnored::class.java to mapOf("x-wow-json-alias" to mapOf("remark" to listOf("note"))),
        LostNoteBuilt::class.java to emptyMap(),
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
                LostNote::class.java to LostNoteZone::class.java,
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
        LostNote::class.java to LostNoteComputedNamed::class.java,
        LostNote::class.java to LostNoteLineNamed::class.java,
        LostPaid::class.java to LostPaidNamed::class.java,
        LostPrefixed::class.java to LostPrefixedNamed::class.java,
        LostNote::class.java to LostNoteCountedNamed::class.java,
        LostNoteAlias::class.java to LostNoteAlias::class.java,
        LostNoteAlias::class.java to LostNoteRenamedNamed::class.java,
        // Nothing ever read a computed property back.
        LostNoteComputed::class.java to LostNoteGone::class.java,
        LostNoteGone::class.java to LostNote::class.java,
        LostPlantedLess::class.java to LostPlanted::class.java,
    ).map { (before, after) ->
        dynamicTest("${before.simpleName} to ${after.simpleName}") { lost(before, after).assert().isEmpty() }
    }

    @TestFactory
    fun `a field another property takes over should pass, and be read into it`(): List<DynamicTest> = listOf(
        LostNote("s", note = "gift") to LostNoteAlias("s", remark = "gift"),
        LostNote("s", note = "gift") to LostNoteField("s", remark = "gift"),
        LostNote("s", note = "gift") to LostNoteIgnored("s", remark = "gift"),
        LostNeed("s", note = "gift") to LostNeedAlias("s", remark = "gift"),
        LostPrefixed(2, LostLine("s", 3)) to LostPrefixedAlias(2, LostLineAlias("s", 3)),
    ).map { (stored, read) ->
        dynamicTest("${stored.javaClass.simpleName} to ${read.javaClass.simpleName}") {
            lost(stored.javaClass, read.javaClass).assert().isEmpty()
            WowJson.mapper.readValue(WowJson.mapper.writeValueAsString(stored), read.javaClass).assert().isEqualTo(read)
        }
    }

    @TestFactory
    fun `an alias on a name its class has itself, gives up or does not include should fail the build`(): List<DynamicTest> =
        listOf(
            LostNoteKept::class.java to "LostNoteKept#note",
            LostNeedKept::class.java to "LostNeedKept#note",
            LostNoteInherited::class.java to "LostNoteInherited#note",
            LostNoteBoth::class.java to "LostNoteBoth#note",
            LostNoteIncluded::class.java to "LostNoteIncluded#note",
            LostNoteAssigned::class.java to "LostNoteAssigned#note",
            LostNoteOwn::class.java to "LostNoteOwn#note",
            LostNoteRecord::class.java to "LostNoteRecord#note",
            LostNoteHolding::class.java to "LostPairAlias#note",
            LostNotePrefixed::class.java to "LostNoteLine#line_note",
        ).map { (event, at) ->
            dynamicTest(event.simpleName) {
                assertThrows<IllegalStateException> { completed(event) }.message.assert()
                    .contains("(${event.name}): ${event.packageName}.$at (${Why.ALIASED.text})")
            }
        }

    @TestFactory
    fun `a required field no longer read from a former name should be refused, given up or not`(): List<DynamicTest> =
        listOf(
            LostNeedGiven::class.java to "remark",
            // Its value is another property's now, which does not take the former name with it.
            LostNeedCaption::class.java to "caption",
        ).map { (after, at) ->
            dynamicTest(after.simpleName) {
                val change = lost(LostNeedAlias::class.java, after).single()
                change.path.substringAfter(".schema.").assert().isEqualTo(at)
                change.description.assert().contains("required field no longer read from 'note' (@JsonAlias)")
                val stored = WowJson.mapper.writeValueAsString(LostNeed("s", note = "gift"))
                WowJson.mapper.readValue(stored, LostNeedAlias::class.java).remark.assert().isEqualTo("gift")
                assertThrows<JacksonException> { WowJson.mapper.readValue(stored, after) }
            }
        }

    @Test
    fun `a required field should not count as held under a name its class computes`() {
        val untold = completed(LostNeedUntold::class.java)
        val alias = "x-wow-json-alias" to mapOf("remark" to listOf("note"))
        val key = untold.defs.entries.single { it.value == defOf(untold, LostNeedUntold::class.java) }.key
        val told = untold.copyWith(defs = untold.defs + (key to defOf(untold, LostNeedUntold::class.java) + alias))
        ManifestCompatibility.compare(completed(LostNeed::class.java), told).unreadable
            .map { it.path.substringAfter(".schema.") }.assert().containsExactlyInAnyOrder("note", "remark")
    }

    @Test
    fun `a value given up is left out while the property is written, and of two values one property reads one is lost`() {
        val stored = WowJson.mapper.writeValueAsString(LostNote("s", note = "gift"))
        WowJson.mapper.readValue(stored, LostNoteNamed::class.java).assert().isEqualTo(LostNoteNamed("s"))
        val computed = WowJson.mapper.readValue(stored, LostNoteComputedNamed::class.java)
        WowJson.mapper.writeValueAsString(computed).assert().contains("\"note\":\"of s\"")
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

    @Test
    fun `a former name should be recorded once its property lists it no more, with what that one read`() {
        val aliased = Baseline.of(completed(LostNoteAlias::class.java), 10)
        fun recorded(type: Class<*>) = EventTombstones.next(aliased, completed(type)).values.singleOrNull()?.fields
        recorded(LostNoteAlias::class.java).assert().isNull()
        recorded(LostNoteRenamedNamed::class.java)!!.mapValues { (_, schema) -> (schema as Map<*, *>)["type"] }.assert()
            .isEqualTo(mapOf("note" to "string"))
        // Its own schema, once recorded, says more than the property's that read it.
        val own = EventTombstone(1, mapOf("note" to mapOf("type" to "string", "maxLength" to 9)))
        val held = aliased.copy(eventTombstones = mapOf("shop.plan.Noted" to own))
        EventTombstones.next(held, completed(LostNoteRenamedNamed::class.java)).values.single().fields.assert()
            .isEqualTo(own.fields)
    }

    private companion object {
        val WORDS = setOf("x-wow-given-up", "x-wow-json-alias")
        const val INSTEAD = "@JsonIgnoreProperties(\"note\") on the class, in place of the @JsonAlias, to give it up"
    }
}
