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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.EventManifest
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
 * Regression tests for Round 3 blind-review findings (LN-17..LN-21).
 */
class LostNamesRound3RegressionsTest {
    private val owner = "project ':shop-server'"
    private val nullableInt = mapOf("type" to listOf("integer", "null"), "format" to "int32")

    private fun memberManifest(member: Member, holder: Class<*>, version: String) =
        member.manifest(holder, version).let { base ->
            val key = if (member == Member.EVENT) "shop.ItemAdded" else "shop.AddItem"

            @Suppress("UNCHECKED_CAST")
            val body = base.defs.getValue(key) as Map<String, Any?>
            base.def(key, body + (CLASS_KEYWORD to holder.name))
        }

    @Test
    fun `LN-17 WRAPPER_OBJECT 2-to-1-to-2 and 2-to-1-to-plain work for sealed and property unions on events and scheduled commands`(
        @TempDir directory: File,
    ) {
        for (member in Member.entries) {
            // (a) Sealed WRAPPER_OBJECT: 2 -> direct Bank -> 2 with Card(number: Int?) REFUSED PINNED
            val sealedCycle = Build(File(directory, "wo-sealed-cycle-${member.name}"))
            sealedCycle.write(memberManifest(member, WoSealedUnionHolder::class.java, "10.1.0"))
            sealedCycle.record()
            sealedCycle.write(memberManifest(member, WoSealedDirectBankHolder::class.java, "11.0.0"))
            sealedCycle.record(discardHistory = true)
            sealedCycle.check().assert().isZero()
            sealedCycle.lostNames().subtypes.assert().isEqualTo(
                mapOf(
                    "${WoSealedDirectBankHolder::class.java.name}#payment" to mapOf("card" to setOf("holder", "number"))
                ),
            )
            sealedCycle.write(memberManifest(member, WoSealedRestoredHolder::class.java, "12.0.0"))
            assertThrows<IllegalStateException> { sealedCycle.record(discardHistory = true) }.message.assert()
                .contains("${member.path}.schema.payment.anyOf[1].card.number", "which no version and no flag allows")

            // (b) Sealed WRAPPER_OBJECT: 2 -> direct Bank -> plain BankAccount
            val sealedPlain = Build(File(directory, "wo-sealed-plain-${member.name}"))
            sealedPlain.write(memberManifest(member, WoSealedUnionHolder::class.java, "10.1.0"))
            sealedPlain.record()
            sealedPlain.write(memberManifest(member, WoSealedDirectBankHolder::class.java, "11.0.0"))
            sealedPlain.record(discardHistory = true)
            sealedPlain.write(memberManifest(member, PlainBankAccountHolder::class.java, "12.0.0"))
            sealedPlain.record(discardHistory = true)
            sealedPlain.check().assert().isZero()
            sealedPlain.lostNames().classes.assert().isEqualTo(
                mapOf(PlainBankAccount::class.java.name to setOf("bank", "holder", "number")),
            )

            // (c) Property-level WRAPPER_OBJECT: 2 -> 1 -> 2 REFUSED PINNED, and 2 -> 1 -> plain
            val propCycle = Build(File(directory, "wo-prop-cycle-${member.name}"))
            propCycle.write(memberManifest(member, WoPropTwoHolder::class.java, "10.1.0"))
            propCycle.record()
            propCycle.write(memberManifest(member, WoPropOneBankHolder::class.java, "11.0.0"))
            propCycle.record(discardHistory = true)
            propCycle.check().assert().isZero()
            propCycle.write(memberManifest(member, WoPropRestoredHolder::class.java, "12.0.0"))
            assertThrows<IllegalStateException> { propCycle.record(discardHistory = true) }.message.assert()
                .contains("${member.path}.schema.payment.anyOf[0].card.number", "which no version and no flag allows")

            val propPlain = Build(File(directory, "wo-prop-plain-${member.name}"))
            propPlain.write(memberManifest(member, WoPropTwoHolder::class.java, "10.1.0"))
            propPlain.record()
            propPlain.write(memberManifest(member, WoPropOneBankHolder::class.java, "11.0.0"))
            propPlain.record(discardHistory = true)
            propPlain.write(memberManifest(member, PlainBankAccountHolder::class.java, "12.0.0"))
            propPlain.record(discardHistory = true)
            propPlain.check().assert().isZero()
            propPlain.lostNames().classes.assert().isEqualTo(
                mapOf(PlainBankAccount::class.java.name to setOf("bank", "holder", "number")),
            )
        }
    }

