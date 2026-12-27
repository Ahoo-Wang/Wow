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

import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.EventRead
import me.ahoo.wow.manifest.tools.compat.HeldBy
import me.ahoo.wow.manifest.tools.compat.LostNames
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.io.File

/**
 * A baseline that generator revision 2 recorded compares as what it says with what revision 3 writes of the same
 * classes (#10484): a subtype that holds its type id as a property of its own, computed, given to its constructor, of
 * an enumeration or of the type's default class, and an unwrapped member with a prefix. Nothing breaks and nothing is
 * left unreadable in a command, a state, an event or a command that timers hold, while a real change still is.
 */
class LegacySpellingsTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    sealed interface ComputedPay {
        val kind: String

        @JsonTypeName("amount")
        data class Amount(val cents: Long) : ComputedPay {
            override val kind: String get() = "amount"
        }

        @JsonTypeName("points")
        data class Points(val count: Int) : ComputedPay {
            override val kind: String get() = "points"
        }
    }

    data class ComputedHolder(val payment: ComputedPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    sealed interface OnlyPay {
        val kind: String

        @JsonTypeName("amount")
        data class Amount(val cents: Long) : OnlyPay {
            override val kind: String get() = "amount"
        }
    }

    data class OnlyHolder(val payment: OnlyPay)

    enum class PayKind { CARD, CASH }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    sealed interface EnumPay {
        val kind: PayKind

        @JsonTypeName("CARD")
        data class Card(val number: String) : EnumPay {
            override val kind: PayKind get() = PayKind.CARD
        }

        @JsonTypeName("CASH")
        data class Cash(val till: String) : EnumPay {
            override val kind: PayKind get() = PayKind.CASH
        }
    }

    data class EnumHolder(val payment: EnumPay)

    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
        defaultImpl = DefaultTerm.Days::class,
    )
    sealed interface DefaultTerm {
        val kind: String

        @JsonTypeName("days")
        data class Days(val days: Int) : DefaultTerm {
            override val kind: String get() = "days"
        }

        @JsonTypeName("months")
        data class Months(val months: Int) : DefaultTerm {
            override val kind: String get() = "months"
        }
    }

    data class DefaultHolder(val payment: DefaultTerm)

    /** A type of one row: its [holder], and its definition as revision 2 wrote it, in the JSON of a baseline. */
    private class Row(val name: String, val type: Class<*>, val holder: Class<*>, val written: String)

    private val mapper = jacksonObjectMapper()

    /** What the generator writes of [holder]'s `payment` today, and the definitions it refers to. */
    private fun generated(holder: Class<*>): Pair<Any?, Map<String, Any?>> {
        val defs = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(holder)).defs
        val state = defs.values.map { it as Map<*, *> }.single { it[CLASS_KEYWORD] == holder.name }
        return (state["properties"] as Map<*, *>)["payment"] to defs.filterValues { it !== state }
    }

    /** A service whose state, command, which timers hold too, and event each hold [payment] and refer to [defs]. */
    @Suppress("UNCHECKED_CAST")
    private fun service(payment: Any?, defs: Map<String, Any?>): Manifest {
        val scheduling = BASELINE.cart { it.copyWith(schedules = listOf("shop.cart.AddItem")) }
        val held = defs.entries.fold(scheduling) { manifest, (key, definition) ->
            manifest.def(key, definition as Map<String, Any?>)
        }
        val body = schema("productId" to STRING, "payment" to payment, required = listOf("productId", "payment"))
        return listOf("shop.CartState", "shop.AddItem", "shop.ItemAdded").fold(held) { manifest, name ->
            manifest.def(name, body + (CLASS_KEYWORD to name))
        }
    }

    /** [row]'s service as revision 2 recorded it, and as this build writes it. */
    private fun releases(row: Row): Pair<Manifest, Manifest> {
        val (payment, defs) = generated(row.holder)
        val key = defs.entries.single { (_, def) -> (def as Map<*, *>)[CLASS_KEYWORD] == row.type.name }.key
        val before = defs + (key to mapper.readValue<Map<String, Any?>>(row.written))
        return service(payment, before) to service(payment, defs)
    }

    @TestFactory
    fun `an unchanged type that holds its type id breaks nothing over a baseline of revision 2`(): List<DynamicTest> =
        rows().map { row ->
            DynamicTest.dynamicTest(row.name) {
                val (before, after) = releases(row)
                before.defs.assert().isNotEqualTo(after.defs)
                val report = ManifestCompatibility.compare(before, after)
                report.failed.assert().describedAs(report.render()).isFalse()
            }
        }

    @Test
    fun `a baseline of revision 2 is recorded again with no flag, and keeps the names it guards`(
        @TempDir directory: File,
    ) {
        val (before, after) = releases(rows().first())
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")
        val lost = LostNames(classes = mapOf(ComputedPay.Amount::class.java.name to setOf("summary")))
        Baseline.of(before, 10, generatorRevision = 2, lostNames = lost).write(baseline)
        ManifestJson.write(after, current)

        assertThrows<IllegalStateException> { ManifestTools.checkCompatibility(baseline, current, report, OWNER) }
            .message.assert().contains(
                "was recorded by schema generator revision 2, but this build uses revision 3",
                "run updateWowManifestBaseline",
            )
        ManifestTools.recordBaseline(current, baseline, allowBreaking = false, report, OWNER)
        Baseline.read(baseline).let { recorded ->
            recorded.generatorRevision.assert().isEqualTo(3)
            recorded.lostNames.assert().isEqualTo(lost)
        }
        ManifestTools.checkCompatibility(baseline, current, report, OWNER).assert().isZero()
    }

    @Test
    fun `a field a type lost since revision 2 is still refused`() {
        val (before, after) = releases(rows().first())
        val key = after.defs.entries
            .single { (_, def) -> (def as Map<*, *>)[CLASS_KEYWORD] == ComputedPay.Amount::class.java.name }.key
        val amount = after.defs.getValue(key) as Map<*, *>
        val lessened = after.def(
            key,
            schema("kind" to (amount["properties"] as Map<*, *>)["kind"], required = listOf("kind")) +
                (CLASS_KEYWORD to ComputedPay.Amount::class.java.name),
        )
        val report = ManifestCompatibility.compare(before, lessened)
        report.unreadable.map { it.path }.assert().contains("$CART.events[ItemAdded].schema.payment.anyOf[0].cents")
        report.breaking.map { it.path }.assert().contains("$CART.commands[AddItem].schema.payment.anyOf[0]")
    }

    /** Each change of the definition `s.T` from [old] to [new], as a client sends it, as it is read and as stored. */
    private fun changes(
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        defs: Map<String, Any?> = emptyMap(),
    ): List<String> = SchemaDirection.entries.flatMap { direction ->
        SchemaCompatibility(defs + ("s.T" to old), defs + ("s.T" to new)).compare(
            "s",
            "#/\$defs/s.T",
            "#/\$defs/s.T",
            direction = direction,
            event = EventRead(HeldBy.records(1)).takeIf { direction == SchemaDirection.STORED },
        ).map { it.toString() }
    }

    private fun typeIdPart(id: String) = schema("kind" to mapOf("const" to id), required = listOf("kind"))

    private fun identified(id: String, own: Map<String, Any?>) =
        mapOf("allOf" to listOf(own + (CLASS_KEYWORD to "s.T"), typeIdPart(id)), CLASS_KEYWORD to "s.T")

    @Test
    fun `a type id given to the constructor, of text or of an enumeration, is one value in either spelling`() {
        val kinds = mapOf(
            "s.Kind" to mapOf("type" to "string", "enum" to listOf("CARD", "CASH"), CLASS_KEYWORD to "s.Kind"),
        )
        val kind = mapOf("\$ref" to "#/\$defs/s.Kind")
        fun now(property: Map<String, Any?>) =
            schema("kind" to property, "number" to STRING, required = listOf("kind", "number")) +
                (CLASS_KEYWORD to "s.T")

        fun before(property: Map<String, Any?>) =
            identified("CARD", schema("kind" to property, "number" to STRING, required = listOf("number")))

        changes(before(STRING), now(STRING + ("const" to "CARD"))).assert().isEmpty()
        // The generator says the value alone; a hand-written schema may name the enumeration beside it.
        changes(before(kind), now(mapOf("const" to "CARD")), kinds).assert().isEmpty()
        changes(before(kind), now(kind + ("const" to "CARD")), kinds).assert().isEmpty()

        // Another type id, or none, is a change of the property itself.
        changes(before(STRING), now(STRING + ("const" to "CASH"))).assert()
            .contains("UNREADABLE s.kind: const changed from CARD to CASH")
        changes(before(STRING), now(STRING)).assert().contains(
            "ADDITIVE s.kind: const CARD lifted",
            "BREAKING s.kind: const CARD lifted",
        )
        changes(before(STRING), now(mapOf("type" to "integer", "format" to "int32"))).assert()
            .contains("UNREADABLE s.kind: type narrowed from [string] to [integer]")
    }

    @Test
    fun `a const beside an unchanged enum still reports a changed or lifted value`() {
        val kinds = mapOf(
            "s.Kind" to mapOf("type" to "string", "enum" to listOf("CARD", "CASH"), CLASS_KEYWORD to "s.Kind"),
        )
        val kind = mapOf("\$ref" to "#/\$defs/s.Kind")
        fun now(property: Map<String, Any?>) =
            schema("kind" to property, "number" to STRING, required = listOf("kind", "number")) +
                (CLASS_KEYWORD to "s.T")
        fun before(property: Map<String, Any?>) =
            identified("CARD", schema("kind" to property, "number" to STRING, required = listOf("number")))

        changes(now(kind + ("const" to "CARD")), now(kind + ("const" to "CASH")), kinds).assert().contains(
            "BREAKING s.kind: const changed from CARD to CASH",
            "UNREADABLE s.kind: const changed from CARD to CASH",
        )
        changes(before(kind), now(kind), kinds).assert().contains(
            "ADDITIVE s.kind: enum value CASH added",
            "BREAKING s.kind: enum value CASH added",
        )
        changes(now(kind + ("const" to "CARD")), now(kind), kinds).assert().contains(
            "ADDITIVE s.kind: enum value CASH added",
            "BREAKING s.kind: enum value CASH added",
        )
        val oldUnion = mapOf(
            "anyOf" to listOf(now(kind + ("const" to "CARD"))),
            "x-wow-type-id" to mapOf("property" to "kind"),
        )
        val newUnion = mapOf(
            "anyOf" to listOf(now(kind + ("const" to "CASH"))),
            "x-wow-type-id" to mapOf("property" to "kind"),
        )
        changes(oldUnion, newUnion, kinds).assert().contains(
            "BREAKING s.anyOf[0]: alternative no longer accepted",
            "BREAKING s.anyOf[0]: alternative added",
            "UNREADABLE s.anyOf[0]: alternative no longer accepted",
        )
        val oldInUnion = mapOf(
            "anyOf" to listOf(
                schema(
                    "kind" to mapOf("const" to "one"),
                    "role" to (kind + ("const" to "CARD")),
                    required = listOf("kind", "role"),
                ) + (CLASS_KEYWORD to "s.T"),
            ),
            "x-wow-type-id" to mapOf("property" to "kind"),
        )
        val newInUnion = mapOf(
            "anyOf" to listOf(
                schema(
                    "kind" to mapOf("const" to "one"),
                    "role" to (kind + ("const" to "CASH")),
                    required = listOf("kind", "role"),
                ) + (CLASS_KEYWORD to "s.T"),
            ),
            "x-wow-type-id" to mapOf("property" to "kind"),
        )
        changes(oldInUnion, newInUnion, kinds).assert().contains(
            "BREAKING s.anyOf[0]: alternative no longer accepted",
            "BREAKING s.anyOf[0]: alternative added",
            "UNREADABLE s.anyOf[0]: alternative no longer accepted",
        )
    }

    @Test
    fun `a recursive subtype's type id beside the reference to its object is one value in either spelling`() {
        val next = mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/s.T")))
        val own = schema("kind" to (STRING + ("readOnly" to true)), "next" to next, required = listOf("kind")) +
            (CLASS_KEYWORD to "s.T")
        val before = mapOf("\$ref" to "#/\$defs/s.T-2", CLASS_KEYWORD to "s.T") + typeIdPart("node")
        val now = schema("kind" to (STRING + ("const" to "node")), "next" to next, required = listOf("kind")) +
            (CLASS_KEYWORD to "s.T")
        changes(before, now, mapOf("s.T-2" to own)).assert().isEmpty()
    }

    @Test
    fun `two schemas of the earlier spelling, as declared ones may be, compare part by part as they are written`() {
        fun declared(own: Map<String, Any?>) = identified("card", schema("kind" to own, required = listOf("kind")))
        changes(declared(STRING), declared(STRING)).assert().isEmpty()
        changes(declared(STRING), declared(mapOf("type" to "integer", "format" to "int32"))).assert()
            .contains("UNREADABLE s.kind.allOf[0]: type narrowed from [string] to [integer]")
    }

    private val home = schema("home_city" to STRING, "home_zip" to STRING, required = listOf("home_city", "home_zip"))

    private fun unwrapped(vararg properties: Pair<String, Any?>, alias: String? = "town"): Map<String, Any?> {
        val held = listOf("home_city" to STRING, "home_zip" to STRING, *properties).sortedBy { it.first }
        val said = schema(*held.toTypedArray(), required = held.map { it.first }) +
            mapOf(CLASS_KEYWORD to "s.T", "x-wow-json-reader" to "unwrapped")
        return if (alias == null) said else said + ("x-wow-json-alias" to mapOf("home_city" to listOf(alias)))
    }

    @Test
    fun `the former names of a prefixed unwrapped member are read by the names it is written by`() {
        val part = home + mapOf(CLASS_KEYWORD to "s.Home", "x-wow-json-alias" to mapOf("city" to listOf("town")))
        val before = schema("id" to STRING, required = listOf("id")) +
            mapOf(CLASS_KEYWORD to "s.T", "allOf" to listOf(part))
        changes(before, unwrapped("id" to STRING)).assert().isEmpty()
        // A former name no longer read is what it was before.
        changes(before, unwrapped("id" to STRING, alias = null)).assert()
            .anyMatch { it.startsWith("UNREADABLE s.town: ") }
    }

    @Test
    fun `a prefixed unwrapped member whose holding property writes the type id requires the names it is written by`() {
        val part = home + mapOf("required" to listOf("city", "zip"), CLASS_KEYWORD to "s.Home")
        val before = identified("order", schema("id" to STRING, required = listOf("id")) + ("allOf" to listOf(part)))
        val now = unwrapped("id" to STRING, "kind" to mapOf("const" to "order"), alias = null)
        changes(before, now).assert().isEmpty()
    }

    @Test
    fun `an unwrapped name no one property tells is left as it is said`() {
        // `city` is around no one name: two hold it with a prefix the other has not.
        val part = schema("a_city" to STRING, "b_city" to STRING) +
            mapOf(CLASS_KEYWORD to "s.Home", "x-wow-json-alias" to mapOf("city" to listOf("town")))
        val both = schema("id" to STRING) + mapOf(CLASS_KEYWORD to "s.T", "allOf" to listOf(part))
        changes(both, both).assert().isEmpty()

        // An unwrapped part with no properties key leaves names as they are said.
        val bare = mapOf(CLASS_KEYWORD to "s.Empty", "required" to listOf("city"))
        val withBare = schema("id" to STRING) + mapOf(CLASS_KEYWORD to "s.T", "allOf" to listOf(bare))
        changes(withBare, withBare).assert().isEmpty()
    }

    @Test
    fun `an allOf that is not one declared schema beside one const is left as written`() {
        val twoConsts = mapOf("allOf" to listOf(mapOf("const" to "a"), mapOf("const" to "b")))
        val noConst = mapOf("allOf" to listOf(STRING, mapOf("minLength" to 1)))
        val withFalse = mapOf("allOf" to listOf(false, mapOf("const" to "a")))
        val onlyConst = mapOf("allOf" to listOf(mapOf("const" to "a")))
        val target = STRING + ("const" to "a")
        for (weird in listOf(twoConsts, noConst, withFalse, onlyConst)) {
            changes(
                schema("kind" to weird) + (CLASS_KEYWORD to "s.T"),
                schema("kind" to target) + (CLASS_KEYWORD to "s.T"),
            ).assert().isNotEmpty()
        }
    }

    private companion object {
        const val OWNER = "project ':shop-server'"

        /** A subtype of revision 2: the [type]'s object of [properties], and the part of its type id [id]. */
        private fun subtype(
            type: Class<*>,
            id: String,
            properties: String,
            required: String,
            isDefault: Boolean = false,
        ): String {
            val requires = if (isDefault) "" else ""","required":["kind"]"""
            return """{"allOf":[{"type":"object","properties":{$properties},"required":[$required],""" +
                """"x-wow-class":"${type.name}"},{"type":"object","properties":{"kind":{"const":"$id"}}$requires}],""" +
                """"x-wow-class":"${type.name}"}"""
        }

        private const val COMPUTED = """"kind":{"type":"string","readOnly":true}"""

        private fun rows(): List<Row> = listOf(
            computedRow(),
            onlySubtypeRow(),
            constructorTypeIdRow(),
            enumTypeIdRow(),
            defaultClassRow(),
        )

        private fun computedRow(): Row = Row(
            "a computed type id",
            ComputedPay::class.java,
            ComputedHolder::class.java,
            """{"anyOf":[""" +
                subtype(
                    ComputedPay.Amount::class.java,
                    "amount",
                    """"cents":{"type":"integer","format":"int64"},$COMPUTED""",
                    """"cents","kind"""",
                ) + "," +
                subtype(
                    ComputedPay.Points::class.java,
                    "points",
                    """"count":{"type":"integer","format":"int32"},$COMPUTED""",
                    """"count","kind"""",
                ) + """],"x-wow-class":"${ComputedPay::class.java.name}"}""",
        )

        private fun onlySubtypeRow(): Row = Row(
            "a computed type id of a type's one subtype",
            OnlyPay::class.java,
            OnlyHolder::class.java,
            """{"allOf":[""" +
                subtype(
                    OnlyPay.Amount::class.java,
                    "amount",
                    """"cents":{"type":"integer","format":"int64"},$COMPUTED""",
                    """"cents","kind"""",
                ) + """],"x-wow-class":"${OnlyPay::class.java.name}"}""",
        )

        private fun constructorTypeIdRow(): Row = Row(
            "a type id given to the constructor",
            GrowExistingTwo::class.java,
            GrowExistingTwoHolder::class.java,
            """{"anyOf":[""" +
                subtype(
                    GrowExistingTwo.Card::class.java,
                    "card",
                    """"kind":{"type":"string"},"number":{"type":"string"}""",
                    """"number"""",
                ) + "," +
                subtype(
                    GrowExistingTwo.Bank::class.java,
                    "bank",
                    """"iban":{"type":"string"},"kind":{"type":"string"}""",
                    """"iban"""",
                ) + """],"x-wow-class":"${GrowExistingTwo::class.java.name}"}""",
        )

        private fun enumTypeIdRow(): Row = Row(
            "a type id of an enumeration",
            EnumPay::class.java,
            EnumHolder::class.java,
            """{"anyOf":[""" +
                subtype(
                    EnumPay.Card::class.java,
                    "CARD",
                    """${enumKind()},"number":{"type":"string"}""",
                    """"kind","number"""",
                ) + "," +
                subtype(
                    EnumPay.Cash::class.java,
                    "CASH",
                    """${enumKind()},"till":{"type":"string"}""",
                    """"kind","till"""",
                ) + """],"x-wow-class":"${EnumPay::class.java.name}"}""",
        )

        private fun defaultClassRow(): Row = Row(
            "a type id a value of the default class is read without",
            DefaultTerm::class.java,
            DefaultHolder::class.java,
            """{"anyOf":[""" +
                subtype(
                    DefaultTerm.Days::class.java,
                    "days",
                    """"days":{"type":"integer","format":"int32"},$COMPUTED""",
                    """"days","kind"""",
                    isDefault = true,
                ) + "," +
                subtype(
                    DefaultTerm.Months::class.java,
                    "months",
                    """$COMPUTED,"months":{"type":"integer","format":"int32"}""",
                    """"kind","months"""",
                ) + """],"x-wow-class":"${DefaultTerm::class.java.name}"}""",
        )

        /** The property of a computed type id of [PayKind], in place, as revision 2 wrote an enumeration used once. */
        private fun enumKind(): String =
            """"kind":{"type":"string","enum":["CARD","CASH"],"x-wow-class":"${PayKind::class.java.name}",""" +
                """"readOnly":true}"""
    }
}
