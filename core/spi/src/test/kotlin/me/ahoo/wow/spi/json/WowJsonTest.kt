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

package me.ahoo.wow.spi.json

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.schedule.Misfire
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.module.kotlin.KotlinModule
import tools.jackson.module.kotlin.readValue
import java.math.BigDecimal
import java.math.BigInteger

class WowJsonTest {
    data class Price(val amount: Double, val exact: BigDecimal, val extra: Map<String, Any?> = emptyMap())

    private val text = """{"price":2.50,"precise":1234567890.12345678901234567890,"large":123456789012345678901234567890,""" +
        """"long":9007199254740993,"small":7,"nested":{"rate":0.10,"list":[1.0,2]}}"""

    @Test
    fun `untyped values keep every decimal exact`() {
        val value = WowJson.mapper.readValue<Map<String, Any?>>(text)
        value["price"].assert().isEqualTo(BigDecimal("2.50"))
        value["precise"].assert().isEqualTo(BigDecimal("1234567890.12345678901234567890"))
        value["large"].assert().isEqualTo(BigInteger("123456789012345678901234567890"))
        value["long"].assert().isEqualTo(9007199254740993L)
        value["small"].assert().isEqualTo(7)
        @Suppress("UNCHECKED_CAST")
        val nested = value["nested"] as Map<String, Any?>
        nested["rate"].assert().isEqualTo(BigDecimal("0.10"))
        nested["list"].assert().isEqualTo(listOf(BigDecimal("1.0"), 2))
        WowJson.mapper.writeValueAsString(value).assert().isEqualTo(text)
    }

    @Test
    fun `a tree keeps every number as written`() {
        val tree = WowJson.mapper.readTree(text)
        tree["price"].decimalValue().assert().isEqualTo(BigDecimal("2.50"))
        tree["large"].bigIntegerValue().assert().isEqualTo(BigInteger("123456789012345678901234567890"))
        WowJson.mapper.writeValueAsString(tree).assert().isEqualTo(text)
    }

    @Test
    fun `typed properties read as their type says`() {
        val price = WowJson.mapper.readValue<Price>("""{"amount":2.50,"exact":2.50,"extra":{"fee":0.30}}""")
        price.assert().isEqualTo(Price(2.5, BigDecimal("2.50"), mapOf("fee" to BigDecimal("0.30"))))
    }

    /** A class as 9.x's domains wrote one: collections in getter-only properties, filled as it goes. */
    class Basket(val id: String) {
        val items = sortedSetOf<String>()
        val lines = mutableListOf<String>()
        val counts = mutableMapOf<String, Int>()
        val label: String = "draft"

        /** A computed property, a getter with no field: written, never read. */
        val doubled: List<Int> get() = listOf(items.size * 2)
    }

    @Test
    fun `a property with no setter should read back into its field, by the mapper and an older reader alike`() {
        val text = """{"id":"b","items":["apple","pear"],"lines":["l-1"],"counts":{"apple":2},"label":"stored",""" +
            """"doubled":[9]}"""
        listOf(WowJson.mapper, WowJson.readerBuilder().build()).forEach { mapper ->
            val read = mapper.readValue<Basket>(text)
            read.items.assert().containsExactly("apple", "pear")
            read.lines.assert().containsExactly("l-1")
            read.counts.assert().isEqualTo(mapOf("apple" to 2))
            read.label.assert().isEqualTo("stored")
            read.doubled.assert().containsExactly(4)
            mapper.readTree(mapper.writeValueAsString(read)).assert()
                .isEqualTo(mapper.readTree(text.replace("[9]", "[4]")))
        }
    }

    @Test
    fun `the mapper registers the Kotlin module and Wow's value class, time, decimal, transport, state event, strict read and enum modules only and ignores unknown properties`() {
        WowJson.mapper.registeredModules().map { it.moduleName }
            .assert().containsExactly(
                KotlinModule.Builder().build().moduleName,
                "wow-value-classes",
                "wow-month-names",
                "wow-whole-decimals",
                "wow-kotlin-durations",
                "wow-transport",
                "wow-state-event",
                "wow-strict-reads",
                WowEnums.MODULE_NAME,
            )
        WowJson.mapper.readValue<Price>("""{"amount":1,"exact":1,"unknown":{"a":[1]}}""")
            .assert().isEqualTo(Price(1.0, BigDecimal.ONE))
    }