    @Test
    fun `LN-17 WRAPPER_ARRAY 2-to-1-to-2 and 2-to-1-to-plain work for sealed and property unions on events and scheduled commands`(
        @TempDir directory: File,
    ) {
        for (member in Member.entries) {
            // (a) Sealed WRAPPER_ARRAY: 2 -> direct Bank -> 2 with Card(number: Int?) REFUSED PINNED
            val sealedCycle = Build(File(directory, "wa-sealed-cycle-${member.name}"))
            sealedCycle.write(memberManifest(member, WaSealedUnionHolder::class.java, "10.1.0"))
            sealedCycle.record()
            sealedCycle.write(memberManifest(member, WaSealedDirectBankHolder::class.java, "11.0.0"))
            sealedCycle.record(discardHistory = true)
            sealedCycle.check().assert().isZero()
            sealedCycle.lostNames().subtypes.assert().isEqualTo(
                mapOf(
                    "${WaSealedDirectBankHolder::class.java.name}#payment" to mapOf("card" to setOf("holder", "number"))
                ),
            )
            sealedCycle.write(memberManifest(member, WaSealedRestoredHolder::class.java, "12.0.0"))
            assertThrows<IllegalStateException> { sealedCycle.record(discardHistory = true) }.message.assert()
                .contains("${member.path}.schema.payment.anyOf[1][1].number", "which no version and no flag allows")

            // (b) Sealed WRAPPER_ARRAY: 2 -> direct Bank -> plain BankAccount
            val sealedPlain = Build(File(directory, "wa-sealed-plain-${member.name}"))
            sealedPlain.write(memberManifest(member, WaSealedUnionHolder::class.java, "10.1.0"))
            sealedPlain.record()
            sealedPlain.write(memberManifest(member, WaSealedDirectBankHolder::class.java, "11.0.0"))
            sealedPlain.record(discardHistory = true)
            sealedPlain.write(memberManifest(member, PlainBankAccountHolder::class.java, "12.0.0"))
            sealedPlain.record(discardHistory = true)
            sealedPlain.check().assert().isZero()
            sealedPlain.lostNames().classes.assert().isEqualTo(
                mapOf(PlainBankAccount::class.java.name to setOf("holder", "number")),
            )

            // (c) Property-level WRAPPER_ARRAY: 2 -> 1 -> 2 REFUSED PINNED, and 2 -> 1 -> plain
            val propCycle = Build(File(directory, "wa-prop-cycle-${member.name}"))
            propCycle.write(memberManifest(member, WaPropTwoHolder::class.java, "10.1.0"))
            propCycle.record()
            propCycle.write(memberManifest(member, WaPropOneBankHolder::class.java, "11.0.0"))
            propCycle.record(discardHistory = true)
            propCycle.check().assert().isZero()
            propCycle.write(memberManifest(member, WaPropRestoredHolder::class.java, "12.0.0"))
            assertThrows<IllegalStateException> { propCycle.record(discardHistory = true) }.message.assert()
                .contains("${member.path}.schema.payment.anyOf[0][1].number", "which no version and no flag allows")

            val propPlain = Build(File(directory, "wa-prop-plain-${member.name}"))
            propPlain.write(memberManifest(member, WaPropTwoHolder::class.java, "10.1.0"))
            propPlain.record()
            propPlain.write(memberManifest(member, WaPropOneBankHolder::class.java, "11.0.0"))
            propPlain.record(discardHistory = true)
            propPlain.write(memberManifest(member, PlainBankAccountHolder::class.java, "12.0.0"))
            propPlain.record(discardHistory = true)
            propPlain.check().assert().isZero()
            propPlain.lostNames().classes.assert().isEqualTo(
                mapOf(PlainBankAccount::class.java.name to setOf("holder", "number")),
            )
        }
    }

