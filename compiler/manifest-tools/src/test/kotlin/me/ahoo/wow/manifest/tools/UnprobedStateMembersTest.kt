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
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.ProbeScalars
import me.ahoo.wow.manifest.tools.probe.StateSnapshotProbe
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.WireTypes
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import java.time.LocalTime

/** A code a state holds, which its class checks: the probe's sample text is none, so the probe builds no state of it. */
class UpCode(val value: String) {
    init {
        require(value.length == CODE_LENGTH && value.all(Char::isUpperCase)) { "a code is three capitals: $value" }
    }

    private companion object {
        const val CODE_LENGTH = 3
    }
}

sealed interface UpPhase {
    data object Draft : UpPhase

    data class Paid(val at: Long) : UpPhase
}

/** #9838's order: a phase of a sealed type, which Jackson does not see. */
class UpOrder(val id: String = "") {
    private var phase: UpPhase = UpPhase.Draft

    fun pay(at: Long) {
        phase = UpPhase.Paid(at)
    }

    fun phase(): UpPhase = phase
}

/** A time of a scalar type the probe had no sample of, which Jackson does not see. */
class UpShop(val id: String = "") {
    private var opensAt: LocalTime = LocalTime.MIDNIGHT

    fun open(at: LocalTime) {
        opensAt = at
    }

    fun opensAt(): LocalTime = opensAt
}

/** A count Jackson does not see, in a state the probe cannot build. */
class UpDesk(val code: UpCode) {
    private var count: Int = 0

    fun inc() {
        count++
    }

    fun count(): Int = count
}

/** A phase Jackson does not see, in a state the probe cannot build. */
class UpTicket(val code: UpCode) {
    private var phase: UpPhase = UpPhase.Draft

    fun pay(at: Long) {
        phase = UpPhase.Paid(at)
    }

    fun phase(): UpPhase = phase
}

/** A count a getter of its name writes, which Wow's JSON reads back into its field, in a state the probe cannot build. */
class UpWrittenCount(val code: UpCode) {
    private var count: Int = 0

    fun getCount(): Int = count

    fun inc() {
        count++
    }
}

/** A count a creator's parameter fills, in a state the probe cannot build: Jackson reads it back. */
class UpBridged(val code: UpCode, count: Int = 0) {
    private var current: Int = count
    val count: Int get() = current

    fun inc() {
        current++
    }
}

/** A count a getter of its name writes and the builder reads back by another, in a state the probe cannot build. */
@JsonDeserialize(builder = UpBuiltCount.Builder::class)
class UpBuiltCount(val code: UpCode) {
    @Transient
    var count: Int = 0
        private set
    val total: Int get() = count

    fun inc() {
        count++
    }

    @JsonPOJOBuilder
    class Builder {
        private lateinit var code: UpCode
        private var total = 0

        fun withCode(value: UpCode): Builder = apply { code = value }

        fun withTotal(value: Int): Builder = apply { total = value }

        fun build(): UpBuiltCount = UpBuiltCount(code).also { it.count = total }
    }
}

/** A code a creator stores normalized (#9841): a snapshot reads back what the creator makes of what it holds. */
class UpNormalized(code: String = "abc") {
    private var normalized: String = code.uppercase()
    val code: String get() = normalized

    fun rename(to: String) {
        normalized = to.uppercase()
    }
}

/**
 * A state's member a sourcing function assigns, which Jackson does not see, is refused whether the build can probe it
 * or not (#9838): by a snapshot round trip where the probe builds the state and a value of the member's type (a sealed
 * type's subtype, each scalar Wow's JSON writes), and, where it cannot, when no property definition of Jackson's reaches
 * it. Each refused shape builds on `main`, and a snapshot load holds its class's construction value, not what its
 * events set; a member a creator fills, or one it stores normalized, stays accepted.
 */
class UnprobedStateMembersTest {
    /** A state whose [member] a sourcing function assigns [why] a snapshot does not hold, and its [loss]. */
    class Row(val state: Class<*>, val member: String, val why: String, val loss: () -> Pair<Any?, Any?>) {
        override fun toString(): String = "${state.simpleName}#$member"
    }

