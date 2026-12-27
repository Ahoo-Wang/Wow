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
