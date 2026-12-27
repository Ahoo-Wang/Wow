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
 * Regression tests for Round 2 blind-review findings (LN-11..LN-16).
 */
class LostNamesRound2RegressionsTest {
    private val owner = "project ':shop-server'"
    private val nullableInt = mapOf("type" to listOf("integer", "null"), "format" to "int32")

    @Test
    fun `LN-11 giving up or computing or widening a guarded nested property passes without unmatched refusal`(
        @TempDir directory: File,
    ) {
        val cardWithSummary = schema(
            "holder" to STRING,
            "summary" to (STRING + ("readOnly" to true)),
            required = listOf("holder"),
        ) + (CLASS_KEYWORD to "shop.Card")
        val cardWithoutSummary = schema("holder" to STRING, required = listOf("holder")) + (CLASS_KEYWORD to "shop.Card")
        fun manifest(
            version: String,
            rootSchema: Map<String, Any?>,
            cardSchema: Map<String, Any?>? = cardWithoutSummary
        ) =
            BASELINE
                .def("shop.ItemAdded", rootSchema + (CLASS_KEYWORD to "shop.ItemAdded"))
                .let { if (cardSchema != null) it.def("shop.Card", cardSchema) else it }
                .copyWith(service = ServiceInfo("shop-service", version))

        val cardRef = mapOf("\$ref" to "#/\$defs/shop.Card")
        // (a) Give up `card` by name in @JsonIgnoreProperties after Card recorded lostNames.classes.
        runSanctionedDrop(
            File(directory, "given-up"),
            manifest("10.1.0", schema("card" to cardRef), cardWithSummary),
            manifest("11.0.0", schema("card" to cardRef), cardWithoutSummary),
            manifest("12.0.0", schema() + (JsonReading.GIVEN_UP to listOf("card")), cardSchema = null),
        )
        // (b) Make `card` computed (readOnly) with allowGetters = true.
        runSanctionedDrop(
            File(directory, "computed"),
            manifest("10.1.0", schema("card" to cardRef), cardWithSummary),
            manifest("11.0.0", schema("card" to cardRef), cardWithoutSummary),
            manifest(
                "12.0.0",
                schema("card" to (STRING + ("readOnly" to true))) + (JsonReading.GIVEN_UP to listOf("card")),
                cardSchema = null,
            ),
        )
        // (c) Widen `card` to a free JSON tree (empty schema, as JsonNode writes).
        runSanctionedDrop(
            File(directory, "widened-tree"),
            manifest("10.1.0", schema("card" to cardRef), cardWithSummary),
            manifest("11.0.0", schema("card" to cardRef), cardWithoutSummary),
            manifest("12.0.0", schema("card" to emptyMap<String, Any?>()), cardSchema = null),
        )
    }

