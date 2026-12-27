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
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnheldEventMembers
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder

/** Entries of names the class has no property of, written and read back. */
abstract class UsOpen {
    private val extra = linkedMapOf<String, String>()

    @JsonAnyGetter
    fun extra(): Map<String, String> = extra

    @JsonAnySetter
    fun put(name: String, value: String) {
        extra[name] = value
    }
}

/** A previous price beside a paired any-setter, which never gets it. */
class UsOpenPrice(val sku: String = "") : UsOpen() {
    @JsonProperty(access = READ_ONLY)
    var previous: Long = 0
}

/** The same, given at construction. */
class UsOpenTotal(val sku: String = "", @JsonProperty(access = READ_ONLY) val total: Long = 0) : UsOpen()

/** An ignored note beside a paired any-setter. */
class UsOpenNote(val sku: String = "") : UsOpen() {
    @JsonIgnore
    var note: String = ""
}

/** An ignored note given at construction, beside a creator's parameter that sets another member. */
class UsBridgedNote(@JsonIgnore val note: String = "", label: String = "") {
    private var current: String = label
    val label: String get() = current
}

/** A note its any-setter reads back, of the entry its any-getter writes. */
class UsRestoredByEntries(val sku: String = "") {
    @JsonProperty(access = READ_ONLY)
    var note: String = ""

    @JsonAnyGetter
    fun entries(): Map<String, String> = mapOf("written" to note)

    @JsonAnySetter
    fun put(name: String, value: String) {
        if (name == "written") note = value
    }
}

/** A previous price beside a setter of no field of its own, which sets another member. */
class UsBridgedPrice(sku: String = "") {
    private var current: String = sku

    @JsonProperty(access = READ_ONLY)
    var previous: Long = 0

    var label: String
        get() = current
        set(value) {
            current = value
        }
}

/** A previous price a setter of no field of its own reads back. */
class UsRestoredBySetter(val sku: String = "") {
    @JsonProperty(access = READ_ONLY)
    var previous: Long = 0

    var former: Long
        get() = previous
        set(value) {
            previous = value
        }
}

/** A total given at construction, beside a creator's parameter that sets another member. */
class UsBridgedTotal(@JsonProperty(access = READ_ONLY) val total: Long = 0, label: String = "") {
    private var current: String = label
    val label: String get() = current
}

/** A total a creator's parameter of another name reads back. */
class UsRestoredByCreator(@JsonProperty(access = READ_ONLY) val total: Long = 0) {
    val sum: Long get() = total

    companion object {
        @JvmStatic
        @JsonCreator
        fun of(@JsonProperty("sum") sum: Long): UsRestoredByCreator = UsRestoredByCreator(sum)
    }
}

/** A total beside a paired any-setter, in an event the probe cannot build. */
class UsUnbuiltTotal(val code: UpCode, @JsonProperty(access = READ_ONLY) val total: Long = 0) : UsOpen()

abstract class UsTotalled(@JsonProperty(access = READ_ONLY) val total: Long) : UsOpen()

/** A total its superclass's constructor is given, beside a paired any-setter. */
class UsInherited(val sku: String = "", total: Long = 0) : UsTotalled(total)

/** A line whose mark a holder's ignorals or inclusions leave out. */
data class UsLine(val sku: String = "") {
    var mark: String = ""
}

/** #10025's holder: its ignorals write the line's mark and do not read it back. */
class UsHolder(@JsonIgnoreProperties(value = ["mark"], allowGetters = true) val line: UsLine = UsLine())

class UsIgnoringHolder(@JsonIgnoreProperties("mark") val line: UsLine = UsLine())

class UsIncludingHolder(@JsonIncludeProperties("sku") val line: UsLine = UsLine())

/** A line whose mark its holder leaves out, beside a paired any-setter. */
class UsOpenLine(val sku: String = "") : UsOpen() {
    var mark: String = ""
}

