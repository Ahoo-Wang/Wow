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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Build
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Member
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.LostNames
import me.ahoo.wow.manifest.tools.schema.JsonReading
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Regression tests for #10491 blind-review findings (LN-1..LN-7, LN-9, LN-10).
 */
class LostNamesReviewRegressionsTest {
    private val owner = "project ':shop-server'"
    private val nullableInt = mapOf("type" to listOf("integer", "null"), "format" to "int32")

    @Test
    fun `LN-1 plain class becoming a union keeps dropped computed and live fields guarded on events and commands`(
        @TempDir directory: File,
    ) {
        for (member in listOf(Member.EVENT, Member.COMMAND)) {
            for (matched in listOf(true, false)) {
                verifyPlainDropsFieldsIntoUnion(File(directory, "${member.name}-$matched"), member, matched)
            }
        }
    }

    private fun verifyPlainDropsFieldsIntoUnion(directory: File, member: Member, matched: Boolean) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")

        fun manifest(version: String, payment: Map<String, Any?>) =
            member.manifest(GrowPlainHolderOfHolder::class.java, version).let { base ->
                val rootKey = if (member == Member.EVENT) "shop.ItemAdded" else "shop.AddItem"
                base.def(
                    rootKey,
                    schema("payment" to payment, required = listOf("payment")) + (CLASS_KEYWORD to "shop.Root"),
                )
            }

        val plainProps = linkedMapOf<String, Any?>(
            "holder" to STRING,
            "number" to STRING,
            "summary" to (STRING + ("readOnly" to true)),
        )
        if (matched) plainProps["kind"] = mapOf("const" to "card")
        val plainV1 = mapOf(
            "type" to "object",
            "properties" to plainProps,
            "required" to if (matched) listOf("holder", "kind", "number") else listOf("holder", "number"),
            CLASS_KEYWORD to "shop.PlainCard",
        )

        fun union(cardExtra: Pair<String, Any?>? = null, bankExtra: Pair<String, Any?>? = null): Map<String, Any?> {
            fun branch(id: String, cls: String, extra: Pair<String, Any?>?): Map<String, Any?> {
                val props = linkedMapOf<String, Any?>("kind" to mapOf("const" to id), "holder" to STRING)
                if (extra != null) props[extra.first] = extra.second
                return mapOf(
                    "type" to "object",
                    "properties" to props,
                    "required" to listOf("kind", "holder"),
                    CLASS_KEYWORD to cls,
                )
            }
            return mapOf(
                "anyOf" to listOf(branch("card", "shop.Card", cardExtra), branch("bank", "shop.Bank", bankExtra)),
                CLASS_KEYWORD to "shop.Pay",
            )
        }

        // v1: plain class with live `number` and computed `summary`.
        ManifestJson.write(manifest("10.1.0", plainV1), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)

        // v2: becomes union dropping both `summary` and `number` in the same release.
        ManifestJson.write(manifest("11.0.0", union()), current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        val expected = if (matched) {
            mapOf("shop.Card" to setOf("number", "summary"))
        } else {
            mapOf("shop.Card" to setOf("number", "summary"), "shop.Bank" to setOf("number", "summary"))
        }
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(expected)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // v3: Card re-adding `summary: Int?` or `number: Int?` is REFUSED (pinned)!
        for (field in listOf("summary", "number")) {
            ManifestJson.write(manifest("12.0.0", union(cardExtra = field to nullableInt)), current)
            assertThrows<IllegalStateException> {
                ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
            }.message.assert().contains("payment.anyOf[0].$field", "which no version and no flag allows")
        }
        // Unmatched case also refuses Bank reclaiming `summary`; matched case allows Bank to add it.
        ManifestJson.write(manifest("12.0.0", union(bankExtra = "summary" to nullableInt)), current)
        if (matched) {
            ManifestTools.recordBaseline(current, baseline, true, report, owner)
            ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
        } else {
            assertThrows<IllegalStateException> {
                ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
            }.message.assert().contains("payment.anyOf[1].summary", "which no version and no flag allows")
        }
    }

