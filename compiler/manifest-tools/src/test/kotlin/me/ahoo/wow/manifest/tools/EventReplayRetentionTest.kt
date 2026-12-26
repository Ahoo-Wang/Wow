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
import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnheldEventMembers
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** Shape 1 (#10175): a val given at construction excluded by its class's `@JsonIncludeProperties`. */
@JsonIncludeProperties("sku")
class ErExcludedVal(val sku: String = "", val note: String = "")

@JsonIgnoreType
class ErTrace(val at: Long = 0)

/** Shape 1 (#10175): a val given at construction whose type is marked `@JsonIgnoreType`. */
class ErTracedVal(val sku: String = "", val trace: ErTrace? = null)

/** Positive control: a renamed val whose wire name is listed in `@JsonIncludeProperties`. */
@JsonIncludeProperties("sku", "wire")
class ErRenamedIncludedVal(val sku: String = "", @param:JsonProperty("wire") val note: String = "")

/** An explicitly `@JsonIgnore`d val whose name appears in `@JsonIncludeProperties`: refused as `IGNORED`. */
@JsonIncludeProperties("sku", "note")
class ErIncludedIgnoredVal(val sku: String = "", @JsonIgnore val note: String = "")

/** Shape 2 + 3 (#10175): an inherited val omitted when null beside a non-null default via a renamed subclass param. */
open class ErPartialBase(
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val note: String? = "WELCOME",
)

class ErPartialSub(val sku: String = "", memo: String? = "WELCOME") : ErPartialBase(memo)

/** Positive control: a non-constructor body val derived from constructor arguments under `@JsonIncludeProperties`. */
@JsonIncludeProperties("sku")
class ErDerivedVal(val sku: String = "") {
    val size: Int = sku.length
}

/** Shape 2 (#10175): a val omitted when null beside a non-null default. */
class ErNonNullVal(
    val sku: String = "",
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val note: String? = "WELCOME",
)

/** Shape 2 (#10175): a val omitted when empty beside a non-empty default. */
class ErNonEmptyVal(
    val sku: String = "",
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val note: String = "WELCOME",
)

/** Shape 2 (#10175): a val omitted when default (0) beside a non-zero default. */
class ErNonDefaultVal(
    val sku: String = "",
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
    val count: Int = 5,
)

/** Shape 2 (#10175): a val whose null input is replaced with empty on replay. */
class ErAsEmptyNullVal(
    val sku: String = "",
    @param:JsonSetter(nulls = Nulls.AS_EMPTY)
    val note: String? = null,
)

/** Shape 2 (#10175): a var omitted when null beside a non-null default. */
class ErNonNullVar(val sku: String = "") {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var note: String? = "WELCOME"
}

/** Shape 2 (#10175): a var whose null input is skipped beside a non-null default. */
class ErSkipNullVar(val sku: String = "") {
    @JsonSetter(nulls = Nulls.SKIP)
    var note: String? = "WELCOME"
}

/** Shape 2 (#10175): a var whose null input is replaced with empty on replay. */
class ErAsEmptyNullVar(val sku: String = "") {
    @JsonSetter(nulls = Nulls.AS_EMPTY)
    var note: String? = null
}

/** Positive control: `NON_NULL` beside a `null` default round-trips losslessly. */
class ErHarmlessNonNullVal(
    val sku: String = "",
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val note: String? = null,
)

/** Positive control: `NON_EMPTY` beside an empty default round-trips losslessly. */
class ErHarmlessNonEmptyVal(
    val sku: String = "",
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val tags: List<String> = emptyList(),
)

/** Positive control: `NON_NULL` var beside a `null` default round-trips losslessly. */
class ErHarmlessNonNullVar(val sku: String = "") {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    var note: String? = null
}

/** Shape 3 (#10175): a superclass val forwarded via a renamed subclass parameter beside a paired any-setter. */
class ErRenamedInherited(val sku: String = "", amount: Long = 0) : UsTotalled(amount)

/** Positive control: a superclass val beside a paired any-setter whose creator reads it back under another name. */
class ErRestoredInherited(val sku: String = "", amount: Long = 0) : UsTotalled(amount) {
    val sum: Long get() = total

    companion object {
        @JvmStatic
        @JsonCreator
        fun of(@JsonProperty("sku") sku: String, @JsonProperty("sum") sum: Long): ErRestoredInherited =
            ErRestoredInherited(sku, sum)
    }
}

/**
 * Event replay retention checks for #10175:
 * 1. `val`s given at construction that their class excludes via `@JsonIncludeProperties` or `@JsonIgnoreType`;
 * 2. values omitted for some inputs (`@JsonInclude`) or altered on null (`@JsonSetter(nulls = ...)`) beside a default;
 * 3. read-only or ignored superclass `val`s and Java fields beside a paired any-setter or bridging creator.
 */
class EventReplayRetentionTest {
    class Row(val event: Any, val member: String, val why: String, val of: (Any) -> Any?) {
        override fun toString(): String = "${event.javaClass.simpleName}#$member ($why)"
    }

    @ParameterizedTest
    @MethodSource("refused")
    fun `an event value lost on replay is refused`(row: Row) {
        row.of(logOf(row.event)).assert().isNotEqualTo(row.of(row.event))

        problemsOf(row.event.javaClass).assert().containsExactly(row.member to row.why)
    }

    @Test
    fun `lossless and restored event shapes are accepted`() {
        logOf(ErRenamedIncludedVal("a", "kept")).note.assert().isEqualTo("kept")
        logOf(ErDerivedVal("abc")).size.assert().isEqualTo(3)
        logOf(ErHarmlessNonNullVal("a", null)).note.assert().isNull()
        logOf(ErHarmlessNonEmptyVal("a", emptyList())).tags.assert().isEmpty()
        logOf(ErHarmlessNonNullVar("a").apply { note = null }).note.assert().isNull()
        logOf(ErRestoredInherited("a", 7)).total.assert().isEqualTo(7)
        logOf(JavaEventRetentionFixtures.JavaRestoredOpenTotal("a", 7L)).total.assert().isEqualTo(7L)
        logOf(JavaEventRetentionFixtures.JavaOpenRestoredField("a").apply { note = "kept" }).note
            .assert().isEqualTo("kept")

        listOf(
            ErRenamedIncludedVal::class.java,
            ErDerivedVal::class.java,
            ErHarmlessNonNullVal::class.java,
            ErHarmlessNonEmptyVal::class.java,
            ErHarmlessNonNullVar::class.java,
            ErRestoredInherited::class.java,
            JavaEventRetentionFixtures.JavaRestoredOpenTotal::class.java,
            JavaEventRetentionFixtures.JavaOpenRestoredField::class.java,
        ).forEach { type ->
            problemsOf(type).assert().isEmpty()
        }
    }

    private fun problemsOf(event: Class<*>): List<Pair<String, String>> =
        UnheldEventMembers.problems("e", event, WrittenModels()).map { it.name to it.why.name }

    companion object {
        private fun <T : Any> logOf(value: T): T =
            StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(value), value.javaClass)

        @JvmStatic
        fun refused(): List<Row> = listOf(
            Row(ErExcludedVal("a", "kept"), "note", "EXCLUDED") { (it as ErExcludedVal).note },
            Row(ErIncludedIgnoredVal("a", "kept"), "note", "IGNORED") { (it as ErIncludedIgnoredVal).note },
            Row(ErTracedVal("a", ErTrace(3)), "trace", "IGNORED_TYPE") { (it as ErTracedVal).trace?.at },
            Row(ErNonNullVal("a", null), "note", "PARTIAL_INCLUDE") { (it as ErNonNullVal).note },
            Row(ErPartialSub("a", null), "note", "PARTIAL_INCLUDE") { (it as ErPartialSub).note },
            Row(ErNonEmptyVal("a", ""), "note", "PARTIAL_INCLUDE") { (it as ErNonEmptyVal).note },
            Row(ErNonDefaultVal("a", 0), "count", "PARTIAL_INCLUDE") { (it as ErNonDefaultVal).count },
            Row(ErAsEmptyNullVal("a", null), "note", "NULLS_HANDLING") { (it as ErAsEmptyNullVal).note },
            Row(ErNonNullVar("a").apply { note = null }, "note", "PARTIAL_INCLUDE") { (it as ErNonNullVar).note },
            Row(ErSkipNullVar("a").apply { note = null }, "note", "NULLS_HANDLING") { (it as ErSkipNullVar).note },
            Row(ErAsEmptyNullVar("a").apply { note = null }, "note", "NULLS_HANDLING") {
                (it as ErAsEmptyNullVar).note
            },
            Row(
                JavaEventRetentionFixtures.JavaDefaultedNote("a", null),
                "note",
                "PARTIAL_INCLUDE",
            ) { (it as JavaEventRetentionFixtures.JavaDefaultedNote).note },
            Row(
                JavaEventRetentionFixtures.JavaPrimitiveDefaultNote("a", 0),
                "count",
                "PARTIAL_INCLUDE",
            ) { (it as JavaEventRetentionFixtures.JavaPrimitiveDefaultNote).count },
            Row(ErRenamedInherited("a", 5), "total", "UNREAD") { (it as ErRenamedInherited).total },
            Row(
                JavaEventRetentionFixtures.JavaOpenIgnoredField("a").apply { note = "kept" },
                "note",
                "IGNORED",
            ) { (it as JavaEventRetentionFixtures.JavaOpenIgnoredField).note },
        )
    }
}
