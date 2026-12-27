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
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Build
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Member
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.LostNames
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The names a type of one subtype lost stay guarded (#10491) now that it is a union that says where its type id is
 * (`x-wow-type-id`, #10484): the subtype is told by that id, an `EXISTING_PROPERTY` one too, and what its class lost is
 * kept by its own class, not the type's.
 */
class OneSubtypeLostNamesTest {
    private val nullableInt = mapOf("type" to listOf("integer", "null"), "format" to "int32")

    private fun eventManifest(holder: Class<*>, version: String): Manifest =
        Member.EVENT.manifest(holder, version).let { base ->
            @Suppress("UNCHECKED_CAST")
            val body = base.defs.getValue("shop.ItemAdded") as Map<String, Any?>
            base.def("shop.ItemAdded", body + (CLASS_KEYWORD to holder.name))
        }

    @Test
    fun `the one subtype replaced by another keeps its fields under its type id, and refuses them back`(
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(eventManifest(OlCardHolder::class.java, "10.1.0"))
        build.record()
        build.write(eventManifest(OlBankHolder::class.java, "11.0.0"))
        build.record(discardHistory = true)
        build.lostNames().subtypes.assert()
            .isEqualTo(mapOf(OlBankPay::class.java.name to mapOf("card" to setOf("holder", "number"))))
        build.check().assert().isZero()
        build.write(eventManifest(OlCardBackHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { build.record(discardHistory = true) }.message.assert()
            .contains("${Member.EVENT.path}.schema.payment.anyOf[1].number", "which no version and no flag allows")
    }

    @Test
    fun `a union of EXISTING_PROPERTY narrowed to one of its classes keeps the other by its type id`(
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(eventManifest(OlKindHolder::class.java, "10.1.0"))
        build.record()
        // The class alone: `kind` is its property too, which holds the one `const` it has.
        build.write(eventManifest(OlKindBankHolder::class.java, "11.0.0"))
        build.record(discardHistory = true)
        build.lostNames().subtypes.assert()
            .isEqualTo(mapOf("${OlKindBankHolder::class.java.name}#payment" to mapOf("card" to setOf("number"))))
        build.check().assert().isZero()
        build.write(eventManifest(OlKindBackHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { build.record(discardHistory = true) }.message.assert()
            .contains("${Member.EVENT.path}.schema.payment.anyOf[1].number", "which no version and no flag allows")
    }

    private fun event(version: String, payment: Map<String, Any?>): Manifest = BASELINE
        .def("shop.ItemAdded", schema("payment" to payment) + (CLASS_KEYWORD to "shop.ItemAdded"))
        .copyWith(service = ServiceInfo("shop-service", version))

    private fun plain(vararg properties: Pair<String, Any?>): Map<String, Any?> =
        schema("holder" to STRING, *properties) + (CLASS_KEYWORD to "shop.PlainPay")

    /** A type of one subtype, `card`, as the generator writes it. */
    private fun oneSubtype(vararg properties: Pair<String, Any?>): Map<String, Any?> = mapOf(
        "anyOf" to listOf(
            schema("kind" to mapOf("const" to "card"), "holder" to STRING, *properties, required = listOf("kind")) +
                (CLASS_KEYWORD to "shop.Card"),
        ),
        SchemaDialect.TYPE_ID to mapOf("property" to "kind"),
        CLASS_KEYWORD to "shop.Pay",
    )

    /** Records [next] over a baseline of [before] that lost `summary` of [owner], and gives what the baseline keeps. */
    private fun recorded(directory: File, owner: String, before: Manifest, next: Manifest): LostNames {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        Baseline.of(before, 10, lostNames = LostNames(classes = mapOf(owner to setOf("summary")))).write(baseline)
        ManifestJson.write(next, current)
        val report = File(directory, "report.txt")
        ManifestTools.recordBaseline(current, baseline, true, report, "project ':shop-server'", discardHistory = true)
        return Baseline.read(baseline).lostNames
    }

    @Test
    fun `a plain class made a type of one subtype hands what it lost to that subtype`(@TempDir directory: File) {
        val before = event("10.1.0", plain())
        recorded(File(directory, "kept"), "shop.PlainPay", before, event("11.0.0", oneSubtype()))
            .assert().isEqualTo(LostNames(classes = mapOf("shop.Card" to setOf("summary"))))
        assertThrows<IllegalStateException> {
            val back = event("11.0.0", oneSubtype("summary" to nullableInt))
            recorded(File(directory, "back"), "shop.PlainPay", before, back)
        }.message.assert().contains("payment.anyOf[0].summary", "which no version and no flag allows")
    }

    @Test
    fun `a type of one subtype made a plain class hands it what the subtype's own class lost`(
        @TempDir directory: File,
    ) {
        val before = event("10.1.0", oneSubtype())
        recorded(File(directory, "kept"), "shop.Card", before, event("11.0.0", plain()))
            .assert().isEqualTo(LostNames(classes = mapOf("shop.PlainPay" to setOf("kind", "summary"))))
        assertThrows<IllegalStateException> {
            recorded(File(directory, "back"), "shop.Card", before, event("11.0.0", plain("summary" to nullableInt)))
        }.message.assert().contains("payment.summary", "which no version and no flag allows")
    }

    @Test
    fun `a directly held EXISTING_PROPERTY subtype made a plain class keeps its dropped type id in lostNames`(
        @TempDir directory: File,
    ) {
        val directSubtype = schema(
            "kind" to (STRING + ("const" to "card")),
            "holder" to STRING,
            required = listOf("holder", "kind"),
        ) + (CLASS_KEYWORD to "shop.Card")
        val before = event("10.1.0", directSubtype)
        recorded(File(directory, "direct"), "shop.Card", before, event("11.0.0", plain()))
            .assert().isEqualTo(LostNames(classes = mapOf("shop.PlainPay" to setOf("kind", "summary"))))
    }

    @Test
    fun `two nullable types of one subtype that say no type id keep what a subtype removed before had`(
        @TempDir directory: File,
    ) {
        val card = mapOf(
            "allOf" to listOf(
                schema("holder" to STRING, required = listOf("holder")) + (CLASS_KEYWORD to "shop.Card"),
                schema("kind" to mapOf("const" to "card"), required = listOf("kind")),
            ),
            CLASS_KEYWORD to "shop.Card",
        )
        // As revision 2 wrote `Pay?` of one subtype, and as a declared schema may still be written, on both sides.
        val nullablePay = mapOf(
            "anyOf" to listOf(
                mapOf("type" to "null"),
                mapOf("allOf" to listOf(card), CLASS_KEYWORD to "shop.Pay"),
            ),
        )
        val lost = LostNames(subtypes = mapOf("shop.Pay" to mapOf("bank" to setOf("iban"))))
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")
        Baseline.of(event("10.1.0", nullablePay), 10, lostNames = lost).write(baseline)
        ManifestJson.write(event("10.2.0", nullablePay), current)
        ManifestTools.recordBaseline(current, baseline, false, report, "project ':shop-server'")
        Baseline.read(baseline).lostNames.assert().isEqualTo(lost)
        ManifestTools.checkCompatibility(baseline, current, report, "project ':shop-server'").assert().isZero()
    }

    @Test
    fun `a recorded path into a type of one subtype names what it leads to by the subtype's class`(
        @TempDir directory: File,
    ) {
        fun owner(id: String, own: String) =
            schema("kind" to mapOf("const" to id), own to STRING, required = listOf("kind")) +
                (CLASS_KEYWORD to "shop.$id")

        val manifest = event(
            "10.1.0",
            oneSubtype("owner" to mapOf("anyOf" to listOf(owner("company", "vat"), owner("person", "name")))),
        )
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        ManifestJson.write(manifest, current)
        Baseline.of(manifest, 10).write(baseline)
        baseline.writeText(
            baseline.readText().trimEnd().removeSuffix("}") +
                """, "eventTombstones": { "shop.cart.ItemAdded": { "revision": 1, "fields": {""" +
                """ "payment.owner.anyOf[kind=\"person\"].phone": { "type": "string" } } } } }""",
        )
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, File(directory, "report.txt"), "project ':shop-server'")
        }.message.assert().contains(
            "payment.owner.anyOf[kind=\"person\"].phone (of a subtype)",
            "Paste under \"lostNames\": {\"subtypes\": {\"shop.Card#owner\": {\"person\": [\"phone\"]}}}",
        )
    }

    @Test
    fun `an uncompared generator revision follows a class within a type of one subtype made a plain class`(
        @TempDir directory: File,
    ) {
        fun address(name: String) = schema("zip" to STRING) + (CLASS_KEYWORD to name)
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val before = event("10.1.0", oneSubtype("address" to mapOf("\$ref" to "#/\$defs/shop.OldAddress")))
            .def("shop.OldAddress", address("shop.OldAddress"))
        Baseline.of(
            before,
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.OldAddress" to setOf("summary"))),
        ).write(baseline)
        val after = event("11.0.0", plain("address" to mapOf("\$ref" to "#/\$defs/shop.NewAddress")))
            .def("shop.NewAddress", address("shop.NewAddress"))
        ManifestJson.write(after, current)
        ManifestTools.recordBaseline(current, baseline, true, File(directory, "report.txt"), "project ':shop-server'")
        Baseline.read(baseline).lostNames.classes.assert()
            .isEqualTo(mapOf("shop.NewAddress" to setOf("summary")))
    }
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
private sealed interface OlCardPay {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : OlCardPay
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
private sealed interface OlBankPay {
    @JsonTypeName("bank")
    data class Bank(val iban: String) : OlBankPay
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
private sealed interface OlCardBackPay {
    @JsonTypeName("bank")
    data class Bank(val iban: String) : OlCardBackPay

    @JsonTypeName("card")
    data class Card(val holder: String, val number: Int? = null) : OlCardBackPay
}

private data class OlCardHolder(val payment: OlCardPay)
private data class OlBankHolder(val payment: OlBankPay)
private data class OlCardBackHolder(val payment: OlCardBackPay)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.EXISTING_PROPERTY,
    property = "kind",
    visible = true,
)
private sealed interface OlKindPay {
    @JsonTypeName("bank")
    data class Bank(val iban: String, val kind: String = "bank") : OlKindPay

    @JsonTypeName("card")
    data class Card(val number: String, val kind: String = "card") : OlKindPay
}

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.EXISTING_PROPERTY,
    property = "kind",
    visible = true,
)
private sealed interface OlKindBackPay {
    @JsonTypeName("bank")
    data class Bank(val iban: String, val kind: String = "bank") : OlKindBackPay

    @JsonTypeName("card")
    data class Card(val number: Int? = null, val kind: String = "card") : OlKindBackPay
}

private data class OlKindHolder(val payment: OlKindPay)
private data class OlKindBankHolder(val payment: OlKindPay.Bank)
private data class OlKindBackHolder(val payment: OlKindBackPay)