    @Test
    fun `LN-2 union narrowed to surviving subtype refuses unnamed survivor drops and records dropped computed fields`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")

        fun manifest(version: String, payment: Map<String, Any?>) = BASELINE.def(
            "shop.ItemAdded",
            schema("payment" to payment, required = listOf("payment")) + (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", version))

        val bankV1 = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "kind" to mapOf("const" to "bank"),
                "iban" to STRING,
                "branch" to STRING,
                "summary" to (STRING + ("readOnly" to true)),
            ),
            "required" to listOf("kind", "iban", "branch"),
            CLASS_KEYWORD to "shop.Bank",
        )
        val cardV1 = mapOf(
            "type" to "object",
            "properties" to mapOf("kind" to mapOf("const" to "card"), "holder" to STRING),
            "required" to listOf("kind", "holder"),
            CLASS_KEYWORD to "shop.Card",
        )
        ManifestJson.write(
            manifest("10.1.0", mapOf("anyOf" to listOf(cardV1, bankV1), CLASS_KEYWORD to "shop.Pay")),
            current,
        )
        ManifestTools.recordBaseline(current, baseline, false, report, owner)

        // v2a: narrowing to plain Bank dropping live `branch` without @JsonIgnoreProperties is REFUSED (pinned)!
        val bankPlainUnnamed = mapOf(
            "type" to "object",
            "properties" to mapOf("iban" to STRING),
            "required" to listOf("iban"),
            CLASS_KEYWORD to "shop.Bank",
        )
        ManifestJson.write(manifest("11.0.0", bankPlainUnnamed), current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        }.message.assert().contains("payment.branch", "which no version and no flag allows")

        // v2b: giving up `branch` in @JsonIgnoreProperties records `summary`, `kind`, and `holder` in lostNames.
        val bankPlainGivenUp = bankPlainUnnamed + (JsonReading.GIVEN_UP to listOf("branch"))
        ManifestJson.write(manifest("11.0.0", bankPlainGivenUp), current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(
            mapOf("shop.Bank" to setOf("holder", "kind", "summary")),
        )
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // v3: Bank reclaiming `summary: Int?` is REFUSED (pinned)!
        val bankReclaimsSummary = mapOf(
            "type" to "object",
            "properties" to mapOf("iban" to STRING, "summary" to nullableInt),
            "required" to listOf("iban"),
            CLASS_KEYWORD to "shop.Bank",
            JsonReading.GIVEN_UP to listOf("branch"),
        )
        ManifestJson.write(manifest("12.0.0", bankReclaimsSummary), current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        }.message.assert().contains("payment.summary", "which no version and no flag allows")
    }