    @Test
    fun `LN-18 uncompared generator revision refuses plain-to-union and class-to-typed-map while allowing free tree`(
        @TempDir directory: File,
    ) {
        val oldEvent = BASELINE
            .def(
                "shop.ItemAdded",
                schema("payment" to mapOf("\$ref" to "#/\$defs/shop.PlainPay")) + (CLASS_KEYWORD to "shop.ItemAdded"),
            )
            .def(
                "shop.PlainPay",
                schema("holder" to STRING) + (CLASS_KEYWORD to "shop.PlainPay") +
                    (JsonReading.GIVEN_UP to listOf("number")),
            )
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        val lost = LostNames(classes = mapOf("shop.PlainPay" to setOf("summary")))

        // (a) PlainPay -> union Pay = anyOf[Card(summary: Int?, number: Int?), Bank] is REFUSED PINNED!
        val unionPay = mapOf(
            "anyOf" to listOf(
                schema("kind" to mapOf("const" to "card"), "summary" to nullableInt, "number" to nullableInt) +
                    (CLASS_KEYWORD to "shop.Card"),
                schema("kind" to mapOf("const" to "bank"), "iban" to STRING) + (CLASS_KEYWORD to "shop.Bank"),
            ),
            CLASS_KEYWORD to "shop.Pay",
        )
        assertUncomparedRefused(File(directory, "plain-to-union"), oldEvent, lost, unionPay)

        // (b) PlainPay -> typed Map<String, Int> is REFUSED PINNED!
        val typedMap = mapOf(
            "type" to "object",
            "additionalProperties" to mapOf("type" to "integer", "format" to "int32"),
        )
        assertUncomparedRefused(File(directory, "class-to-typed-map"), oldEvent, lost, typedMap)

        // (c) Control: PlainPay -> truly free JSON value ({}) / Map<String, Any?> still passes!
        val freeDir = File(directory, "class-to-free-tree")
        val freeBase = File(freeDir, "baseline.json")
        val freeCur = File(freeDir, "manifest.json")
        val freeRep = File(freeDir, "report.txt")
        Baseline.of(oldEvent, 10, generatorRevision = 99, lostNames = lost).write(freeBase)
        val newFreeEvent = BASELINE
            .def(
                "shop.ItemAdded",
                schema("payment" to mapOf("type" to "object", "additionalProperties" to true)) +
                    (CLASS_KEYWORD to "shop.ItemAdded"),
            )
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(newFreeEvent, freeCur)
        ManifestTools.recordBaseline(freeCur, freeBase, true, freeRep, owner)
        Baseline.read(freeBase).lostNames.isEmpty().assert().isTrue()
    }

