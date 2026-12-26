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
import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnheldEventMembers
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** #10001's event: a count its command function sets before it is published, which Jackson does not see. */
class UeCounted(val sku: String = "") {
    private var count: Int = 0

    fun counted(by: Int): UeCounted = apply { count += by }

    fun count(): Int = count
}

/** The same in a value an event holds. */
class UeHolder(val counted: UeCounted = UeCounted())

/** A count Jackson does not see, in an event the probe cannot build. */
class UeUnbuilt(val code: UpCode) {
    private var count: Int = 0

    fun counted(by: Int): UeUnbuilt = apply { count += by }

    fun count(): Int = count
}

/** A note the class's inclusions leave out. */
@JsonIncludeProperties("sku")
class UeExcluded(val sku: String = "") {
    var note: String = ""
}

@JsonIgnoreType
class UeTrace(val at: Long = 0)

/** A trace of a type Jackson leaves out. */
class UeTraced(val sku: String = "") {
    var trace: UeTrace? = null
}

/** A total computed from the constructor's arguments, which a replay computes again. */
class UeDerived(val qty: Int = 1, price: Long = 2) {
    private val total: Long = qty * price
    private val label: String by lazy { "x$qty" }
    val price: Long = price

    fun total(): Long = total

    fun label(): String = label
}

/** A count a creator's parameter reads back. */
class UeBridged(val sku: String = "", count: Int = 0) {
    private var current: Int = count
    val count: Int get() = current

    fun inc(): UeBridged = apply { current++ }
}

/** The same in an event the probe cannot build. */
class UeUnbuiltBridged(val code: UpCode, count: Int = 0) {
    private var current: Int = count
    val count: Int get() = current

    fun inc(): UeUnbuiltBridged = apply { current++ }
}

/** Entries an any-setter reads back into a member Jackson does not see. */
class UeOpen(val sku: String = "") {
    private var extra: Map<String, String> = emptyMap()

    @JsonAnyGetter
    fun entries(): Map<String, String> = extra

    @JsonAnySetter
    fun put(key: String, value: String) {
        extra = extra + (key to value)
    }
}

/** #9295's shape: a supertype's private var, which Jackson does not see, set on the event before it is published. */
open class UeTiered(val level: Int = 0) {
    private var tier: String = "base"

    fun tiered(value: String): UeTiered = apply { tier = value }

    fun tier(): String = tier
}

class UeTieredSub(level: Int = 0) : UeTiered(level)

/**
 * An event's member set after construction that Wow's JSON does not write and read back is refused under the state
 * check's rule and its exemptions (#10001): the event is written to the log without it, so a replay sources another
 * state than the committing node did. Each refused shape builds on `main`. What is computed from the constructor's
 * arguments is computed again as the event is read, and is accepted; so is a member something reads back.
 */
class UnseenEventMembersTest {
    /** An [event] whose [member], which [of] reads, the event a replay reads back does not hold, and [why]. */
    class Row(val event: Any, val member: String, val why: String, val of: (Any) -> Any?) {
        override fun toString(): String = "${event.javaClass.simpleName}#$member ($why)"
    }

    @ParameterizedTest
    @MethodSource("refused")
    fun `an event's member set after construction that a replay does not read back is refused`(row: Row) {
        row.of(logOf(row.event)).assert().isNotEqualTo(row.of(row.event))

        UnheldEventMembers.problems("e", row.event.javaClass, WrittenModels()).map { it.name to it.why.name }
            .assert().containsExactly(row.member to row.why)
    }

    @Test
    fun `what the constructor computes, and what something reads back, is accepted`() {
        logOf(UeDerived(3, 4)).total().assert().isEqualTo(12)
        logOf(UeBridged("a").inc()).count.assert().isEqualTo(1)
        logOf(UeUnbuiltBridged(UpCode("ABC")).inc()).count.assert().isEqualTo(1)
        logOf(UeOpen("a").apply { put("k", "v") }).entries().assert().isEqualTo(mapOf("k" to "v"))

        listOf(UeDerived::class, UeBridged::class, UeUnbuiltBridged::class, UeOpen::class).forEach {
            UnheldEventMembers.problems("e", it.java, WrittenModels()).assert().isEmpty()
        }
    }

    @Test
    fun `a class the build cannot probe, which a state and two events hold, is told once`() {
        val type = UeUnbuiltBridged::class.java
        val schema = Manifest.schemaRef(type.name)
        val aggregate = AggregateManifest(
            name = "plan",
            state = StateManifest(schema),
            events = listOf(EventManifest("Noted", schema = schema), EventManifest("NotedAgain", schema = schema)),
        )
        val warned = mutableListOf<String>()

        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), warned::add)
            .complete(Manifest(contexts = listOf(ContextManifest("shop", aggregates = listOf(aggregate)))))

        warned.filter { "could not probe ${type.name}" in it }.assert().hasSize(1)
    }

    companion object {
        private fun <T : Any> logOf(event: T): T =
            StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(event), event.javaClass)

        @JvmStatic
        fun refused(): List<Row> = listOf(
            Row(UeCounted("a").counted(2), "count", "UNSEEN") { (it as UeCounted).count() },
            Row(UeHolder(UeCounted("a").counted(2)), "count", "UNSEEN") { (it as UeHolder).counted.count() },
            Row(UeUnbuilt(UpCode("ABC")).counted(2), "count", "UNPROBED") { (it as UeUnbuilt).count() },
            Row(UeExcluded("a").apply { note = "kept" }, "note", "EXCLUDED") { (it as UeExcluded).note },
            Row(UeTieredSub(1).tiered("gold"), "tier", "UNSEEN") { (it as UeTieredSub).tier() },
            Row(UeTraced("a").apply { trace = UeTrace(3) }, "trace", "IGNORED_TYPE") { (it as UeTraced).trace?.at },
        )
    }
}
