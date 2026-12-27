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
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.LostNames
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.withoutClassNames
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.util.StdConverter
import java.io.File

/**
 * What an event reads is fixed at its revision (#10338, #10399), on classes as an author writes them, through the
 * generator to the comparison: the two ways a stored name may stop being read, the one kind of class a field may be
 * added to, and combinations of Jackson's annotations that reviews met, each refused. [HistoryRows] holds the gate's
 * side of it.
 */
class EventReadsTest {
    data class Line(val sku: String, val qty: Int = 1)
    data class LineLess(val sku: String)

    @JsonIgnoreProperties("qty")
    data class LineGiven(val sku: String)

    data class Note(val sku: String, val note: String = "")
    enum class One { A }
    data class NoteOne(val sku: String, val note: One? = null)
    data class NoteOneNeeded(val sku: String, val note: One)
    data class RemarkOne(val sku: String, val remark: One? = null)
    data class Bare(val sku: String)
    data class Remark(val sku: String, val remark: String = "")
    data class RemarkOfNote(val sku: String, @JsonAlias("note") val remark: String = "")
    data class RemarkOfNoteField(val sku: String, @field:JsonAlias("note") val remark: String = "")

    /** Its former name kept for its callers alone: a getter Jackson leaves out. */
    data class RemarkOfNoteHidden(val sku: String, @JsonAlias("note") val remark: String = "") {
        @get:JsonIgnore
        val note: String get() = remark
    }

    @JvmRecord
    data class RecordOfNote(val sku: String, @JsonAlias("note") val remark: String = "")

    @JvmRecord
    data class RecordOfNoteHidden(val sku: String, @JsonAlias("note") val remark: String = "") {
        @JsonIgnore
        fun getNote() = remark
    }

    @JvmRecord
    data class RecordOfNoteCounted(val sku: String, @JsonAlias("note") val remark: String = "") {
        fun getNote() = remark
    }

    data class RemarkOfNumber(val sku: String, @JsonAlias("note") val remark: Int = 0)