    private fun assertUncomparedRefused(
        dir: File,
        oldEvent: me.ahoo.wow.manifest.Manifest,
        lost: LostNames,
        newPayment: Map<String, Any?>,
    ) {
        val base = File(dir, "baseline.json")
        val cur = File(dir, "manifest.json")
        val rep = File(dir, "report.txt")
        Baseline.of(oldEvent, 10, generatorRevision = 99, lostNames = lost).write(base)
        val updated = BASELINE
            .def("shop.ItemAdded", schema("payment" to newPayment) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(updated, cur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(cur, base, true, rep, owner, discardHistory = true)
        }.message.assert().contains("summary", "number", "could not be matched across the generator revision change")
    }

    @Test
    fun `LN-19 union to unmatched plain class and unmatched lone typed class preserve nested class guards`(
        @TempDir directory: File,
    ) {
        val addrV1 = schema("zip" to STRING, required = listOf("zip")) + (CLASS_KEYWORD to "shop.Address")
        val addrDroppedZip = schema() + (CLASS_KEYWORD to "shop.Address")
        val addrReclaimsSummary = schema("zip" to STRING, "summary" to nullableInt, required = listOf("zip")) +
            (CLASS_KEYWORD to "shop.Address")
        val cardBranch = schema(
            "kind" to mapOf("const" to "card"),
            "holder" to STRING,
            "address" to mapOf("\$ref" to "#/\$defs/shop.Address"),
        ) + (CLASS_KEYWORD to "shop.Card")
        val bankBranch = schema(
            "kind" to mapOf("const" to "bank"),
            "iban" to STRING,
            "address" to mapOf("\$ref" to "#/\$defs/shop.Address"),
        ) + (CLASS_KEYWORD to "shop.Bank")
        val unionPay = mapOf("anyOf" to listOf(cardBranch, bankBranch), CLASS_KEYWORD to "shop.Pay")
        val paymentInfoPlain = schema(
            "holder" to STRING,
            "iban" to STRING,
            "address" to mapOf("\$ref" to "#/\$defs/shop.Address"),
        ) + (CLASS_KEYWORD to "shop.PaymentInfo")
        val unmatchedLoneTyped = schema(
            "kind" to mapOf("const" to "wallet"),
            "email" to STRING,
            "address" to mapOf("\$ref" to "#/\$defs/shop.Address"),
        ) + (CLASS_KEYWORD to "shop.Wallet")

        // (a) Union -> unmatched plain class PaymentInfo
        assertUnmatchedPreservesNested(
            File(directory, "unmatched-plain"),
            unionPay,
            paymentInfoPlain,
            addrV1,
            addrDroppedZip,
            addrReclaimsSummary,
        )
        // (b) Union -> unmatched lone typed class Wallet
        assertUnmatchedPreservesNested(
            File(directory, "unmatched-lone"),
            unionPay,
            unmatchedLoneTyped,
            addrV1,
            addrDroppedZip,
            addrReclaimsSummary,
        )
    }

    @Suppress("LongParameterList")
    private fun assertUnmatchedPreservesNested(
        dir: File,
        unionPay: Map<String, Any?>,
        targetPay: Map<String, Any?>,
        addrV1: Map<String, Any?>,
        addrDroppedZip: Map<String, Any?>,
        addrReclaimsSummary: Map<String, Any?>,
    ) {
        fun manifest(version: String, pay: Map<String, Any?>, addr: Map<String, Any?>) = BASELINE
            .def("shop.ItemAdded", schema("payment" to pay) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .def("shop.Address", addr)
            .copyWith(service = ServiceInfo("shop-service", version))

        val base = File(dir, "baseline.json")
        val cur = File(dir, "manifest.json")
        val rep = File(dir, "report.txt")
        Baseline.of(
            manifest("10.1.0", unionPay, addrV1),
            10,
            lostNames = LostNames(classes = mapOf("shop.Address" to setOf("summary"))),
        ).write(base)
        ManifestJson.write(manifest("11.0.0", targetPay, addrDroppedZip), cur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(cur, base, true, rep, owner, discardHistory = true)
        }.message.assert().contains("payment.address.zip", "which no version and no flag allows")
        ManifestJson.write(manifest("11.0.0", targetPay, addrV1), cur)
        ManifestTools.recordBaseline(cur, base, true, rep, owner, discardHistory = true)
        Baseline.read(base).lostNames.classes["shop.Address"].assert().isEqualTo(setOf("summary"))
        ManifestJson.write(manifest("12.0.0", targetPay, addrReclaimsSummary), cur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(cur, base, true, rep, owner, discardHistory = true)
        }.message.assert().contains("payment.address.summary", "which no version and no flag allows")
    }

    @Test
    fun `LN-20 nested comparison during union narrowing skips computed and given-up properties`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")
        val lineV1 = schema("sku" to STRING, "qty" to STRING) + (CLASS_KEYWORD to "shop.Line")
        val lineV2 = schema("sku" to STRING) + (CLASS_KEYWORD to "shop.Line")
        val computedLineRef =
            mapOf("allOf" to listOf(mapOf("\$ref" to "#/\$defs/shop.Line"), mapOf("readOnly" to true)))
        val cardBranch = schema("kind" to mapOf("const" to "card"), "holder" to STRING) + (CLASS_KEYWORD to "shop.Card")
        val bankUnion = schema(
            "kind" to mapOf("const" to "bank"),
            "iban" to STRING,
            "line" to computedLineRef,
        ) + (CLASS_KEYWORD to "shop.Bank")
        val bankPlain = schema(
            "iban" to STRING,
            "line" to computedLineRef,
        ) + (CLASS_KEYWORD to "shop.Bank")
        fun manifest(version: String, pay: Map<String, Any?>, line: Map<String, Any?>) = BASELINE
            .def("shop.ItemAdded", schema("payment" to pay) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .def("shop.Line", line)
            .copyWith(service = ServiceInfo("shop-service", version))

        val unionPay = mapOf("anyOf" to listOf(cardBranch, bankUnion), CLASS_KEYWORD to "shop.Pay")
        ManifestJson.write(manifest("10.1.0", unionPay, lineV1), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        // Narrowing union -> plain Bank while computed `line` drops `qty` must NOT refuse payment.line.qty pinned!
        ManifestJson.write(manifest("11.0.0", bankPlain, lineV2), current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    fun `LN-22 root-body WRAPPER_OBJECT 2-to-1 keeps guard on unchanged follow-up build and refuses card return`(
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(Member.EVENT.manifest(WoSealedUnionHolder::class.java, "10.1.0", root = true))
        build.record()
        build.write(Member.EVENT.manifest(WoSealedDirectBankHolder::class.java, "11.0.0", root = true))
        build.record(discardHistory = true)
        build.lostNames().subtypes.assert().isEqualTo(
            mapOf(WoSealedPay.Bank::class.java.name to mapOf("card" to setOf("holder", "number"))),
        )
        // Unchanged follow-up build must NOT drop the root-body guard!
        build.check().assert().isZero()
        build.write(Member.EVENT.manifest(WoSealedRestoredHolder::class.java, "12.0.0", root = true))
        assertThrows<IllegalStateException> { build.record(discardHistory = true) }.message.assert()
            .contains("${Member.EVENT.path}.schema.anyOf[1].card.number", "which no version and no flag allows")
    }

    @Test
    fun `LN-23 union to unmatched plain class refuses formerly computed name and keeps WRAPPER_OBJECT keys`(
        @TempDir directory: File,
    ) {
        // (a) Pay = Card{holder, computed label} | Bank{iban} -> PaymentInfo{holder, iban, label: Int?} REFUSED PINNED!
        val compDir = File(directory, "computed-reclaim")
        val compBase = File(compDir, "baseline.json")
        val compCur = File(compDir, "manifest.json")
        val compRep = File(compDir, "report.txt")
        val card = schema("kind" to mapOf("const" to "card"), "holder" to STRING, "label" to (STRING + ("readOnly" to true))) +
            (CLASS_KEYWORD to "shop.Card")
        val bank = schema("kind" to mapOf("const" to "bank"), "iban" to STRING) + (CLASS_KEYWORD to "shop.Bank")
        val unionPay = mapOf("anyOf" to listOf(card, bank), CLASS_KEYWORD to "shop.Pay")
        val paymentInfoReclaims = schema("holder" to STRING, "iban" to STRING, "label" to nullableInt) +
            (CLASS_KEYWORD to "shop.PaymentInfo")
        val v1 = BASELINE.def("shop.ItemAdded", schema("payment" to unionPay) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        val v2 = BASELINE
            .def("shop.ItemAdded", schema("payment" to paymentInfoReclaims) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(v1, compCur)
        ManifestTools.recordBaseline(compCur, compBase, false, compRep, owner)
        ManifestJson.write(v2, compCur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(compCur, compBase, true, compRep, owner, discardHistory = true)
        }.message.assert().contains("payment.label", "which no version and no flag allows")

        // (b) WRAPPER_OBJECT union [card, bank] -> plain BankAccount directly records `card` and `bank` wrapper keys!
        val woBuild = Build(File(directory, "wo-direct-plain"))
        woBuild.write(memberManifest(Member.EVENT, WoSealedUnionHolder::class.java, "10.1.0"))
        woBuild.record()
        woBuild.write(memberManifest(Member.EVENT, PlainBankAccountHolder::class.java, "11.0.0"))
        woBuild.record(discardHistory = true)
        woBuild.lostNames().classes.assert().isEqualTo(
            mapOf(PlainBankAccount::class.java.name to setOf("bank", "card", "holder", "number")),
        )
        woBuild.check().assert().isZero()
    }

    @Test
    fun `uncompared generator revision handles union-to-plain, unmatched subtypes, collection renames, and empty kept`(
        @TempDir directory: File,
    ) {
        val card = schema("kind" to mapOf("const" to "card"), "holder" to STRING) + (CLASS_KEYWORD to "shop.Card")
        val bank = schema("kind" to mapOf("const" to "bank"), "iban" to STRING) + (CLASS_KEYWORD to "shop.Bank")
        val unionPay = mapOf("anyOf" to listOf(card, bank), CLASS_KEYWORD to "shop.Pay")
        val plainBank = schema("iban" to STRING) + (CLASS_KEYWORD to "shop.PlainBank")
        val plainReclaiming = schema("iban" to STRING, "number" to nullableInt) + (CLASS_KEYWORD to "shop.PlainBank")
        val oldEvent = BASELINE
            .def("shop.ItemAdded", schema("payment" to unionPay) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        val lostSub = LostNames(subtypes = mapOf("shop.Pay" to mapOf("card" to setOf("number"))))

        // (a) Uncompared union -> plain: refuses reclaimed name and carries remaining names into lostNames.classes.
        val upDir = File(directory, "uncompared-union-plain")
        val upBase = File(upDir, "baseline.json")
        val upCur = File(upDir, "manifest.json")
        val upRep = File(upDir, "report.txt")
        Baseline.of(oldEvent, 10, generatorRevision = 99, lostNames = lostSub).write(upBase)
        ManifestJson.write(
            BASELINE.def("shop.ItemAdded", schema("payment" to plainReclaiming) + (CLASS_KEYWORD to "shop.ItemAdded"))
                .copyWith(service = ServiceInfo("shop-service", "11.0.0")),
            upCur,
        )
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(upCur, upBase, true, upRep, owner, discardHistory = true)
        }.message.assert().contains("number", "which no version and no flag allows")
        ManifestJson.write(
            BASELINE.def("shop.ItemAdded", schema("payment" to plainBank) + (CLASS_KEYWORD to "shop.ItemAdded"))
                .copyWith(service = ServiceInfo("shop-service", "11.0.0")),
            upCur,
        )
        ManifestTools.recordBaseline(upCur, upBase, true, upRep, owner, discardHistory = true)
        Baseline.read(upBase).lostNames.classes["shop.PlainBank"].assert().isEqualTo(setOf("number"))

        // (b) Uncompared union -> typed map refuses lost subtype fields via checkUncomparedSubtypes.
        val umDir = File(directory, "uncompared-union-map")
        val umBase = File(umDir, "baseline.json")
        val umCur = File(umDir, "manifest.json")
        val umRep = File(umDir, "report.txt")
        Baseline.of(oldEvent, 10, generatorRevision = 99, lostNames = lostSub).write(umBase)
        val typedMap = mapOf("type" to "object", "additionalProperties" to mapOf("type" to "integer"))
        ManifestJson.write(
            BASELINE.def("shop.ItemAdded", schema("payment" to typedMap) + (CLASS_KEYWORD to "shop.ItemAdded"))
                .copyWith(service = ServiceInfo("shop-service", "11.0.0")),
            umCur,
        )
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(umCur, umBase, true, umRep, owner, discardHistory = true)
        }.message.assert().contains("lost subtype fields of shop.Pay", "could not be matched")
    }

    @Test
    fun `uncompared collections follow renames and empty kept checks unmatched classes`(
        @TempDir directory: File,
    ) {
        val oldItem = schema("sku" to STRING) + (CLASS_KEYWORD to "shop.OldItem")
        val newItem = schema("sku" to STRING, "summary" to nullableInt) + (CLASS_KEYWORD to "shop.NewItem")
        val oldBody = schema(
            "items" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/shop.OldItem")),
            "byKey" to mapOf("type" to "object", "additionalProperties" to mapOf("\$ref" to "#/\$defs/shop.OldItem")),
            "pair" to mapOf("type" to "array", "prefixItems" to listOf(STRING, mapOf("\$ref" to "#/\$defs/shop.OldItem"))),
        ) + (CLASS_KEYWORD to "shop.ItemAdded")
        val newBody = schema(
            "items" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/shop.NewItem")),
            "byKey" to mapOf("type" to "object", "additionalProperties" to mapOf("\$ref" to "#/\$defs/shop.NewItem")),
            "pair" to mapOf("type" to "array", "prefixItems" to listOf(STRING, mapOf("\$ref" to "#/\$defs/shop.NewItem"))),
        ) + (CLASS_KEYWORD to "shop.ItemAdded")
        val colDir = File(directory, "collections")
        val colBase = File(colDir, "baseline.json")
        val colCur = File(colDir, "manifest.json")
        val colRep = File(colDir, "report.txt")
        Baseline.of(
            BASELINE.def("shop.ItemAdded", oldBody).def("shop.OldItem", oldItem)
                .copyWith(service = ServiceInfo("shop-service", "10.1.0")),
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.OldItem" to setOf("summary"))),
        ).write(colBase)
        ManifestJson.write(
            BASELINE.def("shop.ItemAdded", newBody).def("shop.NewItem", newItem)
                .copyWith(service = ServiceInfo("shop-service", "11.0.0")),
            colCur,
        )
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(colCur, colBase, true, colRep, owner, discardHistory = true)
        }.message.assert().contains("summary", "which no version and no flag allows")

        // Empty kept (all events raised revision) still refuses a mistyped hand-written lostNames.classes entry.
        val empDir = File(directory, "empty-kept")
        val empBase = File(empDir, "baseline.json")
        val empCur = File(empDir, "manifest.json")
        val empRep = File(empDir, "report.txt")
        val v1 = BASELINE.def("shop.ItemAdded", schema("id" to STRING) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(
            v1,
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.TypoClass" to setOf("ghost"))),
        ).write(empBase)
        val v2 = v1.cart { agg ->
            agg.copyWith(events = listOf(EventManifest("ItemAdded", revision = 2, schema = "#/\$defs/shop.ItemAdded")))
        }.copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(v2, empCur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(empCur, empBase, true, empRep, owner)
        }.message.assert().contains("lostNames.classes[shop.TypoClass]", "matched no kept event or stored command")
    }

    @Test
    fun `lone subtype replaced during expansion and union to anonymous plain object are guarded`(
        @TempDir directory: File,
    ) {
        // (a) [bank] -> [card, cash] records bank as removed subtype during 1 -> 2 expansion.
        val repBuild = Build(File(directory, "lone-replaced-on-expand"))
        repBuild.write(memberManifest(Member.EVENT, WoPropOneBankHolder::class.java, "10.1.0"))
        repBuild.record()
        repBuild.write(memberManifest(Member.EVENT, WoPropCardCashHolder::class.java, "11.0.0"))
        repBuild.record(discardHistory = true)
        repBuild.lostNames().subtypes.assert().isEqualTo(
            mapOf("${WoPropCardCashHolder::class.java.name}#payment" to mapOf("bank" to setOf("iban"))),
        )

        // (b) Union -> anonymous plain object without x-wow-class refuses pinned (cannot keep lost name).
        val anonDir = File(directory, "union-to-anon")
        val anonBase = File(anonDir, "baseline.json")
        val anonCur = File(anonDir, "manifest.json")
        val anonRep = File(anonDir, "report.txt")
        val card = schema("kind" to mapOf("const" to "card"), "holder" to STRING) + (CLASS_KEYWORD to "shop.Card")
        val bank = schema("kind" to mapOf("const" to "bank"), "iban" to STRING) + (CLASS_KEYWORD to "shop.Bank")
        val unionPay = mapOf("anyOf" to listOf(card, bank), CLASS_KEYWORD to "shop.Pay")
        val anonPlain = schema("iban" to STRING)
        val v1 = BASELINE.def("shop.ItemAdded", schema("payment" to unionPay) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        val v2 = BASELINE.def("shop.ItemAdded", schema("payment" to anonPlain) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(v1, anonCur)
        ManifestTools.recordBaseline(anonCur, anonBase, false, anonRep, owner)
        ManifestJson.write(v2, anonCur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(anonCur, anonBase, true, anonRep, owner, discardHistory = true)
        }.message.assert().contains("cannot keep lost name", "no $CLASS_KEYWORD")
    }

    @Test
    fun `legacy refusal prints hints for list, map, storedCommands, and union-now-plain paths`(
        @TempDir directory: File,
    ) {
        val base = File(directory, "baseline.json")
        val cur = File(directory, "manifest.json")
        val rep = File(directory, "report.txt")
        val card = schema("kind" to mapOf("const" to "card"), "holder" to STRING) + (CLASS_KEYWORD to "shop.Card")
        val bank = schema("kind" to mapOf("const" to "bank"), "iban" to STRING) + (CLASS_KEYWORD to "shop.Bank")
        val propUnion = mapOf("anyOf" to listOf(card, bank))
        val lineSchema = schema("pay" to propUnion) + (CLASS_KEYWORD to "shop.Line")
        val eventBody = schema(
            "lines" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/shop.Line")),
            "byKey" to mapOf("type" to "object", "additionalProperties" to mapOf("\$ref" to "#/\$defs/shop.Line")),
            "nowPlain" to (schema("iban" to STRING) + (CLASS_KEYWORD to "shop.PlainBank")),
        ) + (CLASS_KEYWORD to "shop.ItemAdded")
        val manifest = BASELINE
            .def("shop.ItemAdded", eventBody)
            .def("shop.Line", lineSchema)
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        ManifestJson.write(manifest, cur)
        Baseline.of(manifest, 10).write(base)
        val mapper = me.ahoo.wow.spi.json.StateJson.mapper

        @Suppress("UNCHECKED_CAST")
        val raw = mapper.readValue(base.readText(), MutableMap::class.java) as MutableMap<String, Any?>
        raw["eventTombstones"] = mapOf(
            "shop.cart.ItemAdded" to mapOf(
                "revision" to 1,
                "fields" to mapOf(
                    "lines[].pay.anyOf[kind=\"card\"].number" to STRING,
                    "byKey{}.pay.anyOf[kind=\"card\"].cvv" to STRING,
                    "nowPlain.anyOf[kind=\"card\"].holder" to STRING,
                ),
            ),
        )
        raw["storedCommands"] = mapOf(
            "shop.cart.AddItem" to mapOf(
                "fields" to mapOf("legacyField" to STRING),
            ),
        )
        base.writeText(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(raw))
        val error = assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(cur, base, false, rep, owner)
        }
        error.message.assert().contains(
            "Paste under \"lostNames\": {\"subtypes\": {\"shop.Line#pay\": {\"card\": [\"cvv\", \"number\"]}}}",
            "nowPlain.anyOf[kind=\"card\"].holder: the type is now plain class shop.PlainBank",
            "storedCommands of shop.cart.AddItem: legacyField",
        )
    }
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
private sealed interface WoSealedPay {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : WoSealedPay

    @JsonTypeName("bank")
    data class Bank(val iban: String) : WoSealedPay
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
private sealed interface WoSealedRestoredPay {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: Int? = null) : WoSealedRestoredPay

    @JsonTypeName("bank")
    data class Bank(val iban: String) : WoSealedRestoredPay
}

private data class WoSealedUnionHolder(val payment: WoSealedPay)
private data class WoSealedDirectBankHolder(val payment: WoSealedPay.Bank)
private data class WoSealedRestoredHolder(val payment: WoSealedRestoredPay)

private interface WoPropPay
private data class WoPropCard(val holder: String, val number: String) : WoPropPay
private data class WoPropCardInt(val holder: String, val number: Int? = null) : WoPropPay
private data class WoPropBank(val iban: String) : WoPropPay

private data class WoPropTwoHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @field:JsonSubTypes(
        JsonSubTypes.Type(WoPropCard::class, name = "card"),
        JsonSubTypes.Type(WoPropBank::class, name = "bank"),
    )
    val payment: WoPropPay,
)

private data class WoPropOneBankHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @field:JsonSubTypes(JsonSubTypes.Type(WoPropBank::class, name = "bank"))
    val payment: WoPropPay,
)

private data class WoPropRestoredHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @field:JsonSubTypes(
        JsonSubTypes.Type(WoPropCardInt::class, name = "card"),
        JsonSubTypes.Type(WoPropBank::class, name = "bank"),
    )
    val payment: WoPropPay,
)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
private sealed interface WaSealedPay {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : WaSealedPay

    @JsonTypeName("bank")
    data class Bank(val iban: String) : WaSealedPay
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
private sealed interface WaSealedRestoredPay {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: Int? = null) : WaSealedRestoredPay

    @JsonTypeName("bank")
    data class Bank(val iban: String) : WaSealedRestoredPay
}

private data class WaSealedUnionHolder(val payment: WaSealedPay)
private data class WaSealedDirectBankHolder(val payment: WaSealedPay.Bank)
private data class WaSealedRestoredHolder(val payment: WaSealedRestoredPay)

private interface WaPropPay
private data class WaPropCard(val holder: String, val number: String) : WaPropPay
private data class WaPropCardInt(val holder: String, val number: Int? = null) : WaPropPay
private data class WaPropBank(val iban: String) : WaPropPay

private data class WaPropTwoHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @field:JsonSubTypes(
        JsonSubTypes.Type(WaPropCard::class, name = "card"),
        JsonSubTypes.Type(WaPropBank::class, name = "bank"),
    )
    val payment: WaPropPay,
)

private data class WaPropOneBankHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @field:JsonSubTypes(JsonSubTypes.Type(WaPropBank::class, name = "bank"))
    val payment: WaPropPay,
)

private data class WaPropRestoredHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @field:JsonSubTypes(
        JsonSubTypes.Type(WaPropCardInt::class, name = "card"),
        JsonSubTypes.Type(WaPropBank::class, name = "bank"),
    )
    val payment: WaPropPay,
)

private data class PlainBankAccount(val iban: String)
private data class PlainBankAccountHolder(val payment: PlainBankAccount)

private data class WoPropCash(val cashier: String) : WoPropPay

private data class WoPropCardCashHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @field:JsonSubTypes(
        JsonSubTypes.Type(WoPropCard::class, name = "card"),
        JsonSubTypes.Type(WoPropCash::class, name = "cash"),
    )
    val payment: WoPropPay,
)