    @Test
    fun `LN-3 property-level 2-to-1-to-2 and 2-to-1-to-plain keep removed subtype fields guarded`(
        @TempDir directory: File,
    ) {
        fun propManifest(holder: Class<*>, version: String) = Member.EVENT.manifest(holder, version).let { base ->
            @Suppress("UNCHECKED_CAST")
            val body = base.defs.getValue("shop.ItemAdded") as Map<String, Any?>
            base.def("shop.ItemAdded", body + (CLASS_KEYWORD to holder.name))
        }
        val prop = Build(File(directory, "prop-2-1-2"))
        prop.write(propManifest(Ln3PropTwoHolder::class.java, "10.1.0"))
        prop.record()
        prop.write(propManifest(Ln3PropSingleBankHolder::class.java, "11.0.0"))
        prop.record(discardHistory = true)
        prop.check().assert().isZero()
        prop.write(propManifest(Ln3PropTwoRestoredHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { prop.record(discardHistory = true) }.message.assert()
            .contains("${Member.EVENT.path}.schema.payment.anyOf[0].number", "which no version and no flag allows")

        val toPlain = Build(File(directory, "prop-2-1-plain"))
        toPlain.write(propManifest(Ln3PropTwoHolder::class.java, "10.1.0"))
        toPlain.record()
        toPlain.write(propManifest(Ln3PropSingleBankHolder::class.java, "11.0.0"))
        toPlain.record(discardHistory = true)
        toPlain.write(propManifest(Ln3PropPlainBankHolder::class.java, "12.0.0"))
        toPlain.record(discardHistory = true)
        toPlain.lostNames().classes.assert().isEqualTo(
            mapOf(Ln3Bank::class.java.name to setOf("holder", "kind", "number")),
        )
        toPlain.check().assert().isZero()
    }

    @Test
    fun `LN-3 ref-folded class-level 2-to-1-to-2 refuses removed subtype reclaiming its fields`(
        @TempDir directory: File,
    ) {
        val refBase = File(directory, "baseline.json")
        val refCur = File(directory, "manifest.json")
        val refRep = File(directory, "report.txt")
        val bankDef = mapOf(
            "type" to "object",
            "properties" to mapOf("kind" to mapOf("const" to "bank"), "iban" to STRING),
            "required" to listOf("kind", "iban"),
            CLASS_KEYWORD to "shop.Bank",
        )
        val cardDef = mapOf(
            "type" to "object",
            "properties" to mapOf("kind" to mapOf("const" to "card"), "holder" to STRING, "number" to STRING),
            "required" to listOf("kind", "holder", "number"),
            CLASS_KEYWORD to "shop.Card",
        )
        val cardIntDef = mapOf(
            "type" to "object",
            "properties" to mapOf("kind" to mapOf("const" to "card"), "holder" to STRING, "number" to nullableInt),
            "required" to listOf("kind", "holder"),
            CLASS_KEYWORD to "shop.Card",
        )
        fun refManifest(version: String, payDef: Map<String, Any?>, cardSchema: Map<String, Any?> = cardDef) = BASELINE
            .def(
                "shop.ItemAdded",
                schema("payment" to mapOf("\$ref" to "#/\$defs/shop.Pay")) + (CLASS_KEYWORD to "shop.ItemAdded"),
            )
            .def("shop.Pay", payDef)
            .def("shop.Bank", bankDef)
            .def("shop.Card", cardSchema)
            .copyWith(service = ServiceInfo("shop-service", version))

        val twoPay = mapOf(
            "anyOf" to listOf(mapOf("\$ref" to "#/\$defs/shop.Card"), mapOf("\$ref" to "#/\$defs/shop.Bank")),
            CLASS_KEYWORD to "shop.Pay",
        )
        val onePayFolded = mapOf("\$ref" to "#/\$defs/shop.Bank", CLASS_KEYWORD to "shop.Pay")

        ManifestJson.write(refManifest("10.1.0", twoPay), refCur)
        ManifestTools.recordBaseline(refCur, refBase, false, refRep, owner)
        ManifestJson.write(refManifest("11.0.0", onePayFolded), refCur)
        ManifestTools.recordBaseline(refCur, refBase, true, refRep, owner, discardHistory = true)
        Baseline.read(refBase).lostNames.subtypes.assert().isEqualTo(
            mapOf("shop.Pay" to mapOf("card" to setOf("holder", "number"))),
        )
        ManifestTools.checkCompatibility(refBase, refCur, refRep, owner).assert().isZero()
        ManifestJson.write(refManifest("12.0.0", twoPay, cardSchema = cardIntDef), refCur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(refCur, refBase, true, refRep, owner, discardHistory = true)
        }.message.assert().contains("payment.anyOf[0].number", "which no version and no flag allows")
    }

    @Test
    fun `LN-4 uncompared generator revision follows nested class rename and refuses unplaceable guards`(
        @TempDir directory: File,
    ) {
        val renDir = File(directory, "nested-rename")
        val renBase = File(renDir, "baseline.json")
        val renCur = File(renDir, "manifest.json")
        val renRep = File(renDir, "report.txt")
        val oldManifest = BASELINE
            .def(
                "shop.ItemAdded",
                schema("card" to mapOf("\$ref" to "#/\$defs/shop.OldCard")) + (CLASS_KEYWORD to "shop.ItemAdded"),
            )
            .def(
                "shop.OldCard",
                schema("holder" to STRING) + (CLASS_KEYWORD to "shop.OldCard") + (JsonReading.GIVEN_UP to listOf("count")),
            )
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(
            oldManifest,
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.OldCard" to setOf("summary"))),
        ).write(renBase)

        val newReusing = BASELINE
            .def(
                "shop.ItemAdded",
                schema("card" to mapOf("\$ref" to "#/\$defs/shop.NewCard")) + (CLASS_KEYWORD to "shop.ItemAdded"),
            )
            .def(
                "shop.NewCard",
                schema("holder" to STRING, "summary" to nullableInt, "count" to STRING) + (CLASS_KEYWORD to "shop.NewCard"),
            )
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(newReusing, renCur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(renCur, renBase, true, renRep, owner, discardHistory = true)
        }.message.assert().contains("summary", "count", "which no version and no flag allows")

        val unplaceDir = File(directory, "unplaceable")
        val unplaceBase = File(unplaceDir, "baseline.json")
        val unplaceCur = File(unplaceDir, "manifest.json")
        val unplaceRep = File(unplaceDir, "report.txt")
        Baseline.of(
            oldManifest,
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.OldCard" to setOf("summary"))),
        ).write(unplaceBase)
        val changedToString = BASELINE.def(
            "shop.ItemAdded",
            schema("card" to STRING) + (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(changedToString, unplaceCur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(unplaceCur, unplaceBase, true, unplaceRep, owner, discardHistory = true)
        }.message.assert().contains("summary", "count", "could not be matched across the generator revision change")
    }

    @Test
    fun `LN-4 uncompared generator revision carries union-to-plain subtype guards onto plain class`(
        @TempDir directory: File,
    ) {
        val u2pBase = File(directory, "baseline.json")
        val u2pCur = File(directory, "manifest.json")
        val u2pRep = File(directory, "report.txt")
        val unionOld = BASELINE.def(
            "shop.ItemAdded",
            schema(
                "payment" to mapOf(
                    "anyOf" to listOf(
                        schema("kind" to mapOf("const" to "bank"), "iban" to STRING) + (CLASS_KEYWORD to "shop.Bank"),
                    ),
                    CLASS_KEYWORD to "shop.Pay",
                ),
            ) + (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(
            unionOld,
            10,
            generatorRevision = 99,
            lostNames = LostNames(subtypes = mapOf("shop.Pay" to mapOf("card" to setOf("number")))),
        ).write(u2pBase)
        val plainNewClean = BASELINE.def(
            "shop.ItemAdded",
            schema("payment" to (schema("iban" to STRING) + (CLASS_KEYWORD to "shop.Bank"))) + (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(plainNewClean, u2pCur)
        ManifestTools.recordBaseline(u2pCur, u2pBase, true, u2pRep, owner)
        Baseline.read(u2pBase).lostNames.classes.assert().isEqualTo(mapOf("shop.Bank" to setOf("number")))
        ManifestTools.checkCompatibility(u2pBase, u2pCur, u2pRep, owner).assert().isZero()
    }

    private fun lineUnionManifest() = BASELINE
        .def(
            "shop.ItemAdded",
            schema(
                "remark" to STRING,
                "lines" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/shop.Line")),
            ) + (CLASS_KEYWORD to "shop.ItemAdded") + (JsonReading.ALIAS to mapOf("remark" to listOf("note"))),
        )
        .def(
            "shop.Line",
            schema(
                "payment" to mapOf(
                    "anyOf" to listOf(
                        schema("kind" to mapOf("const" to "bank"), "iban" to STRING) + (CLASS_KEYWORD to "shop.Bank"),
                        schema("kind" to mapOf("const" to "cash"), "cashier" to STRING) + (CLASS_KEYWORD to "shop.Cash"),
                    ),
                ),
            ) + (CLASS_KEYWORD to "shop.Line"),
        )
        .copyWith(service = ServiceInfo("shop-service", "10.1.0"))

    @Test
    fun `LN-5 legacy refusal marks JsonAlias fields and prints paste-ready subtype key`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")
        val manifest = lineUnionManifest()
        ManifestJson.write(manifest, current)
        Baseline.of(manifest, 10).write(baseline)
        baseline.writeText(
            baseline.readText().trimEnd().removeSuffix("}") +
                """,
  "eventTombstones" : {
    "shop.cart.ItemAdded" : {
      "revision" : 1,
      "fields" : {
        "note" : { "type" : "string" },
        "lines[].payment.anyOf[kind=\"card\"].number" : { "type" : "string" }
      }
    }
  }
}""",
        )
        val msg = assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.orEmpty()
        msg.assert().contains(
            "note (read by remark via @JsonAlias, nothing to do)",
            "Leave a name alone where one property already takes it over with @JsonAlias",
            "Paste under \"lostNames\": {\"subtypes\": {\"shop.Line#payment\": {\"card\": [\"number\"]}}}",
        )
    }

    @Test
    fun `LN-6 unmatched hand-written lostNames entries are refused on both check and update`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")
        val manifest = lineUnionManifest()
        ManifestJson.write(manifest, current)
        Baseline.of(
            manifest,
            10,
            lostNames = LostNames(
                subtypes = mapOf("shop.ItemAdded#lines[].payment" to mapOf("card" to setOf("number"))),
            ),
        ).write(baseline)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains(
            "lostNames.subtypes[shop.ItemAdded#lines[].payment]",
            "<nearest enclosing class>#<path>",
        )
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner)
        }.message.assert().contains("lostNames.subtypes[shop.ItemAdded#lines[].payment]")

        Baseline.of(
            manifest,
            10,
            lostNames = LostNames(subtypes = mapOf("shop.Line#payment" to mapOf("card" to setOf("number")))),
        ).write(baseline)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    fun `LN-7 generated property-level union with one-value enums identifies type id and guards removed subtype`(
        @TempDir directory: File,
    ) {
        fun eventManifest(holder: Class<*>, version: String) = Member.EVENT.manifest(holder, version).let { base ->
            @Suppress("UNCHECKED_CAST")
            val body = base.defs.getValue("shop.ItemAdded") as Map<String, Any?>
            base.def("shop.ItemAdded", body + (CLASS_KEYWORD to holder.name))
        }
        val build = Build(File(directory, "prop-one-value-enum"))
        build.write(eventManifest(Ln7EnumUnionThreeHolder::class.java, "10.1.0"))
        build.record()
        build.write(eventManifest(Ln7EnumUnionTwoHolder::class.java, "11.0.0"))
        build.record(discardHistory = true)
        build.lostNames().subtypes.assert().isEqualTo(
            mapOf(
                "${Ln7EnumUnionTwoHolder::class.java.name}#payment" to mapOf("card" to setOf("number", "scheme")),
            ),
        )
        build.check().assert().isZero()
        build.write(eventManifest(Ln7EnumUnionRestoredHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { build.record(discardHistory = true) }.message.assert()
            .contains("${Member.EVENT.path}.schema.payment.anyOf[0].number", "which no version and no flag allows")
    }

    @Test
    fun `LN-10 folding a once-scheduled command into an existing command by JsonAlias preserves storedCommands marker`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")

        val addSchema = schema("productId" to STRING, "note" to STRING) + (CLASS_KEYWORD to "shop.AddItem")
        val addDroppedSchema = schema("productId" to STRING) + (CLASS_KEYWORD to "shop.AddItem")
        val v1 = BASELINE
            .cart { agg ->
                agg.copyWith(
                    commands = listOf(
                        CommandManifest(name = "AddItem", schema = "#/\$defs/shop.AddItem"),
                        CommandManifest(name = "OldAdd", schema = "#/\$defs/shop.OldAdd"),
                    ),
                    schedules = listOf("shop.cart.OldAdd"),
                )
            }
            .def("shop.AddItem", addSchema)
            .def("shop.OldAdd", addSchema)
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        ManifestJson.write(v1, current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)

        // v2: OldAdd is removed and folded into existing AddItem via @Alias("OldAdd"), no longer scheduled.
        val v2 = BASELINE
            .cart { agg ->
                agg.copyWith(
                    commands = listOf(
                        CommandManifest(
                            name = "AddItem",
                            aliases = listOf("OldAdd"),
                            schema = "#/\$defs/shop.AddItem",
                        ),
                    ),
                    schedules = emptyList(),
                )
            }
            .def("shop.AddItem", addSchema)
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(v2, current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner)
        Baseline.read(baseline).storedCommands.assert().isEqualTo(setOf("shop.cart.AddItem"))

        // v3: AddItem dropping `note` without @JsonIgnoreProperties is now REFUSED (pinned)!
        val v3 = v2.def("shop.AddItem", addDroppedSchema).copyWith(service = ServiceInfo("shop-service", "12.0.0"))
        ManifestJson.write(v3, current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        }.message.assert().contains("commands[AddItem].schema.note", "which no version and no flag allows")
    }
}

private interface Ln3Pay
private data class Ln3Card(val holder: String, val number: String) : Ln3Pay
private data class Ln3CardInt(val holder: String, val number: Int? = null) : Ln3Pay
private data class Ln3Bank(val iban: String) : Ln3Pay

private data class Ln3PropTwoHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(Ln3Card::class, name = "card"),
        JsonSubTypes.Type(Ln3Bank::class, name = "bank"),
    )
    val payment: Ln3Pay,
)

private data class Ln3PropSingleBankHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(JsonSubTypes.Type(Ln3Bank::class, name = "bank"))
    val payment: Ln3Pay,
)

private data class Ln3PropTwoRestoredHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(Ln3CardInt::class, name = "card"),
        JsonSubTypes.Type(Ln3Bank::class, name = "bank"),
    )
    val payment: Ln3Pay,
)

@JsonIgnoreProperties
private data class Ln3PropPlainBankHolder(val payment: Ln3Bank)

private enum class Ln7VisaOnly { VISA }
private enum class Ln7SepaOnly { SEPA }
private enum class Ln7CashOnly { CASH }
private interface Ln7Pay
private data class Ln7Card(val scheme: Ln7VisaOnly, val number: String) : Ln7Pay
private data class Ln7CardInt(val scheme: Ln7VisaOnly, val number: Int? = null) : Ln7Pay
private data class Ln7Bank(val scheme: Ln7SepaOnly, val iban: String) : Ln7Pay
private data class Ln7Cash(val scheme: Ln7CashOnly, val cashier: String) : Ln7Pay

private data class Ln7EnumUnionThreeHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(Ln7Card::class, name = "card"),
        JsonSubTypes.Type(Ln7Bank::class, name = "bank"),
        JsonSubTypes.Type(Ln7Cash::class, name = "cash"),
    )
    val payment: Ln7Pay,
)

private data class Ln7EnumUnionTwoHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(Ln7Bank::class, name = "bank"),
        JsonSubTypes.Type(Ln7Cash::class, name = "cash"),
    )
    val payment: Ln7Pay,
)

private data class Ln7EnumUnionRestoredHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(Ln7CardInt::class, name = "card"),
        JsonSubTypes.Type(Ln7Bank::class, name = "bank"),
        JsonSubTypes.Type(Ln7Cash::class, name = "cash"),
    )
    val payment: Ln7Pay,
)