    @Test
    fun `a ref should be written as its type, tenant and id, an id not assigned as null`() {
        val ref = AggregateType("shop", "cart").ref("t1", "c-1")
        val written = WowJson.mapper.writeValueAsString(ref)
        written.assert().isEqualTo("""{"type":{"context":"shop","name":"cart"},"tenantId":"t1","id":"c-1"}""")
        WowJson.mapper.readValue<AggregateRef>(written).assert().isEqualTo(ref)
        val unassigned = AggregateType("shop", "cart").unassigned("t1")
        val none = WowJson.mapper.writeValueAsString(unassigned)
        none.assert().isEqualTo("""{"type":{"context":"shop","name":"cart"},"tenantId":"t1","id":null}""")
        WowJson.mapper.readValue<AggregateRef>(none).assert().isEqualTo(unassigned)
        WowJson.mapper.readValue<AggregateRef>("""{"type":{"context":"shop","name":"cart"},"tenantId":"t1"}""")
            .isAssigned.assert().isFalse()
        // A property the ref does not have is ignored, even where unknown properties fail.
        val extra = """{"type":{"context":"shop","name":"cart"},"tenantId":"t1","id":"c-1","isAssigned":true}"""
        WowJson.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build()
            .readValue<AggregateRef>(extra).assert().isEqualTo(ref)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"type":{"context":"shop","name":"cart"},"tenantId":"t1","id":"(none)"}""",
            """{"type":{"context":"shop","name":"cart"},"tenantId":" ","id":"c-1"}""",
            """{"type":{"context":"shop"},"tenantId":"t1","id":"c-1"}""",
            """{"type":{"context":"shop","name":"cart"},"id":"c-1"}""",
            """{"type":{"context":"shop","name":"cart"},"tenantId":"t1","id":7}""",
        ],
    )
    fun `a ref that names (none) as its id, or is not a ref, is refused`(json: String) {
        assertThrows<JacksonException> { WowJson.mapper.readValue<AggregateRef>(json) }
    }

    @Test
    fun `a reader older than its writer reads an unknown status, stage or kind as UNKNOWN, and Wow's mapper refuses it`() {
        val newer = """{"format":1,"commandId":"c","requestId":"r","correlationId":"c",
            "ref":{"type":{"context":"shop","name":"cart"},"tenantId":"t","id":"c-1"},
            "hop":{"stage":"delivered","context":"shop"},
            "function":{"kind":"workflow","context":"shop","processor":"p","name":"n"},
            "status":"deferred","version":1,"signalTime":1}"""
        val read = WowJson.readerBuilder().build().readValue<CommandResult>(newer)
        read.status.assert().isEqualTo(CommandResult.Status.UNKNOWN)
        read.hop.stage.assert().isEqualTo(Stage.UNKNOWN)
        read.function.kind.assert().isEqualTo(FunctionKind.UNKNOWN)
        // A known value reads as itself, by its wire name alone.
        WowJson.readerBuilder().build().readValue<Stage>("\"committed\"").assert().isEqualTo(Stage.COMMITTED)
        WowJson.readerBuilder().build().readValue<Stage>("\"COMMITTED\"").assert().isEqualTo(Stage.UNKNOWN)
        assertThrows<JacksonException> { WowJson.mapper.readValue<Stage>("\"delivered\"") }
    }

    @Test
    fun `a newer writer's stage that names a subscription reads as UNKNOWN with it, not as a refused hop`() {
        val newer = """{"format":1,"commandId":"c","requestId":"r","correlationId":"c",
            "ref":{"type":{"context":"shop","name":"cart"},"tenantId":"t","id":"c-1"},
            "hop":{"stage":"delivered","context":"shop","subscription":"carts.onPaid"},
            "function":{"kind":"saga","context":"shop","processor":"carts","name":"onPaid"},
            "status":"succeeded","version":1,"signalTime":1}"""
        val hop = WowJson.readerBuilder().build().readValue<CommandResult>(newer).hop
        hop.stage.assert().isEqualTo(Stage.UNKNOWN)
        hop.subscription.assert().isEqualTo("carts.onPaid")
        hop.context.assert().isEqualTo("shop")
    }

    /** A domain's own enumeration, which Wow never respells. */
    enum class Colour { DEEP_RED, Green }

    data class Paint(val colour: Colour, val misfire: Misfire, val status: CommandResult.Status)

    @Test
    fun `Wow's enumerations are written and read by their wire names alone, a domain's as its Jackson writes them`() {
        val paint = Paint(Colour.DEEP_RED, Misfire.CATCH_UP, CommandResult.Status.SUCCEEDED)
        val written = WowJson.mapper.writeValueAsString(paint)
        written.assert().isEqualTo("""{"colour":"DEEP_RED","misfire":"catch-up","status":"succeeded"}""")
        WowJson.mapper.readValue<Paint>(written).assert().isEqualTo(paint)
        // The domain's enumeration round-trips exactly as plain Jackson writes it.
        WowJson.mapper.writeValueAsString(Colour.Green).assert()
            .isEqualTo(tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(Colour.Green))
        // A Wow value spelled otherwise is unknown: refused by a writer's reader, UNKNOWN or refused for an older one.
        assertThrows<JacksonException> { WowJson.mapper.readValue<Misfire>("\"CATCH_UP\"") }
        assertThrows<JacksonException> { WowJson.readerBuilder().build().readValue<Misfire>("\"CATCH_UP\"") }
        WowEnums.TYPES.flatMap { it.enumConstants.toList() }.forEach { value ->
            WowJson.mapper.writeValueAsString(value).assert().matches("\"[a-z]+(-[a-z]+)*\"")
        }
        Stage.entries.forEach {
            WowEnums.tolerantStage(me.ahoo.wow.api.wire.WireNames.of(it)).assert().isEqualTo(it)
        }
        CommandResult.Status.entries.forEach {
            WowEnums.tolerantStatus(me.ahoo.wow.api.wire.WireNames.of(it)).assert().isEqualTo(it)
        }
        me.ahoo.wow.api.result.FunctionKind.entries.forEach {
            WowEnums.tolerantFunctionKind(me.ahoo.wow.api.wire.WireNames.of(it)).assert().isEqualTo(it)
        }
        WowEnums.tolerantStage("future").assert().isEqualTo(Stage.UNKNOWN)
        WowEnums.tolerantStatus("future").assert().isEqualTo(CommandResult.Status.UNKNOWN)
        WowEnums.tolerantFunctionKind("future").assert().isEqualTo(me.ahoo.wow.api.result.FunctionKind.UNKNOWN)
    }

    data class Tally(val byStage: Map<Stage, Int>, val byColour: Map<Colour, Int>)

    @Test
    fun `a map keyed by Wow's enumeration is keyed by wire names, one keyed by a domain's as its Jackson writes it`() {
        val tally = Tally(mapOf(Stage.COMMITTED to 1, Stage.HANDLED to 2), mapOf(Colour.DEEP_RED to 3))
        val written = WowJson.mapper.writeValueAsString(tally)
        written.assert()
            .isEqualTo("""{"byStage":{"committed":1,"handled":2},"byColour":{"DEEP_RED":3}}""")
        WowJson.mapper.readValue<Tally>(written).assert().isEqualTo(tally)
        WowJson.mapper.writeValueAsString(java.util.EnumMap(mapOf(Misfire.CATCH_UP to true)))
            .assert().isEqualTo("""{"catch-up":true}""")
        // A key spelled otherwise is refused by a writer's reader, and UNKNOWN for an older one where there is one.
        val screaming = """{"byStage":{"COMMITTED":1},"byColour":{}}"""
        assertThrows<JacksonException> { WowJson.mapper.readValue<Tally>(screaming) }
        WowJson.readerBuilder().build().readValue<Tally>(screaming).byStage.assert()
            .isEqualTo(mapOf(Stage.UNKNOWN to 1))
    }

    @Test
    fun `the hybrid recycler pool uses thread-local pooling on platform threads and bounded striped pooling on virtual threads`() {
        val pool = WowJson.HybridRecyclerPool
        WowJson.mapper.tokenStreamFactory()._getRecyclerPool().assert().isSameAs(pool)
        val constrained = WowJson.withRequestReadConstraints(WowJson.mapper)
        constrained.tokenStreamFactory()._getRecyclerPool().assert().isSameAs(pool)

        // Platform thread path: thread-local recycler is unlinked, reused on the same platform thread, and never
        // aliased into the virtual-thread slots when released via releasePooled().
        pool.clear().assert().isTrue()
        pool.pooledCount().assert().isEqualTo(0)
        val platformFirst = pool.acquireAndLinkPooled()
        platformFirst.isLinkedWithPool.assert().isFalse()
        val platformSecond = pool.acquirePooled()
        platformSecond.assert().isSameAs(platformFirst)
        platformFirst.releaseToPool()
        pool.releasePooled(platformSecond)
        pool.pooledCount().assert().isEqualTo(0)

        // Virtual thread path: linked to HybridRecyclerPool, recycled in bounded stripes, and cleared cleanly.

        var virtualLinked = false
        var virtualPooledDirectly = false
        var virtualRoundTrip = ""
        val threads = (1..16).map { idx ->
            Thread.ofVirtual().start {
                val acquired = pool.acquireAndLinkPooled()
                if (acquired.isLinkedWithPool) {
                    virtualLinked = true
                }
                acquired.releaseToPool()
                val direct = pool.acquirePooled()
                if (!direct.isLinkedWithPool) {
                    virtualPooledDirectly = true
                }
                pool.releasePooled(direct)
                val encoded = WowJson.mapper.writeValueAsString(mapOf("id" to idx, "tag" to "vt-$idx"))
                if (idx == 1) {
                    virtualRoundTrip = encoded
                }
                WowJson.mapper.readTree(encoded)["id"].intValue().assert().isEqualTo(idx)
            }
        }
        threads.forEach { it.join() }

        virtualLinked.assert().isTrue()
        virtualPooledDirectly.assert().isTrue()
        virtualRoundTrip.assert().isEqualTo("""{"id":1,"tag":"vt-1"}""")
        (pool.pooledCount() in 1..64).assert().isTrue()
        pool.clear().assert().isTrue()
        pool.pooledCount().assert().isEqualTo(0)
    }
}
