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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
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

    data class ComputesLine(val id: String) {
        val line: Line get() = Line(id)
        val lines: List<Line> get() = listOf(line)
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

    /** One subtype, in an array beside its type id. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    sealed interface Boxed {
        @JsonTypeName("card")
        data class Card(val id: String) : Boxed {
            val line: LineLess get() = LineLess(id)
        }
    }

    data class BoxedMaybe(val pay: Boxed? = null)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    sealed interface BoxedLine {
        @JsonTypeName("card")
        data class Card(val line: LineLess) : BoxedLine
    }

    data class BoxedLineMaybe(val pay: BoxedLine? = null)

    data class Dotted(val id: String) {
        @get:JsonProperty("a.b")
        val line: LineLess get() = LineLess(id)
    }

    data class PartOfPart(val id: String, @JsonAlias("part") val piece: Part? = null)
    data class Parts(val id: String, val part: List<Part> = emptyList())
    data class PartKept(val id: String, val part: Part? = null)

    private fun completed(type: Class<*>): Manifest =
        SchemaIntrospector(javaClass.classLoader).complete(eventFragment(type))

    /** A service whose last record is [type]'s, by a Wow of generator [revision], with the fields [lost] recorded. */
    private inner class Service(directory: File, type: Class<*>, revision: Int, lost: Map<String, Any?>) {
        private val baseline = File(directory, "manifest/baseline.json")
        private val current = File(directory, "build/manifest.json")
        private val report = File(directory, "build/report.txt")

        init {
            val recorded = mapOf("shop.plan.Noted" to EventTombstone(1, lost)).filterValues { lost.isNotEmpty() }
            Baseline.of(completed(type), 10, generatorRevision = revision, eventTombstones = recorded).write(baseline)
        }

        constructor(directory: File, type: Class<*>, revision: Int, vararg lost: String) :
            this(directory, type, revision, lost.associateWith { INT32 })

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
        // Of a nullable value's one subtype, where the comparison reports it.
        Triple(BoxedMaybe::class.java, "pay[1].line.qty", ".pay.anyOf[1][1].line: records hold 'line'"),
        Triple(BoxedLineMaybe::class.java, "pay[1].line.qty", ".pay.anyOf[1][1].line.qty: records hold 'qty'"),
        Triple(Dotted::class.java, "a.b.qty", ".a.b: records hold 'a.b'"),
        // Of one that has it no more, whatever another subtype computes by that name.
        Triple(PaidLess::class.java, "pay.anyOf[kind=\"cash\"].line.qty", ".pay.anyOf[1].line: records hold 'line'"),
    ).mapIndexed { index, (type, lost, refusal) ->
        dynamicTest("$lost of ${type.simpleName}") {
            Service(File(directory, "$index"), type, 1, lost).refused(type).assert()
                .contains("shop refuses to record 1 change(s)", "events[Noted].schema$refusal", "allowGetters = true")
        }
    }

    /** The last release removed the object that holds the computed one, so only the build that holds it again can ask. */
    @TestFactory
    fun `an object computed now should be asked for in one that the first build holds again`(
        @TempDir directory: File,
    ): List<DynamicTest> = listOf(
        Triple(PartKept::class.java, "part.line.qty", ".part.line: records hold 'line'"),
        Triple(PartOfPart::class.java, "part.line.qty", ".piece.line: records hold 'line'"),
        Triple(Parts::class.java, "part[].line.qty", ".part[].line: records hold 'line'"),
    ).map { (type, lost, refusal) ->
        dynamicTest(type.simpleName) {
            Service(File(directory, type.simpleName), Bare::class.java, 1, lost).refused(type).assert()
                .contains("shop refuses to record 1 change(s)", "events[Noted].schema$refusal")
        }
    }

    @TestFactory
    fun `an object of one that was removed whole should be asked for once, for a field it lost since`(
        @TempDir directory: File,
    ): List<DynamicTest> {
        fun body(vararg properties: Pair<String, Any?>) =
            mapOf("type" to "object", "properties" to mapOf(*properties), "required" to properties.map { it.first })
        val line = body("sku" to mapOf("type" to "string"), "qty" to INT32)
        val part = body("id" to mapOf("type" to "string"), "line" to line)
        return listOf(
            mapOf("part" to part),
            mapOf("part" to part, "part.line" to line),
        ).map { lost ->
            dynamicTest("${lost.keys}") {
                val service = Service(File(directory, "${lost.size}"), Bare::class.java, 1, lost)
                service.refused(PartKept::class.java).assert()
                    .contains("refuses to record 1 change(s)", "events[Noted].schema.part.line: records hold 'line'")
            }
        }
    }

    @Test
    fun `the refusal should say what the baseline does not, and offer no alias that would be refused`(
        @TempDir directory: File,
    ) {
        Service(File(directory, "computed"), Computes::class.java, 1, "line.qty").refused(Computes::class.java).assert()
            .contains("unless ${Computes::class.java.name} always computed it: then nothing is lost")
            .contains("allowGetters = true")
            .doesNotContain("@JsonAlias")
        Service(File(directory, "stored"), Stored::class.java, 2).refused(Bare::class.java).assert()
            .contains("@JsonAlias").doesNotContain("always computed")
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
        // Computed before and after: what it loses now is told by the two builds themselves.
        Service(File(directory, "now"), ComputesLine::class.java, 1).record(Computes::class.java)
        val told = Service(File(directory, "told"), Computes::class.java, 2, "line.qty", "lines[].qty")
        told.record(Computes::class.java)
    }

    private companion object {
        val INT32 = mapOf("type" to "integer", "format" to "int32")
    }
}