    @ParameterizedTest
    @MethodSource("refused")
    fun `a member a snapshot loses is refused, probed or not`(row: Row) {
        // What an evolve set, and what the state loaded from its snapshot holds.
        val (set, loaded) = row.loss()
        loaded.assert().isNotEqualTo(set)

        UnheldStateMembers.problems("s", row.state, WrittenModels()).map { it.name to it.why.name }
            .assert().containsExactly(row.member to row.why)
        val failure = assertThrows<IllegalStateException> { complete(row.state) }
        failure.message.assert().contains("${row.state.name}#${row.member}", "make it a val")
    }

    @Test
    fun `a member the build could not probe is named with its type`() {
        val found = UnheldStateMembers.problems("s", UpDesk::class.java, WrittenModels()).single()

        found.toString().assert().startsWith("${UpDesk::class.java.name}#count: int (not seen by Jackson")
    }

    @Test
    fun `a member a creator's parameter fills, in a state the probe cannot build, is held and accepted`() {
        val state = UpBridged(UpCode("ABC")).apply { inc() }
        snapshotOf(state).count.assert().isEqualTo(state.count)

        UnheldStateMembers.problems("s", UpBridged::class.java, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `a member a getter of its name writes, in a state the probe cannot build, is held and accepted`() {
        val state = UpWrittenCount(UpCode("ABC")).apply { inc() }
        snapshotOf(state).getCount().assert().isEqualTo(state.getCount())

        UnheldStateMembers.problems("s", UpWrittenCount::class.java, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `a transient field a builder may set, in a state the probe cannot build, is accepted`() {
        val state = UpBuiltCount(UpCode("ABC")).apply { inc() }
        snapshotOf(state).count.assert().isEqualTo(state.count)

        UnheldStateMembers.problems("s", UpBuiltCount::class.java, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `a member a creator stores normalized is held and accepted`() {
        val state = UpNormalized().apply { rename("xyz") }
        snapshotOf(state).code.assert().isEqualTo("XYZ")

        UnheldStateMembers.problems("s", UpNormalized::class.java, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `the probe has two values of each scalar Wow's JSON writes, each read back as itself`() {
        val scalars = WireTypes.SCALARS.keys - ByteArray::class.java
        ProbeScalars.sampled.assert().containsAll(scalars)
        scalars.forEach { type ->
            val first = ProbeScalars.distinct(type, null)!!
            val second = ProbeScalars.distinct(type, first)!!
            StateSnapshotProbe.valuesEqual(first, second).assert().describedAs(type.name).isFalse()
            listOf(first, second).forEach { value ->
                val back = StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(value), type)
                StateSnapshotProbe.valuesEqual(back, value).assert().describedAs("$type: $value").isTrue()
            }
        }
    }

    private fun complete(state: Class<*>) = SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels())
        .complete(QueryKeywordsTest.fragment(state))

    companion object {
        private inline fun <reified T : Any> snapshotOf(state: T): T =
            StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(state), T::class.java)

        @JvmStatic
        fun refused(): List<Row> = listOf(
            Row(UpOrder::class.java, "phase", "UNSEEN") {
                val state = UpOrder().apply { pay(1) }
                state.phase() to snapshotOf(state).phase()
            },
            Row(UpShop::class.java, "opensAt", "UNSEEN") {
                val state = UpShop().apply { open(LocalTime.NOON) }
                state.opensAt() to snapshotOf(state).opensAt()
            },
            Row(UpDesk::class.java, "count", "UNPROBED") {
                val state = UpDesk(UpCode("ABC")).apply { inc() }
                state.count() to snapshotOf(state).count()
            },
            Row(UpTicket::class.java, "phase", "UNPROBED") {
                val state = UpTicket(UpCode("ABC")).apply { pay(1) }
                state.phase() to snapshotOf(state).phase()
            },
            Row(JavaTransientCount::class.java, "count", "UNREAD") {
                val state = JavaTransientCount(UpCode("ABC")).apply { inc() }
                state.count to snapshotOf(state).count
            },
        )
    }
}
