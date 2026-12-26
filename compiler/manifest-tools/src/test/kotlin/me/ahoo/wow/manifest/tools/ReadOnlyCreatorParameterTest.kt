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

/** A total given at construction, its parameter alone marked read-only. */
data class RpTotalled(val sku: String = "", @param:JsonProperty(access = READ_ONLY) val total: Long = 0)

/** A total given at construction and assigned after it, its parameter alone marked read-only. */
data class RpRecounted(val sku: String = "", @param:JsonProperty(access = READ_ONLY) var total: Long = 0)

/** A total written as `sum`, its parameter marked read-only. */
data class RpRenamed(
    val sku: String = "",
    @param:JsonProperty(access = READ_ONLY) @get:JsonProperty("sum") val total: Long = 0,
)

/** A total assigned by a sourcing function, its parameter marked read-only, in a state the probe cannot build. */
class RpDesk(val code: UpCode, @param:JsonProperty(access = READ_ONLY) var total: Long = 0)

/** A total computed from what is written, marked read-only so readers of the JSON see it. */
data class RpLine(val qty: Int = 1, val price: Long = 2) {
    @get:JsonProperty(access = READ_ONLY)
    val total: Long get() = qty * price
}

/** A state holding such lines, with a computed total of its own, which the probe cannot build. */
class RpCart(val code: UpCode, var lines: List<RpLine> = emptyList()) {
    @get:JsonProperty(access = READ_ONLY)
    val total: Long get() = lines.sumOf { it.total }
}

/**
 * A creator's parameter marked `@JsonProperty(access = READ_ONLY)`, on the parameter alone, is no reader of its property
 * (#10026): Jackson writes the property and gives the creator the parameter's default, so a replay or a snapshot load
 * holds another value than the committing node. Each refused shape builds on `main`. A computed property so marked,
 * which no field backs, is derived and accepted.
 */
class ReadOnlyCreatorParameterTest {
    /** A written value [of] a class whose [member] the value read back does not hold. */
    class Row(val of: Any, val member: String) {
        override fun toString(): String = "${of.javaClass.simpleName}#$member"
    }

    @ParameterizedTest
    @MethodSource("events")
    fun `an event's member only such a parameter would read is refused`(row: Row) {
        val json = StateJson.mapper.writeValueAsString(row.of)
        StateJson.mapper.writeValueAsString(
            StateJson.mapper.readValue(json, row.of.javaClass)
        ).assert().isNotEqualTo(json)

        UnheldEventMembers.problems("e", row.of.javaClass, WrittenModels()).map { it.name to it.why.name }
            .assert().containsExactly(row.member to "UNREAD")
    }

    @Test
    fun `a state's member only such a parameter would read is refused where the build cannot probe it`() {
        val json = StateJson.mapper.writeValueAsString(RpDesk(UpCode("ABC"), 7))
        StateJson.mapper.readValue(json, RpDesk::class.java).total.assert().isEqualTo(0)

        UnheldStateMembers.problems("s", RpDesk::class.java, WrittenModels()).map { it.name to it.why.name }
            .assert().containsExactly("total" to "UNREAD")
    }

    @Test
    fun `a computed property marked read-only stays accepted`() {
        val cart = RpCart(UpCode("ABC"), listOf(RpLine(3, 4)))
        StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(cart), RpCart::class.java)
            .total.assert().isEqualTo(12)

        UnheldStateMembers.problems("s", RpCart::class.java, WrittenModels()).assert().isEmpty()
        UnheldEventMembers.problems("e", RpCart::class.java, WrittenModels()).assert().isEmpty()
        UnheldEventMembers.problems("e", RpLine::class.java, WrittenModels()).assert().isEmpty()
    }

    companion object {
        @JvmStatic
        fun events(): List<Row> = listOf(
            Row(RpTotalled("a", 5), "total"),
            Row(RpRecounted("a", 5), "total"),
            Row(RpRenamed("a", 5), "total"),
            Row(JavaReadOnlyParameter("a", 5), "total"),
        )
    }
}