class UsOpenHolder(@JsonIgnoreProperties(value = ["mark"], allowGetters = true) val line: UsOpenLine = UsOpenLine())

/** A holder whose inclusions leave out nothing Jackson writes: the size is none of its properties. */
class UsSizeHolder(@JsonIncludeProperties("sku") val held: JavaComputedSize)

/** A count its class's ignorals write and do not read back, which its builder reads back by another name. */
@JsonIgnoreProperties(value = ["count"], allowGetters = true)
@JsonDeserialize(builder = UsBuilt.Builder::class)
class UsBuilt(val code: UpCode) {
    var count: Int = 0
    val total: Int get() = count

    @JsonPOJOBuilder
    class Builder {
        private lateinit var code: UpCode
        private var total = 0

        fun withCode(value: UpCode): Builder = apply { code = value }

        fun withTotal(value: Int): Builder = apply { total = value }

        fun build(): UsBuilt = UsBuilt(code).also { it.count = total }
    }
}

/** A note given at construction that the class's own ignorals write and do not read back. */
@JsonIgnoreProperties(value = ["note"], allowGetters = true)
data class UsNoted(val sku: String = "", @get:JsonProperty val note: String = "")

/** A note the class's own ignorals write and do not read back, in a class the probe cannot build. */
@JsonIgnoreProperties(value = ["note"], allowGetters = true)
class UsUnbuiltNoted(val code: UpCode) {
    var note: String = ""
}

/** A note given at construction that the class's ignorals write, in a class read through a builder that never reads it. */
@JsonIgnoreProperties(value = ["note"], allowGetters = true)
@JsonDeserialize(builder = UsBuiltNoted.Builder::class)
class UsBuiltNoted(val sku: String = "", val note: String = "") {
    @JsonPOJOBuilder
    class Builder {
        private var sku = ""

        fun withSku(value: String): Builder = apply { sku = value }

        fun build(): UsBuiltNoted = UsBuiltNoted(sku)
    }
}

/** A holder whose inclusions leave out a size the held class's constructor computes and a getter writes. */
class UsSizedHolder(@JsonIncludeProperties("sku") val held: JavaSizedLine)

/**
 * An event's member Wow's JSON writes and never reads back is refused wherever the mark that says so stands: the
 * holder's `@JsonIgnoreProperties(allowGetters = true)` and the class's own (#10025), and its own read-only mark beside
 * a paired any-setter or a bridging setter or creator (#10024), which reads back other members than this one. A round
 * trip of an instance tells the two apart; where the build can make none, the member stays accepted. Each refused shape
 * builds on `main`.
 */
class UnreadEventMemberSitesTest {
    /** An [event] whose [member], which [of] reads, the event a replay reads back does not hold, and [why]. */
    class Row(val event: Any, val member: String, val why: String, val of: (Any) -> Any?) {
        override fun toString(): String = "${event.javaClass.simpleName}#$member ($why)"
    }

    @ParameterizedTest
    @MethodSource("refused")
    fun `an event's member a replay does not read back is refused`(row: Row) {
        row.of(logOf(row.event)).assert().isNotEqualTo(row.of(row.event))

        problemsOf(row.event.javaClass).assert().containsExactly(row.member to row.why)
    }

    @Test
    fun `a member an any-setter, a setter or a creator reads back under another name is accepted`() {
        logOf(UsRestoredByEntries("a").apply { note = "kept" }).note.assert().isEqualTo("kept")
        logOf(UsRestoredBySetter("a").apply { previous = 5 }).previous.assert().isEqualTo(5)
        logOf(UsRestoredByCreator(5)).total.assert().isEqualTo(5)

        listOf(UsRestoredByEntries::class, UsRestoredBySetter::class, UsRestoredByCreator::class).forEach {
            problemsOf(it.java).assert().isEmpty()
        }
    }