    private fun runSanctionedDrop(
        dir: File,
        v1: me.ahoo.wow.manifest.Manifest,
        v2: me.ahoo.wow.manifest.Manifest,
        v3: me.ahoo.wow.manifest.Manifest,
    ) {
        val baseline = File(dir, "baseline.json")
        val current = File(dir, "manifest.json")
        val report = File(dir, "report.txt")
        ManifestJson.write(v1, current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        ManifestJson.write(v2, current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(mapOf("shop.Card" to setOf("summary")))
        ManifestJson.write(v3, current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    fun `LN-11 raising revision on two identical narrowed fields and uncompared given-up drop both pass`(
        @TempDir directory: File,
    ) {
        // (c) Two fields referencing the same narrowed Bank class: raising @Revision clears both Transfer#from & Transfer#to.
        val revDir = File(directory, "two-fields")
        val baseline = File(revDir, "baseline.json")
        val current = File(revDir, "manifest.json")
        val report = File(revDir, "report.txt")
        val bankDef = schema("kind" to mapOf("const" to "bank"), "iban" to STRING) + (CLASS_KEYWORD to "shop.Bank")
        val transferV1 = BASELINE
            .def(
                "shop.ItemAdded",
                schema("from" to mapOf("\$ref" to "#/\$defs/shop.Bank"), "to" to mapOf("\$ref" to "#/\$defs/shop.Bank")) +
                    (CLASS_KEYWORD to "shop.Transfer"),
            )
            .def("shop.Bank", bankDef)
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(
            transferV1,
            10,
            lostNames = LostNames(
                subtypes = mapOf(
                    "shop.Transfer#from" to mapOf("card" to setOf("number")),
                    "shop.Transfer#to" to mapOf("card" to setOf("number")),
                ),
            ),
        ).write(baseline)
        val transferV2 = transferV1
            .cart { agg ->
                agg.copyWith(
                    events = listOf(EventManifest("ItemAdded", revision = 2, schema = "#/\$defs/shop.ItemAdded"))
                )
            }
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(transferV2, current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
    }

    @Test
    fun `LN-11 uncompared generator revision allows giving up enclosing property by name`(
        @TempDir directory: File,
    ) {
        val uncBase = File(directory, "baseline.json")
        val uncCur = File(directory, "manifest.json")
        val uncRep = File(directory, "report.txt")
        val oldEvent = BASELINE
            .def(
                "shop.ItemAdded",
                schema("card" to mapOf("\$ref" to "#/\$defs/shop.Card")) + (CLASS_KEYWORD to "shop.ItemAdded")
            )
            .def(
                "shop.Card",
                schema("holder" to STRING) + (CLASS_KEYWORD to "shop.Card") + (JsonReading.GIVEN_UP to listOf("count")),
            )
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(
            oldEvent,
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.Card" to setOf("summary"))),
        ).write(uncBase)
        val newEvent = BASELINE
            .def(
                "shop.ItemAdded",
                schema() + (CLASS_KEYWORD to "shop.ItemAdded") + (JsonReading.GIVEN_UP to listOf("card"))
            )
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(newEvent, uncCur)
        ManifestTools.recordBaseline(uncCur, uncBase, true, uncRep, owner)
        Baseline.read(uncBase).lostNames.isEmpty().assert().isTrue()
    }

    @Test
    fun `LN-12 one-subtype guard survives becoming nullable and widening back to sealed base`(
        @TempDir directory: File,
    ) {
        fun eventManifest(holder: Class<*>, version: String) = Member.EVENT.manifest(holder, version).let { base ->
            @Suppress("UNCHECKED_CAST")
            val body = base.defs.getValue("shop.ItemAdded") as Map<String, Any?>
            base.def("shop.ItemAdded", body + (CLASS_KEYWORD to holder.name))
        }
        // (a) NarrowPayment (Card | Bank) -> Bank -> Bank? (nullable) -> Card(number: Int?) | Bank REFUSED PINNED!
        val nullableBuild = Build(File(directory, "nullable"))
        nullableBuild.write(eventManifest(Ln12UnionHolder::class.java, "10.1.0"))
        nullableBuild.record()
        nullableBuild.write(eventManifest(Ln12BankDirectHolder::class.java, "11.0.0"))
        nullableBuild.record(discardHistory = true)
        nullableBuild.write(eventManifest(Ln12BankNullableHolder::class.java, "12.0.0"))
        nullableBuild.record()
        nullableBuild.check().assert().isZero()
        nullableBuild.lostNames().subtypes.assert().isEqualTo(
            mapOf("${Ln12BankNullableHolder::class.java.name}#payment" to mapOf("card" to setOf("holder", "number"))),
        )
        nullableBuild.write(eventManifest(Ln12RestoredUnionHolder::class.java, "13.0.0"))
        assertThrows<IllegalStateException> { nullableBuild.record(discardHistory = true) }.message.assert()
            .contains("${Member.EVENT.path}.schema.payment.anyOf[1].number", "which no version and no flag allows")

        // (b) Bank -> sealed base with 1 subtype Bank -> sealed base with Card(number: Int?) | Bank REFUSED PINNED!
        val sealedBuild = Build(File(directory, "sealed-base"))
        sealedBuild.write(eventManifest(Ln12UnionHolder::class.java, "10.1.0"))
        sealedBuild.record()
        sealedBuild.write(eventManifest(Ln12BankDirectHolder::class.java, "11.0.0"))
        sealedBuild.record(discardHistory = true)
        sealedBuild.write(eventManifest(Ln12SingleSealedHolder::class.java, "12.0.0"))
        sealedBuild.record()
        sealedBuild.check().assert().isZero()
        sealedBuild.write(eventManifest(Ln12RestoredUnionHolder::class.java, "13.0.0"))
        assertThrows<IllegalStateException> { sealedBuild.record(discardHistory = true) }.message.assert()
            .contains("${Member.EVENT.path}.schema.payment.anyOf[1].number", "which no version and no flag allows")
    }

    @Test
    fun `LN-13 union-to-object and object-to-union transitions preserve nested class guards and refuse nested drops`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")
        val addrV1 = schema("zip" to STRING, required = listOf("zip")) + (CLASS_KEYWORD to "shop.Address")
        val addrDroppedZip = schema() + (CLASS_KEYWORD to "shop.Address")
        val addrReclaimsSummary = schema("zip" to STRING, "summary" to nullableInt, required = listOf("zip")) +
            (CLASS_KEYWORD to "shop.Address")
        val cardBranch = schema("kind" to mapOf("const" to "card"), "holder" to STRING) + (CLASS_KEYWORD to "shop.Card")
        val bankBranch = schema(
            "kind" to mapOf("const" to "bank"),
            "iban" to STRING,
            "address" to mapOf("\$ref" to "#/\$defs/shop.Address"),
        ) + (CLASS_KEYWORD to "shop.Bank")
        val bankPlain = schema(
            "iban" to STRING,
            "address" to mapOf("\$ref" to "#/\$defs/shop.Address"),
        ) + (CLASS_KEYWORD to "shop.Bank")
        fun manifest(version: String, pay: Map<String, Any?>, addr: Map<String, Any?> = addrV1) = BASELINE
            .def("shop.ItemAdded", schema("payment" to pay) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .def("shop.Address", addr)
            .copyWith(service = ServiceInfo("shop-service", version))

        val unionPay = mapOf("anyOf" to listOf(cardBranch, bankBranch), CLASS_KEYWORD to "shop.Pay")
        Baseline.of(
            manifest("10.1.0", unionPay),
            10,
            lostNames = LostNames(classes = mapOf("shop.Address" to setOf("summary"))),
        ).write(baseline)
        // (b) Dropping `zip` inside nested Address during union -> plain is REFUSED PINNED!
        ManifestJson.write(manifest("11.0.0", bankPlain, addrDroppedZip), current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        }.message.assert().contains("payment.address.zip", "which no version and no flag allows")
        // (a) Keeping Address unchanged during union -> plain preserves lostNames.classes[shop.Address]!
        ManifestJson.write(manifest("11.0.0", bankPlain, addrV1), current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        Baseline.read(baseline).lostNames.classes["shop.Address"].assert().isEqualTo(setOf("summary"))
        // Reclaiming `summary` on Address in v3 is REFUSED PINNED!
        ManifestJson.write(manifest("12.0.0", bankPlain, addrReclaimsSummary), current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        }.message.assert().contains("payment.address.summary", "which no version and no flag allows")
        // Plain -> union also preserves Address guard and refuses nested drop.
        ManifestJson.write(manifest("12.0.0", unionPay, addrDroppedZip), current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        }.message.assert().contains("payment.anyOf[1].address.zip", "which no version and no flag allows")
    }

    @Test
    fun `LN-14 removed subtype returning as the sole subtype is checked and does not poison later growth`(
        @TempDir directory: File,
    ) {
        fun eventManifest(holder: Class<*>, version: String) = Member.EVENT.manifest(holder, version).let { base ->
            @Suppress("UNCHECKED_CAST")
            val body = base.defs.getValue("shop.ItemAdded") as Map<String, Any?>
            base.def("shop.ItemAdded", body + (CLASS_KEYWORD to holder.name))
        }
        // v1: [card(holder, number: String), bank, cash] -> v2: [bank, cash] (records card: {holder, number}).
        val build = Build(File(directory, "n-to-1-return"))
        build.write(eventManifest(Ln14ThreeHolder::class.java, "10.1.0"))
        build.record()
        build.write(eventManifest(Ln14BankCashHolder::class.java, "11.0.0"))
        build.record(discardHistory = true)
        // v3a: returning card alone WITH number: Int? is REFUSED PINNED!
        build.write(eventManifest(Ln14SingleCardIntHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { build.record(discardHistory = true) }.message.assert()
            .contains("${Member.EVENT.path}.schema.payment.anyOf[0].number", "which no version and no flag allows")
        // v3b: returning card alone WITHOUT holder/number moves them to classes[Ln14CardClean] and leaves card out of subtypes!
        build.write(eventManifest(Ln14SingleCardCleanHolder::class.java, "12.0.0"))
        build.record(discardHistory = true)
        build.lostNames().classes[Ln14CardClean::class.java.name].assert().isEqualTo(setOf("holder", "number"))
        build.check().assert().isZero()
        // v4: growing back to [card(clean), wallet] records cleanly with discardHistory (no pinned refusal on card)!
        build.write(eventManifest(Ln14CleanCardWalletHolder::class.java, "13.0.0"))
        build.record(discardHistory = true)
        build.check().assert().isZero()
    }

    @Test
    fun `LN-15 3-to-1-to-plain keeps shared survivor field live without pinned refusal`(
        @TempDir directory: File,
    ) {
        fun eventManifest(holder: Class<*>, version: String) = Member.EVENT.manifest(holder, version).let { base ->
            @Suppress("UNCHECKED_CAST")
            val body = base.defs.getValue("shop.ItemAdded") as Map<String, Any?>
            base.def("shop.ItemAdded", body + (CLASS_KEYWORD to holder.name))
        }
        val build = Build(directory)
        build.write(eventManifest(Ln15ThreeHolder::class.java, "10.1.0"))
        build.record()
        build.write(eventManifest(Ln15SingleBankHolder::class.java, "11.0.0"))
        build.record(discardHistory = true)
        build.check().assert().isZero()
        build.write(eventManifest(Ln15PlainBankHolder::class.java, "12.0.0"))
        build.record(discardHistory = true)
        // `amount` was live on Bank throughout, so it is NOT refused; card's `holder`, cash's `cashier`, and `kind` are kept.
        build.lostNames().classes.assert().isEqualTo(
            mapOf(Ln15Bank::class.java.name to setOf("cashier", "holder", "kind")),
        )
        build.check().assert().isZero()

        // LN-21: same 3 -> 1 -> plain transition when the plain class is renamed (Ln15Bank -> Ln15BankAccount).
        val renamedBuild = Build(File(directory, "renamed-plain"))
        renamedBuild.write(eventManifest(Ln15ThreeHolder::class.java, "10.1.0"))
        renamedBuild.record()
        renamedBuild.write(eventManifest(Ln15SingleBankHolder::class.java, "11.0.0"))
        renamedBuild.record(discardHistory = true)
        renamedBuild.write(eventManifest(Ln15RenamedPlainBankHolder::class.java, "12.0.0"))
        renamedBuild.record(discardHistory = true)
        renamedBuild.lostNames().classes.assert().isEqualTo(
            mapOf(Ln15BankAccount::class.java.name to setOf("cashier", "holder", "kind")),
        )
        renamedBuild.check().assert().isZero()
    }

    @Test
    fun `LN-16 uncompared generator revision preserves guard when a class is renamed in one event and kept in another`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")
        val oldCard = schema("holder" to STRING) + (CLASS_KEYWORD to "shop.OldCard")
        val newCard = schema("holder" to STRING) + (CLASS_KEYWORD to "shop.NewCard")
        val oldCardReusing = schema("holder" to STRING, "summary" to nullableInt) + (CLASS_KEYWORD to "shop.OldCard")
        val v1 = BASELINE
            .cart { agg ->
                agg.copyWith(
                    events = listOf(
                        EventManifest("EventA", revision = 1, schema = "#/\$defs/shop.EventA"),
                        EventManifest("EventB", revision = 1, schema = "#/\$defs/shop.EventB"),
                    ),
                )
            }
            .def(
                "shop.EventA",
                schema("card" to mapOf("\$ref" to "#/\$defs/shop.OldCard")) + (CLASS_KEYWORD to "shop.EventA")
            )
            .def(
                "shop.EventB",
                schema("card" to mapOf("\$ref" to "#/\$defs/shop.OldCard")) + (CLASS_KEYWORD to "shop.EventB")
            )
            .def("shop.OldCard", oldCard)
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(
            v1,
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.OldCard" to setOf("summary"))),
        ).write(baseline)
        // EventA renames OldCard -> NewCard; EventB keeps OldCard which tries to reclaim `summary: Int?` -> REFUSED PINNED!
        val v2 = v1
            .def(
                "shop.EventA",
                schema("card" to mapOf("\$ref" to "#/\$defs/shop.NewCard")) + (CLASS_KEYWORD to "shop.EventA")
            )
            .def("shop.NewCard", newCard)
            .def("shop.OldCard", oldCardReusing)
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(v2, current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        }.message.assert().contains("summary", "which no version and no flag allows")
    }
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
private sealed interface Ln12Pay {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : Ln12Pay

    @JsonTypeName("bank")
    data class Bank(val iban: String) : Ln12Pay
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
private sealed interface Ln12SingleSealed {
    @JsonTypeName("bank")
    data class Bank(val iban: String) : Ln12SingleSealed
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
private sealed interface Ln12RestoredSealed {
    @JsonTypeName("bank")
    data class Bank(val iban: String) : Ln12RestoredSealed

    @JsonTypeName("card")
    data class Card(val holder: String, val number: Int? = null) : Ln12RestoredSealed
}

private data class Ln12UnionHolder(val payment: Ln12Pay)
private data class Ln12BankDirectHolder(val payment: Ln12Pay.Bank)
private data class Ln12BankNullableHolder(val payment: Ln12Pay.Bank?)
private data class Ln12SingleSealedHolder(val payment: Ln12SingleSealed)
private data class Ln12RestoredUnionHolder(val payment: Ln12RestoredSealed)

private interface Ln14Pay
private data class Ln14Card(val holder: String, val number: String) : Ln14Pay
private data class Ln14CardInt(val holder: String, val number: Int? = null) : Ln14Pay
private data class Ln14CardClean(val tag: String) : Ln14Pay
private data class Ln14Bank(val iban: String) : Ln14Pay
private data class Ln14Cash(val cashier: String) : Ln14Pay
private data class Ln14Wallet(val email: String) : Ln14Pay

private data class Ln14ThreeHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(Ln14Card::class, name = "card"),
        JsonSubTypes.Type(Ln14Bank::class, name = "bank"),
        JsonSubTypes.Type(Ln14Cash::class, name = "cash"),
    )
    val payment: Ln14Pay,
)

private data class Ln14BankCashHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(Ln14Bank::class, name = "bank"),
        JsonSubTypes.Type(Ln14Cash::class, name = "cash"),
    )
    val payment: Ln14Pay,
)

private data class Ln14SingleCardIntHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(JsonSubTypes.Type(Ln14CardInt::class, name = "card"))
    val payment: Ln14Pay,
)

private data class Ln14SingleCardCleanHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(JsonSubTypes.Type(Ln14CardClean::class, name = "card"))
    val payment: Ln14Pay,
)

private data class Ln14CleanCardWalletHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(Ln14CardClean::class, name = "card"),
        JsonSubTypes.Type(Ln14Wallet::class, name = "wallet"),
    )
    val payment: Ln14Pay,
)

private interface Ln15Pay
private data class Ln15Card(val holder: String) : Ln15Pay
private data class Ln15Bank(val iban: String, val amount: String) : Ln15Pay
private data class Ln15Cash(val amount: String, val cashier: String) : Ln15Pay

private data class Ln15ThreeHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(Ln15Card::class, name = "card"),
        JsonSubTypes.Type(Ln15Bank::class, name = "bank"),
        JsonSubTypes.Type(Ln15Cash::class, name = "cash"),
    )
    val payment: Ln15Pay,
)

private data class Ln15SingleBankHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(JsonSubTypes.Type(Ln15Bank::class, name = "bank"))
    val payment: Ln15Pay,
)

@JsonIgnoreProperties
private data class Ln15PlainBankHolder(val payment: Ln15Bank)

private data class Ln15BankAccount(val iban: String, val amount: String)

private data class Ln15RenamedPlainBankHolder(val payment: Ln15BankAccount)