    class Trimmed : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.string.trim()
    }

    data class TrimmedOfNote(
        val sku: String,
        @param:JsonAlias("note") @param:JsonDeserialize(using = Trimmed::class) val remark: String = "",
    )

    data class CaptionOfAll(val sku: String, @JsonAlias("remark", "note") val caption: String = "")
    data class NoteOfRemark(val sku: String, @JsonAlias("remark") val note: String = "")

    @JsonIgnoreProperties("note")
    data class Given(val sku: String)

    @JsonIgnoreProperties("note")
    data class GivenRemark(val sku: String, val remark: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Unnamed(val sku: String)

    @JsonIgnoreProperties("note")
    data class GivenAlias(val sku: String, @JsonAlias("note") val remark: String = "")

    /** A property it neither writes nor reads has the former name. */
    @JsonIgnoreProperties("note")
    data class GivenAliasDerived(val sku: String, @JsonAlias("note") val remark: String = "") {
        val note: String = "of $sku"
    }

    data class Counted(val sku: String) {
        val note: Int get() = sku.length
    }

    @JsonIgnoreProperties(value = ["note"], allowGetters = true)
    data class CountedGiven(val sku: String) {
        val note: Int get() = sku.length
    }

    data class CountedAlias(val sku: String, @JsonAlias("note") val remark: String = "") {
        val note: String get() = remark
    }

    interface Noted {
        val remark: String
        val note: String get() = remark
    }

    data class InheritedAlias(val sku: String, @JsonAlias("note") override val remark: String = "") : Noted

    @JsonIncludeProperties("sku", "remark")
    data class IncludedAlias(val sku: String, @JsonAlias("note") val remark: String = "")

    @JsonIncludeProperties("sku", "remark")
    class IncludedLater(val sku: String) {
        @JsonAlias("note")
        var remark: String = ""
    }

    @JsonIncludeProperties("sku", "remark", "note")
    data class IncludedNote(val sku: String, @JsonAlias("note") val remark: String = "")

    data class ComputedOfNote(val sku: String) {
        @get:JsonAlias("note")
        val remark: String get() = sku
    }

    /** Read from neither name: it is given up. */
    @JsonIgnoreProperties(value = ["remark"], allowGetters = true)
    data class DerivedOfNote(val sku: String) {
        @JsonAlias("note")
        val remark: String = "of $sku"
    }

    class Assigned(val sku: String) {
        var text: String = ""
        val note: String get() = "of $text"
    }

    class AssignedAlias(val sku: String) {
        @JsonAlias("note")
        var text: String = ""
        val note: String get() = "of $text"
    }

    data class Needed(val sku: String, val note: String)
    data class NeededAlias(val sku: String, @JsonAlias("note") val remark: String)

    @JsonIgnoreProperties("note")
    data class NeededGiven(val sku: String, val remark: String)

    data class Pair(val sku: String, val note: String = "", val remark: String = "")
    data class PairOfOne(val sku: String, @JsonAlias("note", "remark") val text: String = "")
    data class HeldPair(val pair: Pair? = null)
    data class HeldAlias(@JsonAlias("pair") val two: RemarkOfNote? = null)
    data class HeldNote(val pair: Note? = null)
    data class HeldRemark(@JsonAlias("pair") val two: Remark? = null)
    data class HeldSame(@JsonAlias("pair") val two: Note? = null)
    data class BareAndPair(val sku: String, val pair: JustSku? = null)
    data class JustSku(val sku: String? = null)
    data class HeldTree(val pair: JsonNode? = null)
    data class HeldValue(val pair: Any? = null)
    data class HeldMap(val pair: Map<String, Any?> = emptyMap())
    data class HeldValues(val pair: List<Any> = emptyList())

    @JsonIgnoreProperties("extra")
    data class NoteGiven(val sku: String, val note: String = "")
    data class HeldGiven(@JsonAlias("pair") val two: NoteGiven? = null)
    data class HeldGrown(@JsonAlias("pair") val two: Pair? = null)
    data class HeldListed(@JsonAlias("pair") val two: ListedNote? = null)
    data class HeldWide(@JsonAlias("pair") val two: WideOfNote? = null)
    data class WideOfNote(val sku: String, @JsonAlias("note") val remark: Long = 0)

    data class HeldRemarks(val one: RemarkOfNote, val many: List<RemarkOfNote> = emptyList())
    data class RemarkListed(@field:JsonIncludeProperties("sku", "remark") val one: RemarkOfNote)
    data class RemarksListed(@field:JsonIncludeProperties("sku", "remark") val many: List<RemarkOfNote> = emptyList())
    data class HeldRemarksListedNote(
        @field:JsonIncludeProperties("sku", "remark", "note") val one: RemarkOfNote,
        @field:JsonIncludeProperties("sku", "remark", "note") val many: List<RemarkOfNote> = emptyList(),
    )

    data class HeldDeep(val held: HeldRemarks)
    data class HeldDeepListed(@field:JsonIncludeProperties("one", "many") val held: HeldRemarks)

    data class Holding(val line: Line? = null, val lines: List<Line> = emptyList(), val by: Map<String, Line> = emptyMap())
    data class HoldingLess(
        val line: LineLess? = null,
        val lines: List<LineLess> = emptyList(),
        val by: Map<String, LineLess> = emptyMap(),
    )

    data class HoldingGiven(
        val line: LineGiven? = null,
        val lines: List<LineGiven> = emptyList(),
        val by: Map<String, LineGiven> = emptyMap(),
    )

    data class ItemOfLine(val sku: String, @JsonAlias("line") val item: Line? = null)
    data class ItemAndLine(val sku: String, val line: LineLess? = null, val item: Line? = null)

    data class Node(val name: String, val child: Node? = null, val note: String = "")

    @JsonIgnoreProperties("note")
    data class NodeGiven(val name: String, val child: NodeGiven? = null)
    data class NodeLess(val name: String, val child: NodeLess? = null)
    data class Noded(val node: Node)
    data class NodedGiven(val node: NodeGiven? = null)
    data class NodedLess(val node: NodeLess? = null)

    data class Dotted(val a: String, @get:JsonProperty("a.b") @param:JsonProperty("a.b") val b: String = "")
    data class DottedLess(val a: String)

    @JsonAppend(attrs = [JsonAppend.Attr("tenant")])
    data class Appended(val sku: String)

    @JsonAppend(attrs = [JsonAppend.Attr("tenant")])
    data class AppendedNote(val sku: String, val note: String? = null)

    @JsonAppend(attrs = [JsonAppend.Attr("tenant")])
    data class AppendedCounted(val sku: String) {
        val note: Int get() = sku.length
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Pay {
        @JsonTypeName("card")
        data class Card(val number: String, val holder: String = "") : Pay

        @JsonTypeName("cash")
        data class Cash(val note: String = "") : Pay
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface PayLess {
        @JsonTypeName("card")
        data class Card(val number: String) : PayLess

        @JsonTypeName("cash")
        data class Cash(val note: String = "") : PayLess
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonIgnoreProperties("holder")
    sealed interface PayGiven {
        @JsonTypeName("card")
        data class Card(val number: String) : PayGiven

        @JsonTypeName("cash")
        data class Cash(val note: String = "") : PayGiven
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface PayRenamed {
        @JsonTypeName("card")
        data class Card(val number: String, @JsonAlias("holder") val owner: String = "") : PayRenamed

        @JsonTypeName("cash")
        data class Cash(val note: String = "") : PayRenamed
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface Boxed {
        @JsonTypeName("a")
        data class A(val a: String = "") : Boxed

        @JsonTypeName("b")
        data class B(val sku: String = "") : Boxed
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface BoxedGiven {
        @JsonTypeName("a")
        @JsonIgnoreProperties("a")
        data class A(val sku: String = "") : BoxedGiven

        @JsonTypeName("b")
        data class B(val sku: String = "") : BoxedGiven
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface BoxedLess {
        @JsonTypeName("a")
        data class A(val sku: String = "") : BoxedLess

        @JsonTypeName("b")
        data class B(val sku: String = "") : BoxedLess
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface BoxedOne {
        @JsonTypeName("a")
        data class A(val a: String = "") : BoxedOne
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface BoxedOneGiven {
        @JsonTypeName("a")
        @JsonIgnoreProperties("a")
        data class A(val sku: String = "") : BoxedOneGiven
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface BoxedOneRenamed {
        @JsonTypeName("a")
        data class A(@JsonAlias("a") val text: String = "") : BoxedOneRenamed
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface BoxedOneLess {
        @JsonTypeName("a")
        data class A(val sku: String = "") : BoxedOneLess
    }

    data class BoxOne(val box: BoxedOne, val maybe: BoxedOne? = null)
    data class BoxOneGiven(val box: BoxedOneGiven, val maybe: BoxedOneGiven? = null)
    data class BoxOneRenamed(val box: BoxedOneRenamed, val maybe: BoxedOneRenamed? = null)
    data class BoxOneLess(val box: BoxedOneLess, val maybe: BoxedOneLess? = null)
    data class Boxes(val box: Boxed)
    data class BoxesGiven(val box: BoxedGiven)
    data class BoxesLess(val box: BoxedLess)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface PayRemark {
        @JsonTypeName("card")
        data class Card(val number: String, val holder: String = "", val remark: String = "") : PayRemark

        @JsonTypeName("cash")
        data class Cash(val note: String = "") : PayRemark
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface PayRemarkOfNote {
        @JsonTypeName("card")
        @JsonIgnoreProperties("holder")
        data class Card(val number: String, @JsonAlias("note") val remark: String = "") : PayRemarkOfNote

        @JsonTypeName("cash")
        data class Cash(val note: String = "") : PayRemarkOfNote
    }

    data class PaidRemark(val pay: PayRemark)
    data class PaidRemarkOfNote(val pay: PayRemarkOfNote)
    data class Paid(val pay: Pay)
    data class PaidRenamed(val pay: PayRenamed)
    data class PaidLess(val pay: PayLess)
    data class PaidGiven(val pay: PayGiven)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface OnlyCard {
        @JsonTypeName("card")
        data class Card(val number: String) : OnlyCard
    }

    /** Its type id is a property of the class too, which the schema says beside the `const`. */
    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
        visible = true,
    )
    sealed interface OnlyKind {
        @JsonTypeName("card")
        data class Card(val number: String, val kind: String = "card") : OnlyKind
    }

    data class PaidByKind(val pay: OnlyKind)
    data class CardAlone(val number: String)
    data class PaidByCard(val pay: OnlyCard)
    data class PaidAlone(val pay: CardAlone)
    data class PaidMaybe(val pay: OnlyCard? = null)

    data class Prefixed(val qty: Int = 1, @get:JsonUnwrapped(prefix = "line_") val line: Line)
    data class PrefixedOwn(@get:JsonUnwrapped(prefix = "line_") val line: LineGiven)
    data class LineAlias(val sku: String, @JsonAlias("line_qty") val count: Int = 1)
    data class PrefixedAlias(val qty: Int = 1, @get:JsonUnwrapped(prefix = "line_") val line: LineAlias)
    data class LineCount(val sku: String, val count: Int = 1)
    data class PrefixedCount(val qty: Int = 1, @get:JsonUnwrapped(prefix = "line_") val line: LineCount)

    data class Payment(val status: String = "", val amount: Int = 0)
    data class Order(val state: String, @get:JsonUnwrapped val pay: Payment)
    data class OrderAlias(@JsonAlias("status") val state: String, @get:JsonUnwrapped val pay: Payment)

    data class Unwrapping(val sku: String, @get:JsonUnwrapped val pay: Payment)
    data class UnwrappingNote(val sku: String, @get:JsonUnwrapped val pay: Payment, val note: String? = null)

    @JsonIncludeProperties("sku")
    data class Listed(val sku: String)

    @JsonIncludeProperties("sku", "note")
    data class ListedNote(val sku: String, val note: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class UnnamedNote(val sku: String, val note: String? = null)

    data class Open(val sku: String, @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap())
    data class OpenNote(
        val sku: String,
        val note: String? = null,
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    )

    data class OpenCounted(
        val sku: String,
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    ) {
        val note: Int get() = sku.length
    }

    @JsonIgnoreProperties(value = ["note"], allowGetters = true)
    data class OpenCountedGiven(
        val sku: String,
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    ) {
        val note: Int get() = sku.length
    }

    @JsonIncludeProperties("sku", "more")
    data class OpenListed(
        val sku: String,
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    )

    data class HeldOpenListed(@field:JsonIncludeProperties("sku", "more") val held: Open)
    data class TagsListed(@field:JsonIncludeProperties("a") val tags: List<Map<String, String>>)

    @JsonIncludeProperties("a")
    class ListedMap : LinkedHashMap<String, String>()

    class PlainMap : LinkedHashMap<String, String>()

    data class HeldListedMap(val tags: ListedMap = ListedMap())
    data class HeldListedMaps(val tags: List<ListedMap> = emptyList())
    data class HeldPlainMap(val tags: PlainMap = PlainMap())

    data class StatusAlias(@JsonAlias("state") val status: String = "")
    data class UnwrappedStatus(val sku: String, @get:JsonUnwrapped val pay: StatusAlias)
    data class HeldUnwrappedMissingAlias(
        @field:JsonIncludeProperties("sku", "pay", "status") val h: UnwrappedStatus,
    )

    data class HeldUnwrappedMissingName(
        @field:JsonIncludeProperties("sku", "pay") val h: UnwrappedStatus,
    )

    @JsonIncludeProperties("sku", "pay", "status")
    data class UnwrappedListedMissingAlias(val sku: String, @get:JsonUnwrapped val pay: StatusAlias)

    @JsonIncludeProperties("sku", "pay")
    data class UnwrappedListedMissingName(val sku: String, @get:JsonUnwrapped val pay: StatusAlias)

    @JsonIncludeProperties("sku", "pay", "status", "state")
    data class UnwrappedListedAll(val sku: String, @get:JsonUnwrapped val pay: StatusAlias)

    data class OpenHidden(
        val sku: String,
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    ) {
        @get:JsonIgnore
        val note: Int get() = 5
    }

    data class OpenHiddenField(
        val sku: String,
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    ) {
        @field:JsonIgnore
        val note: Int = 5
    }

    data class OpenAliasHidden(
        val sku: String,
        @JsonAlias("note") val remark: String = "",
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    ) {
        @get:JsonIgnore
        val note: String get() = remark
    }

    @JsonIgnoreProperties("note")
    data class OpenHiddenGiven(
        val sku: String,
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    ) {
        @get:JsonIgnore
        val note: Int get() = 5
    }

    data class OpenRemarkOfNote(
        val sku: String,
        @JsonAlias("note") val remark: String = "",
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    )

    data class OpenCountedAlias(
        val sku: String,
        @JsonAlias("note") val remark: String = "",
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    ) {
        val note: String get() = remark
    }

    data class OpenDottedAlias(
        val sku: String,
        @JsonAlias("a.b") val remark: String = "",
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    )

    data class ClosedDottedAlias(val sku: String, @JsonAlias("a.b") val remark: String = "")

    data class OpenAlias(
        @JsonAlias("label") val sku: String,
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap(),
    )

    @JsonIncludeProperties("line")
    data class ListedHolding(val line: Bare)

    @JsonIncludeProperties("line")
    data class ListedHoldingNote(val line: Note)

    data class ListedAt(@field:JsonIncludeProperties("sku") val line: Bare)
    data class ListedAtNote(@field:JsonIncludeProperties("sku", "note") val line: Note)
    data class ListedItems(@field:JsonIncludeProperties("sku") val lines: List<Bare>)
    data class ListedItemsNote(@field:JsonIncludeProperties("sku", "note") val lines: List<Note>)
    data class GivenAt(@field:JsonIgnoreProperties("extra") val line: Bare)
    data class GivenAtNote(@field:JsonIgnoreProperties("extra") val line: Note)
    data class UnnamedAt(@field:JsonIgnoreProperties(ignoreUnknown = true) val lines: List<Bare>)
    data class UnnamedAtNote(@field:JsonIgnoreProperties(ignoreUnknown = true) val lines: List<Note>)

    class OwnReader : ValueDeserializer<Own>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Own =
            Own(Bare(ctxt.readTree(p).path("line").path("sku").stringValue("")))
    }

    @JsonDeserialize(using = OwnReader::class)
    data class Own(val line: Bare)

    class OwnNoteReader : ValueDeserializer<OwnNote>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): OwnNote =
            OwnNote(Note(ctxt.readTree(p).path("line").path("sku").stringValue("")))
    }

    @JsonDeserialize(using = OwnNoteReader::class)
    data class OwnNote(val line: Note)

    data class HoldsOwn(val own: Own)
    data class HoldsOwnNote(val own: OwnNote)

    class ToBare : StdConverter<JsonNode, Bare>() {
        override fun convert(value: JsonNode): Bare = Bare(value.path("sku").stringValue(""))
    }

    class ToNote : StdConverter<JsonNode, Note>() {
        override fun convert(value: JsonNode): Note = Note(value.path("sku").stringValue(""))
    }

    data class Converted(@param:JsonDeserialize(contentConverter = ToBare::class) val lines: List<Bare>)
    data class ConvertedNote(@param:JsonDeserialize(contentConverter = ToNote::class) val lines: List<Note>)

    @JsonDeserialize(builder = Built.Builder::class)
    data class Built(val sku: String) {
        @JsonPOJOBuilder(withPrefix = "")
        class Builder(private val sku: String) {
            fun build() = Built(sku)
        }
    }

    @JsonDeserialize(builder = BuiltNote.Builder::class)
    data class BuiltNote(val sku: String, val note: String?) {
        @JsonPOJOBuilder(withPrefix = "")
        class Builder(private val sku: String, private val note: String? = null) {
            fun build() = BuiltNote(sku, note)
        }
    }

    data class Computes(val sku: String) {
        val line: Bare get() = Bare(sku)
        val held: HeldBare get() = HeldBare(Listed(sku))
    }

    data class HeldBare(val bare: Listed)
    data class HeldListedNote(val bare: ListedNote)
    data class ComputesNote(val sku: String) {
        val line: Note get() = Note(sku)
        val held: HeldListedNote get() = HeldListedNote(ListedNote(sku))
    }

    data class Totals(val sku: String) {
        val total: Bare get() = Bare(sku)
    }

    data class TotalsNeeded(val sku: String) {
        val total: Needed get() = Needed(sku, "")
    }

    private fun completed(type: Class<*>): Manifest =
        SchemaIntrospector(javaClass.classLoader).complete(eventFragment(type))

    private fun refused(before: Class<*>, after: Class<*>): List<ManifestChange> =
        ManifestCompatibility.compare(completed(before), completed(after)).unreadable

    private class Row(val before: Class<*>, val after: Class<*>, vararg val at: String)

    private inline fun <reified B : Any, reified A : Any> row(vararg at: String) =
        Row(B::class.java, A::class.java, *at)

    private fun List<Row>.tests(): List<DynamicTest> = map { row ->
        dynamicTest("${row.before.simpleName} to ${row.after.simpleName}") {
            val changes = refused(row.before, row.after)
            changes.map { it.path.substringAfter(".schema") }.assert().containsExactlyInAnyOrder(*row.at)
            changes.forEach { change ->
                change.pinned.assert().isTrue()
                change.description.assert().contains("Raise the event's @Revision, with its @Upgrade from revision 1")
            }
        }
    }

    @TestFactory
    fun `a stored name that stops being read should be refused where it was`(): List<DynamicTest> = listOf(
        row<Note, Bare>(".note"),
        row<Note, Remark>(".note"),
        // Of one constant: a record that holds it is not one that does not.
        row<NoteOne, Bare>(".note"),
        row<NoteOne, RemarkOne>(".note"),
        row<NoteOneNeeded, RemarkOne>(".note"),
        row<Note, Unnamed>(".note"),
        row<Note, Counted>(".note"),
        row<Dotted, DottedLess>(".a.b"),
        row<Note, Appended>(".note"),
        row<Holding, HoldingLess>(".line.qty", ".lines[].qty", ".by{}.qty"),
        row<Paid, PaidLess>(".pay.anyOf[0].holder"),
        // A name an unwrapped member's class gives up is its own, not the one beside it.
        row<Prefixed, PrefixedOwn>(".qty", ".line_qty"),
        row<Open, Bare>("{}"),
        row<Open, Appended>("{}"),
        // Among what an any-setter took, which gets no name its class computes.
        row<Open, OpenCounted>(".note"),
        row<Open, AppendedCounted>("{}"),
        row<Boxes, BoxesLess>(".box.anyOf[0].a.a"),
        row<BoxOne, BoxOneLess>(".box.anyOf[0].a.a", ".maybe.anyOf[1].a.a"),
    ).tests()

    @TestFactory
    fun `any other change around an alias should be refused`(): List<DynamicTest> = listOf(
        // Dropped, or moved.
        row<RemarkOfNote, Remark>(".note"),
        row<RemarkOfNote, CaptionOfAll>(".note", ".remark"),
        row<RemarkOfNote, GivenRemark>(".note"),
        row<NeededAlias, NeededGiven>(".note"),
        row<ItemOfLine, ItemAndLine>(".line"),
        // The former name used again.
        row<RemarkOfNote, Pair>(".note"),
        row<RemarkOfNote, NoteOfRemark>(".note", ".remark"),
        // On a name stored beside it, or two names on one property.
        row<Pair, RemarkOfNote>(".note"),
        row<Pair, PairOfOne>(".note", ".remark"),
        row<HeldPair, HeldAlias>(".pair", ".two.note"),
        row<Order, OrderAlias>(".status"),
        // On a name given up, computed or passed over.
        row<Note, GivenAlias>(".note"),
        row<Note, IncludedNote>(".note", ".remark"),
        row<Counted, RemarkOfNote>(".note"),
        // Of another type.
        row<Note, RemarkOfNumber>(".note"),
        row<HeldNote, HeldRemark>(".pair", ".two.note"),
        row<Note, TrimmedOfNote>(".note"),
        // In a class Jackson does not read plainly, though every record would read.
        row<Prefixed, PrefixedAlias>(".line_qty", ".line_count"),
        row<PrefixedAlias, PrefixedCount>(".line_qty"),
        row<Open, OpenAlias>(".label"),
    ).tests()

    @TestFactory
    fun `a name given up should stay so`(): List<DynamicTest> = listOf(
        row<Given, Bare>(".note"),
        row<Given, Note>(".note"),
        row<Given, RemarkOfNote>(".note"),
        row<CountedGiven, Counted>(".note"),
        row<BoxesGiven, BoxesLess>(".box.anyOf[0].a.a"),
    ).tests()

    @TestFactory
    fun `a field added to a class Jackson does not read plainly should be refused`(): List<DynamicTest> = listOf(
        row<Unwrapping, UnwrappingNote>(".note"),
        row<Listed, ListedNote>(".note"),
        row<Open, OpenNote>(".note"),
        row<Appended, AppendedNote>(".note"),
        row<ListedAt, ListedAtNote>(".line.note"),
        row<ListedItems, ListedItemsNote>(".lines[].note"),
        row<GivenAt, GivenAtNote>(".line.note"),
        row<HoldsOwn, HoldsOwnNote>(".own.line.note"),
        row<Converted, ConvertedNote>(".lines[].note"),
        row<Built, BuiltNote>(".note"),
        // On either side.
        row<Listed, Note>(".note"),
        row<Bare, ListedNote>(".note"),
        row<Converted, UnnamedAtNote>(".lines[].note"),
        row<UnnamedAt, ConvertedNote>(".lines[].note"),
        // Known to the older class already, which computes it.
        row<Counted, Note>(".note"),
    ).tests()

    @TestFactory
    fun `a name given up, a plain rename and a field added to a plain class should pass`(): List<DynamicTest> = listOf(
        row<Note, Given>(),
        row<Note, GivenRemark>(),
        row<Note, CountedGiven>(),
        row<Holding, HoldingGiven>(),
        row<Paid, PaidGiven>(),
        // The type id beside the object, not in it, is called as the field.
        row<Boxes, BoxesGiven>(),
        row<BoxOne, BoxOneGiven>(),
        row<BoxOne, BoxOneRenamed>(),
        row<Needed, NeededAlias>(),
        row<HeldNote, HeldSame>(),
        row<RemarkOfNote, RemarkOfNote>(),
        row<GivenAlias, GivenAlias>(),
        row<Bare, Note>(),
        row<PaidLess, Paid>(),
        row<HoldingLess, Holding>(),
        // `ignoreUnknown = true` keeps no node from hearing of a field (StateJson).
        row<Unnamed, UnnamedNote>(),
        row<UnnamedAt, UnnamedAtNote>(),
        // A plain class within one that is not.
        row<ListedHolding, ListedHoldingNote>(),
        // A list, of the class or of the property that holds it, that names the former name too, or that is not its own.
        row<RemarkOfNote, IncludedNote>(),
        row<IncludedNote, RemarkOfNote>(),
        row<HeldRemarks, HeldRemarksListedNote>(),
        row<HeldRemarksListedNote, HeldRemarks>(),
        row<HeldDeep, HeldDeepListed>(),
        // What an any-setter's class computes, given up, or gone; and what one that has none computes.
        row<Open, OpenCountedGiven>(),
        row<OpenCounted, Open>(),
        row<Bare, OpenCounted>(),
        row<Appended, AppendedCounted>(),
        // Nothing ever read what a class computes, nor a type id.
        row<Counted, Bare>(),
        row<Computes, ComputesNote>(),
        row<Totals, TotalsNeeded>(),
        row<PaidByCard, PaidAlone>(),
        row<PaidByKind, PaidAlone>(),
    ).tests()

    @TestFactory
    fun `a name that the Manifest says is read and Jackson passes over should stop the build`(): List<DynamicTest> {
        val leftOut = "which an @JsonIncludeProperties list leaves out: name it there"
        val alone = "which gets no name but those of an @JsonIncludeProperties list: drop the list"
        val hidden = "which the class ignores beside its any-setter without naming in @JsonIgnoreProperties: " +
            "drop it or name it in @JsonIgnoreProperties"
        val outer = EventReadsTest::class.java.name
        fun written(owner: String, prop: String, fix: String = "mark its getter @get:JsonIgnore or drop it") =
            "$owner.$prop, which $outer$$owner also writes and does not read: $fix"
        val rows = listOf(
            Triple(IncludedAlias::class.java, "'note' of ", "IncludedAlias.remark, $leftOut"),
            Triple(IncludedLater::class.java, "'note' of ", "IncludedLater.remark, $leftOut"),
            Triple(RemarkListed::class.java, "'note' of ", "RemarkOfNote.remark, $leftOut"),
            Triple(RemarksListed::class.java, "'note' of ", "RemarkOfNote.remark, $leftOut"),
            Triple(
                RecordOfNoteHidden::class.java,
                "'note' of ",
                "RecordOfNoteHidden.remark, which the record has as a property it ignores: drop that one",
            ),
            Triple(OpenListed::class.java, "the any-setter of ", "OpenListed, $alone"),
            Triple(HeldOpenListed::class.java, "the any-setter of ", "Open, $alone"),
            Triple(TagsListed::class.java, "the map ", "TagsListed.tags, $alone"),
            Triple(HeldListedMap::class.java, "the map ", "ListedMap, $alone"),
            Triple(HeldListedMaps::class.java, "the map ", "ListedMap, $alone"),
            Triple(HeldUnwrappedMissingAlias::class.java, "'state' of ", "StatusAlias.status, $leftOut"),
            Triple(UnwrappedListedMissingAlias::class.java, "'state' of ", "StatusAlias.status, $leftOut"),
            Triple(OpenHidden::class.java, "'note' of ", "OpenHidden, $hidden"),
            Triple(OpenHiddenField::class.java, "'note' of ", "OpenHiddenField, $hidden"),
            Triple(OpenAliasHidden::class.java, "'note' of ", "OpenAliasHidden, $hidden"),
            Triple(CountedAlias::class.java, "'note' of ", written("CountedAlias", "remark")),
            Triple(InheritedAlias::class.java, "'note' of ", written("InheritedAlias", "remark")),
            Triple(AssignedAlias::class.java, "'note' of ", written("AssignedAlias", "text")),
            Triple(
                RecordOfNoteCounted::class.java,
                "'note' of ",
                written("RecordOfNoteCounted", "remark", "drop that getter"),
            ),
            Triple(
                OpenCountedAlias::class.java,
                "'note' of ",
                written("OpenCountedAlias", "remark", "drop that getter"),
            ),
        )
        return rows.map { (type, name, told) ->
            dynamicTest(type.simpleName) {
                assertThrows<IllegalStateException> { completed(type) }.message.assert()
                    .contains("shop.plan event Noted (${type.name}): $name$outer$$told.")
            }
        } + listOf(HeldUnwrappedMissingName::class.java, UnwrappedListedMissingName::class.java).map { type ->
            dynamicTest(type.simpleName) {
                assertThrows<IllegalStateException> { completed(type) }.message.assert()
                    .contains("shop.plan event Noted (${type.name}): 'status' of $outer\$StatusAlias.status, $leftOut")
                    .contains("shop.plan event Noted (${type.name}): 'state' of $outer\$StatusAlias.status, $leftOut")
            }
        }
    }

    @Test
    fun `an unwrapped member whose names are all listed builds and reads both names`() {
        completed(UnwrappedListedAll::class.java)
        completed(HeldPlainMap::class.java)
        StateJson.mapper.readValue("""{"sku":"s","status":"ok"}""", UnwrappedListedAll::class.java).assert()
            .isEqualTo(UnwrappedListedAll("s", StatusAlias("ok")))
        StateJson.mapper.readValue("""{"sku":"s","state":"ok"}""", UnwrappedListedAll::class.java).assert()
            .isEqualTo(UnwrappedListedAll("s", StatusAlias("ok")))
    }

    @TestFactory
    fun `what passes should read what was stored`(): List<DynamicTest> = listOf(
        Note("s", "gift") to RemarkOfNote("s", "gift"),
        Note("s", "gift") to RemarkOfNoteField("s", "gift"),
        Note("s", "gift") to RemarkOfNoteHidden("s", "gift"),
        RemarkOfNote("s", "gift") to IncludedNote("s", "gift"),
        Needed("s", "gift") to NeededAlias("s", "gift"),
        HeldNote(Note("s", "gift")) to HeldSame(Note("s", "gift")),
        Paid(Pay.Card("1", "me")) to PaidRenamed(PayRenamed.Card("1", "me")),
        Note("s", "gift") to Given("s"),
        Note("s", "gift") to CountedGiven("s"),
    ).map { (stored, read) ->
        dynamicTest("${stored.javaClass.simpleName} to ${read.javaClass.simpleName}") {
            refused(stored.javaClass, read.javaClass).assert().isEmpty()
            StateJson.mapper.readValue(
                StateJson.mapper.writeValueAsString(stored),
                read.javaClass
            ).assert().isEqualTo(read)
        }
    }

    @Test
    fun `an optional field renamed to a required one should be refused, as records may lack it`() {
        refused(Note::class.java, NeededAlias::class.java).map { it.path.substringAfter(".schema") }.assert()
            .containsExactlyInAnyOrder(".note", ".remark")
    }

    @Test
    fun `the refusal of a lost name should name the class that is to say what becomes of it`() {
        refused(Holding::class.java, HoldingLess::class.java).forEach {
            it.description.assert().contains(
                "records hold 'qty', which ${LineLess::class.java.name} neither reads nor names as given up",
                "or name \"qty\" in @JsonIgnoreProperties on that class",
            )
        }
    }

    @Test
    fun `the refusal of a name an any-setter reads now should not say that its value is lost`() {
        refused(OpenNote::class.java, Open::class.java).single().run {
            path.assert().endsWith(".schema.note")
            description.assert().contains("records hold 'note', which", "any-setter").doesNotContain("lost")
        }
        // Open for what a writer adds (`@JsonAppend`), which nothing reads.
        refused(Note::class.java, Appended::class.java).single().description.assert()
            .contains("lost").doesNotContain("any-setter")
        // Nor does one get a name its class computes.
        refused(Open::class.java, OpenCounted::class.java).single().description.assert()
            .contains("records may hold 'note', which", "lost").doesNotContain("any-setter")
    }

    @Test
    fun `the refusal of a field added should name each kind of class that is not read plainly`() {
        refused(Listed::class.java, ListedNote::class.java).single().description.assert().contains(
            "field added to ${ListedNote::class.java.name}, which Jackson does not read plainly",
            "(a @JsonUnwrapped member, @JsonIncludeProperties, @JsonAppend, an any-setter, a reader or converter of its own, ",
            "or names in @JsonIgnoreProperties on the property that holds it)",
        )
    }

    @Test
    fun `a new revision should let every such change pass`() {
        val raised = completed(Remark::class.java).let { built ->
            val context = built.contexts.single()
            val aggregate = context.aggregates.single()
            val events = aggregate.events.map { it.copyWith(revision = 2) }
            built.copyWith(
                contexts = listOf(context.copyWith(aggregates = listOf(aggregate.copyWith(events = events))))
            )
        }
        ManifestCompatibility.compare(completed(Pair::class.java), raised).unreadable.assert().isEmpty()
    }

    @TestFactory
    fun `a schema should say how its class is read`(): List<DynamicTest> = listOf(
        Note::class.java to emptyMap(),
        Given::class.java to mapOf(GIVEN_UP to listOf("note")),
        CountedGiven::class.java to mapOf(GIVEN_UP to listOf("note")),
        RemarkOfNote::class.java to mapOf(ALIAS to mapOf("remark" to listOf("note"))),
        RemarkOfNoteField::class.java to mapOf(ALIAS to mapOf("remark" to listOf("note"))),
        Unnamed::class.java to emptyMap(),
        UnnamedAt::class.java to emptyMap(),
        Listed::class.java to mapOf(READER to "partial"),
        IncludedNote::class.java to mapOf(ALIAS to mapOf("remark" to listOf("note")), READER to "partial"),
        RecordOfNote::class.java to mapOf(ALIAS to mapOf("remark" to listOf("note"))),
        GivenAliasDerived::class.java to
            mapOf(GIVEN_UP to listOf("note"), ALIAS to mapOf("remark" to listOf("note"))),
        ComputedOfNote::class.java to emptyMap(),
        DerivedOfNote::class.java to mapOf(GIVEN_UP to listOf("remark")),
        Appended::class.java to mapOf(READER to "partial"),
        Open::class.java to emptyMap(),
        Built::class.java to mapOf(READER to "own"),
        OwnNote::class.java to mapOf(READER to "own"),
    ).map { (type, said) ->
        dynamicTest(type.simpleName) {
            defOf(completed(type), type).filterKeys { it in setOf(GIVEN_UP, ALIAS, READER) }.assert().isEqualTo(said)
        }
    }

    @Test
    fun `what the public port serves should not say how a class is read`() {
        listOf(Given::class.java, RemarkOfNote::class.java, Listed::class.java).forEach { type ->
            val served = ManifestJson.pretty(ManifestTree.write(completed(type).withoutClassNames()))
            served.assert().contains("sku").doesNotContain(GIVEN_UP, ALIAS, READER)
        }
    }

    /** The refusals of a build of [row]'s classes over a baseline carrying [lostNames]. */
    private fun recorded(row: Row, lostNames: LostNames): List<String> {
        val (last, now) = completed(row.before) to completed(row.after)
        return ManifestCompatibility.compare(last, now, emptyList(), "baseline", "current", lostNames)
            .unreadable.map { it.path.substringAfter(".schema") }.distinct()
    }

    @TestFactory
    fun `a name in lostNames should stay unread, and refuse any property or alias reading it`(): List<DynamicTest> {
        fun lostOn(type: Class<*>, vararg names: String) = LostNames(classes = mapOf(type.name to names.toSet()))
        return listOf(
            // Still absent, computed, or explicitly given up -> passes.
            Triple(row<Bare, Bare>(), Bare::class.java, "note"),
            Triple(row<Bare, Given>(), Bare::class.java, "note"),
            Triple(row<Bare, Counted>(), Bare::class.java, "note"),
            Triple(row<Counted, Counted>(), Counted::class.java, "note"),
            Triple(row<Counted, CountedGiven>(), Counted::class.java, "note"),
            Triple(row<Open, Open>(), Open::class.java, "note"),
            Triple(row<OpenHiddenGiven, OpenHiddenGiven>(), OpenHiddenGiven::class.java, "note"),
            // Read back as a real property or alias -> refused at any type (including on open classes).
            Triple(row<Bare, Note>(".note"), Bare::class.java, "note"),
            Triple(row<Bare, RemarkOfNote>(".note"), Bare::class.java, "note"),
            Triple(row<Bare, NeededAlias>(".note", ".remark"), Bare::class.java, "note"),
            Triple(row<Bare, GivenAlias>(".note"), Bare::class.java, "note"),
            Triple(row<Listed, ListedNote>(".note"), Listed::class.java, "note"),
            Triple(row<Remark, OpenRemarkOfNote>(".note"), Remark::class.java, "note"),
            Triple(row<Remark, OpenDottedAlias>(".a.b"), Remark::class.java, "a.b"),
            Triple(row<Remark, ClosedDottedAlias>(".a.b"), Remark::class.java, "a.b"),
            // Nested value class carrying a lost name.
            Triple(row<HoldingLess, Holding>(".line.qty", ".lines[].qty", ".by{}.qty"), LineLess::class.java, "qty"),
            // Recursive type carrying a lost name.
            Triple(row<NodeLess, Node>(".note", ".child.note"), NodeLess::class.java, "note"),
        ).map { (row, owner, name) ->
            dynamicTest("$name on ${owner.simpleName}, ${row.before.simpleName} to ${row.after.simpleName}") {
                recorded(row, lostOn(owner, name)).assert().containsExactlyInAnyOrder(*row.at)
            }
        }
    }

    @Test
    fun `a rename should be recorded in defs and pass from then on`() {
        val now = completed(RemarkOfNote::class.java)
        val comparison = ManifestCompatibility.compareForBaseline(
            completed(Note::class.java),
            now,
            emptyList(),
            "baseline",
            "current",
        )
        comparison.lostNames.isEmpty().assert().isTrue()
        ManifestCompatibility.compare(now, now, emptyList(), "baseline", "current", comparison.lostNames)
            .changes.assert().isEmpty()
    }

    /** The baseline and the build's Manifest of one service, and the gate's two ends over them. */
    private class Gate(directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        private val current = File(directory, "build/manifest.json")
        private val report = File(directory, "build/report.txt")

        fun build(manifest: Manifest) =
            ManifestJson.write(manifest.copyWith(service = ServiceInfo("shop-service", "10.0.0-rc.1")), current)

        fun record(discardHistory: Boolean = false, warn: (String) -> Unit = {}) =
            ManifestTools.recordBaseline(current, baseline, false, report, "shop", emptyList(), discardHistory, warn)

        fun check() = ManifestTools.checkCompatibility(baseline, current, report, "shop")
    }

    @TestFactory
    fun `a change that is recorded should pass, unchanged, from then on`(@TempDir directory: File): List<DynamicTest> =
        listOf(
            row<ComputesNote, Computes>() to null,
            row<ComputesNote, Computes>() to Bare::class.java,
            row<Holding, HoldingGiven>() to null,
            row<HeldNote, HeldSame>() to null,
        ).map { (row, next) ->
            val releases = listOfNotNull(row.before, row.after, next)
            dynamicTest(releases.joinToString(" to ") { it.simpleName }) {
                val gate = Gate(File(directory, releases.joinToString("-") { it.simpleName }))
                (releases + releases.last()).forEach {
                    gate.build(completed(it))
                    gate.record()
                    gate.check().assert().isZero()
                }
            }
        }

    /** [type]'s build as a Wow of generator revision 1 recorded it (without x-wow-given-up/alias/reader). */
    private fun earlier(type: Class<*>): Baseline {
        fun unsaid(node: Any?): Any? = when (node) {
            is Map<*, *> -> (node - setOf(GIVEN_UP, ALIAS, READER)).mapValues { unsaid(it.value) }
            is List<*> -> node.map(::unsaid)
            else -> node
        }
        val manifest = completed(type).let { it.copyWith(defs = it.defs.mapValues { (_, def) -> unsaid(def) }) }
        return Baseline.of(manifest, 10, generatorRevision = 1)
    }

    @TestFactory
    fun `an unchanged class should pass over a baseline that does not say how it is read`(
        @TempDir directory: File,
    ): List<DynamicTest> = listOf(
        IncludedNote::class.java,
        UnwrappedListedAll::class.java,
        OpenAlias::class.java,
        OpenRemarkOfNote::class.java,
        Appended::class.java,
        OrderAlias::class.java,
        PrefixedAlias::class.java,
        CaptionOfAll::class.java,
        GivenAlias::class.java,
        CountedGiven::class.java,
        RemarkOfNote::class.java,
        Given::class.java,
        HeldGiven::class.java,
        Computes::class.java,
        Own::class.java,
    ).map { type ->
        dynamicTest(type.simpleName) {
            val gate = Gate(File(directory, type.simpleName))
            earlier(type).write(gate.baseline)
            gate.build(completed(type))
            assertThrows<IllegalStateException> { gate.check() }.message.assert().contains(
                "run updateWowManifestBaseline",
            )
            gate.record()
            gate.check().assert().isZero()
        }
    }

    @TestFactory
    fun `a change should be refused over a baseline that does not say how a class is read, too`(
        @TempDir directory: File,
    ): List<DynamicTest> = listOf(
        row<Note, Bare>("note"),
        row<Pair, RemarkOfNote>("note"),
        row<Counted, RemarkOfNote>("note"),
        row<Holding, HoldingLess>("line.qty", "lines[].qty", "by{}.qty"),
    ).map { row ->
        dynamicTest("${row.before.simpleName} to ${row.after.simpleName}") {
            val gate = Gate(File(directory, row.before.simpleName))
            earlier(row.before).write(gate.baseline)
            gate.build(completed(row.after))
            val message = assertThrows<IllegalStateException> { gate.record() }.message
            row.at.forEach { message.assert().contains("events[Noted].schema.$it: ") }
        }
    }

    @Test
    fun `what gives a computed property up should read what was stored before`() {
        val stored = StateJson.mapper.writeValueAsString(Note("s", "old"))
        listOf(CountedGiven("s"), Given("s")).forEach {
            StateJson.mapper.readValue(stored, it.javaClass).assert().isEqualTo(it)
        }
    }

    @TestFactory
    fun `a former name an earlier baseline does not tell of should be warned of, once`(
        @TempDir directory: File,
    ): List<DynamicTest> = listOf(
        row<Order, OrderAlias>("status"),
        row<Appended, AppendedCounted>(),
        row<ComputesNote, Computes>(),
    ).map { row ->
        dynamicTest("${row.before.simpleName} to ${row.after.simpleName}") {
            val gate = Gate(File(directory, "${row.before.simpleName}-${row.after.simpleName}"))
            earlier(row.before).write(gate.baseline)
            gate.build(completed(row.after))
            val told = List(2) { mutableListOf<String>().also { gate.record(warn = it::add) } }
            told.first().filter { "@JsonAlias" in it }.map { it.substringAfter(".schema.").substringBefore(':') }
                .assert().containsExactly(*row.at)
            told.last().assert().isEmpty()
        }
    }

    private companion object {
        const val GIVEN_UP = "x-wow-given-up"
        const val ALIAS = "x-wow-json-alias"
        const val READER = "x-wow-json-reader"
    }
}