    @Test
    fun `a member Jackson makes no property of is not left out by its holder`() {
        logOf(UsSizeHolder(JavaComputedSize("abc"))).held.size().assert().isEqualTo(3)

        problemsOf(UsSizeHolder::class.java).assert().isEmpty()
    }

    @Test
    fun `a final field a holder leaves out is refused, though its constructor computes it`() {
        logOf(UsSizedHolder(JavaSizedLine("abc"))).held.size.assert().isEqualTo(3)

        problemsOf(UsSizedHolder::class.java).assert().containsExactly("size" to "EXCLUDED")
    }

    @Test
    fun `a member a builder reads back by another name is accepted`() {
        logOf(UsBuilt(UpCode("ABC")).apply { count = 4 }).count.assert().isEqualTo(4)

        problemsOf(UsBuilt::class.java).assert().isEmpty()
        UnheldStateMembers.problems("s", UsBuilt::class.java, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `a member that may be read back, in an event the build cannot probe, is warned of`() {
        logOf(UsUnbuiltTotal(UpCode("ABC"), 5)).total.assert().isEqualTo(0)

        val warnings = mutableListOf<String>()
        UnheldEventMembers.problems("e", UsUnbuiltTotal::class.java, WrittenModels(), warnings::add).assert().isEmpty()
        warnings.assert().hasSize(1)
        warnings.single().assert().contains(UsUnbuiltTotal::class.java.name, "code")
    }

    @Test
    fun `a value with a custom reader in an event is probed — refused when losing a var or val, accepted when kept, warned when unbuildable`() {
        logOf(UsCustomLostVarHolder().apply { tag.seen = 3 }).tag.seen.assert().isEqualTo(0)
        problemsOf(UsCustomLostVarHolder::class.java).assert().containsExactly("seen" to "IGNORED")

        logOf(UsCustomLostValHolder(UsCustomLostVal("ok", 7))).tag.seen.assert().isEqualTo(0)
        problemsOf(UsCustomLostValHolder::class.java).assert().containsExactly("seen" to "IGNORED")

        problemsOf(UsCustomLostReasonsHolder::class.java).assert()
            .containsExactlyInAnyOrder("writtenOnly" to "UNREAD", "excluded" to "EXCLUDED")

        logOf(UsCustomKeptHolder(UsCustomKept("ok", 7).apply { extra = 9 })).tag.let {
            it.seen.assert().isEqualTo(7)
            it.extra.assert().isEqualTo(9)
        }
        problemsOf(UsCustomKeptHolder::class.java).assert().isEmpty()

        val warnings = mutableListOf<String>()
        UnheldEventMembers.problems("e", UsCustomUnbuiltHolder::class.java, WrittenModels(), warnings::add)
            .assert().isEmpty()
        warnings.assert().hasSize(1)
        warnings.single().assert().contains(UsCustomUnbuilt::class.java.name, "code")

        problemsOf(UsCustomHolderIgnored::class.java).assert().containsExactly("seen" to "IGNORED")

        // Private-constructor custom-read value whose reader maps unknown synthetic strings to a fallback constant
        // warns (#10389) instead of falsely refusing, while an @JsonIgnore member or a second dropped member when
        // another member survives is still refused.
        val fallbackWarnings = mutableListOf<String>()
        UnheldEventMembers.problems("e", UsCustomFallbackHolder::class.java, WrittenModels(), fallbackWarnings::add)
            .assert().isEmpty()
        fallbackWarnings.assert().hasSize(1)
        fallbackWarnings.single().assert().contains("${UsCustomFallback::class.java.name}#code")
        problemsOf(UsCustomFallbackIgnoredHolder::class.java).assert().containsExactly("secret" to "IGNORED")
        problemsOf(UsCustomPartialFallbackHolder::class.java).assert().containsExactly("note" to "UNREAD")
    }

    @JsonDeserialize(using = UsCustomLostVarReader::class)
    class UsCustomLostVar(val name: String = "n") {
        @JsonIgnore
        var seen: Int = 0
    }

    class UsCustomLostVarReader : ValueDeserializer<UsCustomLostVar>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UsCustomLostVar =
            UsCustomLostVar(ctxt.readTree(p).path("name").asString(""))
    }

    class UsCustomLostVarHolder(val id: String = "i", val tag: UsCustomLostVar = UsCustomLostVar())

    @JsonDeserialize(using = UsCustomLostValReader::class)
    class UsCustomLostVal(val name: String = "n", @JsonIgnore val seen: Int = 0)

    class UsCustomLostValReader : ValueDeserializer<UsCustomLostVal>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UsCustomLostVal =
            UsCustomLostVal(ctxt.readTree(p).path("name").asString(""))
    }

