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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.EventTombstone
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * An object that was stored, lost a field, and is computed now (#11001). A baseline of generator revision 1 says that it
 * is computed, not since when, and the first record over it writes that it always was: only that build can ask for it.
 */
class ComputedLaterTest {
    data class Line(val sku: String, val qty: Int = 1)
    data class LineLess(val sku: String)
    data class Pack(val line: LineLess)
    data class Bare(val id: String)

    data class Stored(val id: String, val line: Line, val lines: List<Line> = emptyList())

    data class Computes(val id: String) {
        val line: LineLess get() = LineLess(id)
        val lines: List<LineLess> get() = listOf(line)
        val by: Map<String, LineLess> get() = mapOf(id to line)
        val pack: Pack get() = Pack(line)
    }

    @JsonIgnoreProperties(value = ["line"], allowGetters = true)
    data class ComputesGiven(val id: String) {
        val line: LineLess get() = LineLess(id)
    }

    @JsonIgnoreProperties("line")
    data class Given(val id: String)

    data class Part(val id: String) {
        val line: LineLess get() = LineLess(id)
    }

    data class Parted(val id: String, val part: Part)

    data class OpenComputes(val id: String, @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, Any?> = emptyMap()) {
        val line: LineLess get() = LineLess(id)
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Pay {
        @JsonTypeName("card")
        data class Card(val id: String) : Pay {
            val line: LineLess get() = LineLess(id)
        }

        @JsonTypeName("cash")
        data class Cash(val line: LineLess) : Pay
    }

    data class Paid(val pay: Pay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface PayLess {
        @JsonTypeName("card")
        data class Card(val id: String) : PayLess {
            val line: LineLess get() = LineLess(id)
        }

        @JsonTypeName("cash")
        data class Cash(val id: String) : PayLess
    }

    data class PaidLess(val pay: PayLess)

    private fun completed(type: Class<*>): Manifest =
        SchemaIntrospector(javaClass.classLoader).complete(eventFragment(type))

    /** A service whose last record is [type]'s, by a Wow of generator [revision], with the fields [lost] recorded. */
    private inner class Service(directory: File, type: Class<*>, revision: Int, vararg lost: String) {
        private val baseline = File(directory, "manifest/baseline.json")
        private val current = File(directory, "build/manifest.json")
        private val report = File(directory, "build/report.txt")

        init {
            val recorded = mapOf("shop.plan.Noted" to EventTombstone(1, lost.associateWith { INT32 }))
                .filterValues { lost.isNotEmpty() }
            Baseline.of(completed(type), 10, generatorRevision = revision, eventTombstones = recorded).write(baseline)
        }

        fun record(type: Class<*>) {
            val built = completed(type).copyWith(service = ServiceInfo("shop-service", "10.0.0-rc.1"))
            ManifestJson.write(built, current)
            ManifestTools.recordBaseline(current, baseline, false, report, "shop", emptyList(), false) {}
            ManifestTools.checkCompatibility(baseline, current, report, "shop").assert().isZero()
        }

        fun refused(type: Class<*>): String? = assertThrows<IllegalStateException> { record(type) }.message
    }

    @TestFactory
    fun `an object computed now should be asked for by its own name over a baseline that does not say since when`(
        @TempDir directory: File,
    ): List<DynamicTest> = listOf(
        Triple(Computes::class.java, "line.qty", ".line: records hold 'line'"),
        Triple(Computes::class.java, "lines[].qty", ".lines: records hold 'lines'"),
        Triple(Computes::class.java, "by{}.qty", ".by: records hold 'by'"),
        Triple(Computes::class.java, "pack.line.qty", ".pack: records hold 'pack'"),
        Triple(Parted::class.java, "part.line.qty", ".part.line: records hold 'line'"),
        Triple(OpenComputes::class.java, "line.qty", ".line: records hold 'line'"),
        // Of the one subtype that computes it, by that subtype's own name.
        Triple(Paid::class.java, "pay.anyOf[kind=\"card\"].line.qty", ".pay.anyOf[0].line: records hold 'line'"),
        // Of the one that stores it, as before: the object within is asked for the field it lost.
        Triple(Paid::class.java, "pay.anyOf[kind=\"cash\"].line.qty", ".pay.anyOf[1].line.qty: records hold 'qty'"),
        // Of one that has it no more, whatever another subtype computes by that name.
        Triple(PaidLess::class.java, "pay.anyOf[kind=\"cash\"].line.qty", ".pay.anyOf[1].line: records hold 'line'"),
    ).mapIndexed { index, (type, lost, refusal) ->
        dynamicTest("$lost of ${type.simpleName}") {
            Service(File(directory, "$index"), type, 1, lost).refused(type).assert()
                .contains("shop refuses to record 1 change(s)", "events[Noted].schema$refusal", "allowGetters = true")
        }
    }

    @Test
    fun `it should pass once it is given up by name, and stay so`(@TempDir directory: File) {
        val service = Service(directory, Computes::class.java, 1, "line.qty")
        service.refused(Bare::class.java).assert().contains("events[Noted].schema.line: records hold 'line'")
        service.refused(Computes::class.java).assert().contains("events[Noted].schema.line: records hold 'line'")
        service.record(ComputesGiven::class.java)
        service.refused(Bare::class.java).assert().contains("events[Noted].schema.line: ")
        service.record(Given::class.java)
    }

    @Test
    fun `what gives it up should read what was stored`() {
        val lines = listOf(Line("s", 3))
        val stored = StateJson.mapper.writeValueAsString(Stored("s", Line("s", 2), lines))
        listOf(ComputesGiven("s"), Given("s")).forEach {
            StateJson.mapper.readValue(stored, it.javaClass).assert().isEqualTo(it)
        }
    }

    @Test
    fun `an object computed now that lost nothing, or of a baseline that says how it was read, should not be asked for`(
        @TempDir directory: File,
    ) {
        Service(File(directory, "nothing"), Computes::class.java, 1).record(Computes::class.java)
        val told = Service(File(directory, "told"), Computes::class.java, 2, "line.qty", "lines[].qty")
        told.record(Computes::class.java)
    }

    private companion object {
        val INT32 = mapOf("type" to "integer", "format" to "int32")
    }
}