    class UsCustomLostValHolder(val tag: UsCustomLostVal = UsCustomLostVal())

    @JsonDeserialize(using = UsCustomLostReasonsReader::class)
    @JsonIncludeProperties("name", "writtenOnly")
    class UsCustomLostReasons(val name: String = "n", val writtenOnly: Int = 0, val excluded: Int = 0)

    class UsCustomLostReasonsReader : ValueDeserializer<UsCustomLostReasons>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UsCustomLostReasons =
            UsCustomLostReasons(ctxt.readTree(p).path("name").asString(""))
    }

    class UsCustomLostReasonsHolder(val tag: UsCustomLostReasons = UsCustomLostReasons())

    @JsonDeserialize(using = UsCustomKeptReader::class)
    class UsCustomKept(val name: String = "n", val seen: Int = 0) {
        var extra: Int = 0
    }

    class UsCustomKeptReader : ValueDeserializer<UsCustomKept>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UsCustomKept {
            val tree: JsonNode = ctxt.readTree(p)
            return UsCustomKept(tree.path("name").asString(""), tree.path("seen").asInt(0)).apply {
                extra = tree.path("extra").asInt(0)
            }
        }
    }

    class UsCustomKeptHolder(val tag: UsCustomKept = UsCustomKept())

    @JsonDeserialize(using = UsCustomUnbuiltReader::class)
    class UsCustomUnbuilt(val code: UpCode) {
        @JsonIgnore
        var seen: Int = 0
    }

    class UsCustomUnbuiltReader : ValueDeserializer<UsCustomUnbuilt>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UsCustomUnbuilt =
            UsCustomUnbuilt(UpCode("ABC"))
    }

    class UsCustomUnbuiltHolder(val tag: UsCustomUnbuilt)

    class UsCustomHolderIgnored(
        @field:JsonIgnoreProperties("seen")
        val tag: UsCustomKept = UsCustomKept(),
    )

    @JsonDeserialize(using = UsCustomFallbackReader::class)
    class UsCustomFallback private constructor(val code: String) {
        companion object {
            val OPEN = UsCustomFallback("OPEN")
            val UNKNOWN = UsCustomFallback("UNKNOWN")
            fun of(code: String): UsCustomFallback = if (code == "OPEN") OPEN else UNKNOWN
        }
    }

    class UsCustomFallbackReader : ValueDeserializer<UsCustomFallback>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UsCustomFallback =
            UsCustomFallback.of(ctxt.readTree(p).path("code").asString(""))
    }

    class UsCustomFallbackHolder(val status: UsCustomFallback = UsCustomFallback.OPEN)

    @JsonDeserialize(using = UsCustomFallbackIgnoredReader::class)
    class UsCustomFallbackIgnored private constructor(val code: String, @JsonIgnore val secret: String) {
        companion object {
            val UNKNOWN = UsCustomFallbackIgnored("UNKNOWN", "")
            fun of(code: String): UsCustomFallbackIgnored =
                if (code == "OPEN") UsCustomFallbackIgnored("OPEN", "") else UNKNOWN
        }
    }

    class UsCustomFallbackIgnoredReader : ValueDeserializer<UsCustomFallbackIgnored>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UsCustomFallbackIgnored =
            UsCustomFallbackIgnored.of(ctxt.readTree(p).path("code").asString(""))
    }

    class UsCustomFallbackIgnoredHolder(val status: UsCustomFallbackIgnored = UsCustomFallbackIgnored.UNKNOWN)

    @JsonDeserialize(using = UsCustomPartialFallbackReader::class)
    class UsCustomPartialFallback private constructor(val label: String, val note: String) {
        companion object {
            fun of(label: String): UsCustomPartialFallback = UsCustomPartialFallback(label, "DROPPED")
        }
    }

    class UsCustomPartialFallbackReader : ValueDeserializer<UsCustomPartialFallback>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UsCustomPartialFallback =
            UsCustomPartialFallback.of(ctxt.readTree(p).path("label").asString(""))
    }

    class UsCustomPartialFallbackHolder(
        val tag: UsCustomPartialFallback = UsCustomPartialFallback.of("init"),
    )

    @Test
    fun `a state's member its class's ignorals do not read back is refused where the build cannot probe it`() {
        val state = UsUnbuiltNoted(UpCode("ABC")).apply { note = "kept" }
        logOf(state).note.assert().isEqualTo("")

        UnheldStateMembers.problems("s", UsUnbuiltNoted::class.java, WrittenModels()).map { it.name to it.why.name }
            .assert().containsExactly("note" to "UNREAD")
    }

    private fun problemsOf(event: Class<*>): List<Pair<String, String>> =
        UnheldEventMembers.problems("e", event, WrittenModels()).map { it.name to it.why.name }

    companion object {
        private fun <T : Any> logOf(value: T): T =
            StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(value), value.javaClass)

        private fun marked() = UsLine("a").apply { mark = "kept" }

        @JvmStatic
        fun refused(): List<Row> = listOf(
            Row(UsOpenPrice("a").apply { previous = 5 }, "previous", "UNREAD") { (it as UsOpenPrice).previous },
            Row(UsOpenTotal("a", 5), "total", "UNREAD") { (it as UsOpenTotal).total },
            Row(UsInherited("a", 5), "total", "UNREAD") { (it as UsInherited).total },
            Row(JavaOpenTotal("a", 5L), "total", "UNREAD") { (it as JavaOpenTotal).total },
            Row(UsOpenNote("a").apply { note = "kept" }, "note", "IGNORED") { (it as UsOpenNote).note },
            Row(UsBridgedPrice("a").apply { previous = 5 }, "previous", "UNREAD") { (it as UsBridgedPrice).previous },
            Row(UsBridgedTotal(5, "a"), "total", "UNREAD") { (it as UsBridgedTotal).total },
            Row(UsBridgedNote("kept", "a"), "note", "IGNORED") { (it as UsBridgedNote).note },
            Row(UsHolder(marked()), "mark", "UNREAD") { (it as UsHolder).line.mark },
            Row(UsOpenHolder(UsOpenLine("a").apply { mark = "kept" }), "mark", "UNREAD") {
                (it as UsOpenHolder).line.mark
            },
            Row(UsIgnoringHolder(marked()), "mark", "IGNORED") { (it as UsIgnoringHolder).line.mark },
            Row(UsIncludingHolder(marked()), "mark", "EXCLUDED") { (it as UsIncludingHolder).line.mark },
            Row(UsNoted("a", "kept"), "note", "UNREAD") { (it as UsNoted).note },
            Row(UsBuiltNoted("a", "kept"), "note", "UNREAD") { (it as UsBuiltNoted).note },
            Row(UsUnbuiltNoted(UpCode("ABC")).apply { note = "kept" }, "note", "UNREAD") {
                (it as UsUnbuiltNoted).note
            },
            // #10027's shape, held by an event.
            Row(JavaTransientCount(UpCode("ABC")).apply { inc() }, "count", "UNREAD") {
                (it as JavaTransientCount).count
            },
        )
    }
}
