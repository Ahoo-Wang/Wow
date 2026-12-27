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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonPropertyDescription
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
 * Targeted transition & edge-case tests for #10491:
 * - plain class with `x-wow-given-up` becoming a union (event & scheduled command, with/without matching type id);
 * - union whose type id temporarily becomes ambiguous keeping live fields untouched;
 * - property-level `@JsonTypeInfo`/`@JsonSubTypes` unions (real generated classes) & union shrinking to surviving plain class;
 * - uncompared generator-revision checks for dropped `x-wow-given-up` and reused `lostNames`;
 * - shared JVM class keeping `lostNames` across two events at different revisions.
 */
class LostNamesTransitionsTest {
    private val owner = "project ':shop-server'"
    private val nullableInt = mapOf("type" to listOf("integer", "null"), "format" to "int32")

    @Test
    fun `plain class with x-wow-given-up becoming a union preserves given-up names on events and scheduled commands`(
        @TempDir directory: File,
    ) {
        for (member in listOf(Member.EVENT, Member.COMMAND)) {
            for (matched in listOf(true, false)) {
                verifyPlainGivenUpToUnion(File(directory, "${member.name}-$matched"), member, matched)
            }
        }
    }

    private fun verifyPlainGivenUpToUnion(directory: File, member: Member, matched: Boolean) {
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

        fun plain(withNumber: Boolean, givenUp: Boolean): Map<String, Any?> {
            val props = linkedMapOf<String, Any?>("holder" to STRING)
            if (matched) props["kind"] = mapOf("const" to "card")
            if (withNumber) props["number"] = STRING
            return buildMap {
                put("type", "object")
                put("properties", props)
                put("required", if (matched) listOf("holder", "kind") else listOf("holder"))
                put(CLASS_KEYWORD, "shop.PlainPay")
                if (givenUp) put(JsonReading.GIVEN_UP, listOf("number"))
            }
        }

        fun union(cardNumber: Boolean = false, bankNumber: Boolean = false): Map<String, Any?> {
            fun branch(id: String, cls: String, withNumber: Boolean): Map<String, Any?> {
                val props = linkedMapOf<String, Any?>("kind" to mapOf("const" to id), "holder" to STRING)
                if (withNumber) props["number"] = nullableInt
                return mapOf(
                    "type" to "object",
                    "properties" to props,
                    "required" to listOf("kind", "holder"),
                    CLASS_KEYWORD to cls,
                )
            }
            return mapOf(
                "anyOf" to listOf(branch("card", "shop.Card", cardNumber), branch("bank", "shop.Bank", bankNumber)),
                CLASS_KEYWORD to "shop.Pay",
            )
        }

        // v1: plain class with `number: String`.
        ManifestJson.write(manifest("10.1.0", plain(withNumber = true, givenUp = false)), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        // v2: gives up `number` via x-wow-given-up (lives only in $defs, not lostNames).
        ManifestJson.write(manifest("11.0.0", plain(withNumber = false, givenUp = true)), current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
        // v3: becomes sealed union Card | Bank without `number`.
        ManifestJson.write(manifest("12.0.0", union()), current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        val expectedClasses = if (matched) {
            mapOf("shop.Card" to setOf("number"))
        } else {
            mapOf("shop.Card" to setOf("number"), "shop.Bank" to setOf("number"))
        }
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(expectedClasses)
        // v4: Card re-adding `number: Int?` is REFUSED (pinned) even with discardHistory!
        ManifestJson.write(manifest("13.0.0", union(cardNumber = true)), current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        }.message.assert().contains("payment.anyOf[0].number", "which no version and no flag allows")
        // When matched, Bank may freely add `number`; when unmatched, Bank is also refused.
        ManifestJson.write(manifest("13.0.0", union(bankNumber = true)), current)
        if (matched) {
            ManifestTools.recordBaseline(current, baseline, true, report, owner)
            ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
        } else {
            assertThrows<IllegalStateException> {
                ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
            }.message.assert().contains("payment.anyOf[1].number")
        }
    }

    @Test
    fun `union whose type id becomes temporarily ambiguous does not mark live subtypes removed`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")

        fun branch(id: String, field: String, scheme: String? = null): Map<String, Any?> {
            val props = linkedMapOf<String, Any?>("kind" to mapOf("const" to id), field to STRING)
            if (scheme != null) props["scheme"] = mapOf("const" to scheme)
            return mapOf(
                "type" to "object",
                "properties" to props,
                "required" to listOf("kind", field),
                CLASS_KEYWORD to "shop.$id",
            )
        }

        fun manifest(version: String, branches: List<Map<String, Any?>>) = BASELINE.def(
            "shop.ItemAdded",
            schema("payment" to mapOf("anyOf" to branches, CLASS_KEYWORD to "shop.Pay")) +
                (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", version))

        // v1: unambiguous type id `kind`.
        ManifestJson.write(manifest("10.1.0", listOf(branch("card", "holder"), branch("bank", "iban"))), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        // v2: both subtypes gain distinct `scheme` const -> placeOf returns null (ambiguous), must NOT record removals.
        ManifestJson.write(
            manifest("11.0.0", listOf(branch("card", "holder", "visa"), branch("bank", "iban", "sepa"))),
            current,
        )
        ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
        // v3: 3rd subtype without `scheme` makes `kind` unambiguous again -> live fields pass cleanly!
        ManifestJson.write(
            manifest(
                "12.0.0",
                listOf(branch("card", "holder", "visa"), branch("bank", "iban", "sepa"), branch("cash", "cashier")),
            ),
            current,
        )
        ManifestTools.recordBaseline(current, baseline, true, report, owner)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    fun `property-level polymorphic union keeps removed subtype fields and shrinking to surviving subtype keeps live fields`(
        @TempDir directory: File,
    ) {
        fun eventManifest(holder: Class<*>, version: String) = Member.EVENT.manifest(holder, version).let { base ->
            @Suppress("UNCHECKED_CAST")
            val body = base.defs.getValue("shop.ItemAdded") as Map<String, Any?>
            base.def("shop.ItemAdded", body + (CLASS_KEYWORD to holder.name))
        }

        // Real generated property-level @JsonTypeInfo / @JsonSubTypes union (bare anyOf, no union x-wow-class).
        val propBuild = Build(File(directory, "prop-union"))
        propBuild.write(eventManifest(PropUnionTwoHolder::class.java, "10.1.0"))
        propBuild.record()
        // Remove Card leaving Bank | Cash -> keyed under PropUnionRemovedHolder#payment!
        propBuild.write(eventManifest(PropUnionRemovedHolder::class.java, "11.0.0"))
        propBuild.record(discardHistory = true)
        propBuild.lostNames().subtypes.assert().isEqualTo(
            mapOf("${PropUnionRemovedHolder::class.java.name}#payment" to mapOf("card" to setOf("holder", "number"))),
        )
        propBuild.check().assert().isZero()
        // Bringing Card back with `number` is REFUSED (pinned)!
        propBuild.write(eventManifest(PropUnionRestoredHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { propBuild.record(discardHistory = true) }.message.assert()
            .contains("${Member.EVENT.path}.schema.payment.anyOf[0].number", "which no version and no flag allows")

        // Shrinking [Card(holder, number), Bank(iban)] to surviving plain class Bank(iban) keeps iban live & guards Card's fields.
        val shrinkBuild = Build(File(directory, "shrink-survivor"))
        shrinkBuild.write(eventManifest(PropUnionTwoHolder::class.java, "10.1.0"))
        shrinkBuild.record()
        shrinkBuild.write(eventManifest(PropPlainBankHolder::class.java, "11.0.0"))
        shrinkBuild.record(discardHistory = true)
        shrinkBuild.lostNames().classes.assert().isEqualTo(
            mapOf(PropBank::class.java.name to setOf("holder", "kind", "number")),
        )
        shrinkBuild.check().assert().isZero()
    }

    @Test
    fun `uncompared generator revision refuses dropped x-wow-given-up and reused lostNames and writes clean baseline`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")

        fun schemaOf(props: Map<String, Any?>, givenUp: List<String> = emptyList()) = buildMap<String, Any?> {
            put("type", "object")
            put("properties", props)
            put("required", listOf("productId"))
            put(CLASS_KEYWORD, "shop.ItemAdded")
            if (givenUp.isNotEmpty()) put(JsonReading.GIVEN_UP, givenUp)
        }

        val v1 = BASELINE.def("shop.ItemAdded", schemaOf(mapOf("productId" to STRING), givenUp = listOf("count")))
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(
            v1,
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.ItemAdded" to setOf("summary"))),
        ).write(baseline)

        // (a) Dropping @JsonIgnoreProperties("count") across uncompared revision is REFUSED (pinned)!
        ManifestJson.write(BASELINE.def("shop.ItemAdded", schemaOf(mapOf("productId" to STRING))), current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        }.message.assert().contains("count", "was given up before")

        // (b) Re-adding `count` or `summary` across uncompared revision is REFUSED (pinned)!
        ManifestJson.write(
            BASELINE.def(
                "shop.ItemAdded",
                schemaOf(mapOf("productId" to STRING, "summary" to nullableInt), givenUp = listOf("count")),
            ),
            current,
        )
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        }.message.assert().contains("summary", "which no version and no flag allows")

        // (c) Naming `summary` in x-wow-given-up drops it from lostNames so immediate check passes with zero drift!
        ManifestJson.write(
            BASELINE.def(
                "shop.ItemAdded",
                schemaOf(mapOf("productId" to STRING), givenUp = listOf("count", "summary"))
            ),
            current,
        )
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    fun `shared JVM class keeps lostNames guarded across two events until every event raises revision`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")

        fun manifest(version: String, revA: Int, revB: Int, cardProps: Map<String, Any?>) = BASELINE
            .cart { agg ->
                agg.copyWith(
                    events = listOf(
                        EventManifest(name = "ItemAdded", revision = revA, schema = "#/${'$'}defs/shop.ItemAdded"),
                        EventManifest(name = "ItemUpdated", revision = revB, schema = "#/${'$'}defs/shop.ItemUpdated"),
                    ),
                )
            }
            .def(
                "shop.ItemAdded",
                schema("card" to mapOf("${'$'}ref" to "#/${'$'}defs/shop.SharedCard"), required = listOf("card")) +
                    (CLASS_KEYWORD to "shop.ItemAdded"),
            )
            .def(
                "shop.ItemUpdated",
                schema("card" to mapOf("${'$'}ref" to "#/${'$'}defs/shop.SharedCard"), required = listOf("card")) +
                    (CLASS_KEYWORD to "shop.ItemUpdated"),
            )
            .def(
                "shop.SharedCard",
                mapOf(
                    "type" to "object",
                    "properties" to cardProps,
                    "required" to listOf("holder"),
                    CLASS_KEYWORD to "shop.SharedCard",
                ),
            )
            .copyWith(service = ServiceInfo("shop-service", version))

        val withComputed = mapOf("holder" to STRING, "summary" to (STRING + ("readOnly" to true)))
        val withoutSummary = mapOf("holder" to STRING)
        val withStoredSummary = mapOf("holder" to STRING, "summary" to nullableInt)

        // v1 -> v2: remove computed `summary` on SharedCard -> recorded in lostNames.classes[shop.SharedCard].
        ManifestJson.write(manifest("10.1.0", 1, 1, withComputed), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        ManifestJson.write(manifest("11.0.0", 1, 1, withoutSummary), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(mapOf("shop.SharedCard" to setOf("summary")))

        // v3: raise revision on ItemAdded alone (ItemUpdated stays rev 1) -> SharedCard stays in lostNames!
        ManifestJson.write(manifest("11.1.0", 2, 1, withoutSummary), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(mapOf("shop.SharedCard" to setOf("summary")))

        // Re-adding `summary` on SharedCard is still REFUSED on ItemUpdated (rev 1)!
        ManifestJson.write(manifest("11.2.0", 2, 1, withStoredSummary), current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains("events[ItemUpdated].schema.card.summary")

        // Raising every event sharing SharedCard clears SharedCard's lostNames and lets `summary` return.
        ManifestJson.write(manifest("12.0.0", 3, 2, withStoredSummary), current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
    }

    @Test
    fun `narrowing a union to a surviving subtype keeps its own live type id and shared fields`(
        @TempDir directory: File
    ) {
        fun memberManifest(member: Member, holder: Class<*>, version: String) =
            member.manifest(holder, version).let { base ->
                val rootKey = if (member == Member.EVENT) "shop.ItemAdded" else "shop.AddItem"

                @Suppress("UNCHECKED_CAST")
                val body = base.defs.getValue(rootKey) as Map<String, Any?>
                base.def(rootKey, body + (CLASS_KEYWORD to holder.name))
            }

        for (member in listOf(Member.EVENT, Member.COMMAND)) {
            // (a1) Sealed union Payment(Card | Bank) narrowed directly to concrete subtype Payment.Bank (with const kind).
            val direct = Build(File(directory, "${member.name}-direct"))
            direct.write(memberManifest(member, NarrowUnionHolder::class.java, "10.1.0"))
            direct.record()
            direct.write(memberManifest(member, NarrowBankDirectHolder::class.java, "11.0.0"))
            direct.record(discardHistory = true)
            direct.lostNames().subtypes.assert().isEqualTo(
                mapOf(
                    "${NarrowBankDirectHolder::class.java.name}#payment" to mapOf("card" to setOf("holder", "number"))
                ),
            )
            direct.check().assert().isZero()

            // (a2) Property listing [Card, Bank] narrowed to [Bank] alone keeps `kind` type id and card's subtype entry.
            val singleProp = Build(File(directory, "${member.name}-single-prop"))
            singleProp.write(memberManifest(member, PropUnionTwoHolder::class.java, "10.1.0"))
            singleProp.record()
            singleProp.write(memberManifest(member, PropUnionSingleBankHolder::class.java, "11.0.0"))
            singleProp.record(discardHistory = true)
            singleProp.lostNames().subtypes.assert().isEqualTo(
                mapOf(
                    "${PropUnionSingleBankHolder::class.java.name}#payment" to mapOf("card" to setOf("holder", "number")),
                ),
            )
            singleProp.check().assert().isZero()

            // (b) Survivor Bank(iban, amount) sharing `amount` with earlier removed sibling Cash(amount, cashier).
            val shared = Build(File(directory, "${member.name}-shared-sibling"))
            shared.write(memberManifest(member, SharedThreeUnionHolder::class.java, "10.1.0"))
            shared.record()
            shared.write(memberManifest(member, SharedTwoUnionHolder::class.java, "11.0.0"))
            shared.record(discardHistory = true)
            shared.lostNames().subtypes.assert().isEqualTo(
                mapOf(SharedTwoBase::class.java.name to mapOf("cash" to setOf("amount", "cashier"))),
            )
            shared.write(memberManifest(member, SharedPlainBankHolder::class.java, "12.0.0"))
            shared.record(discardHistory = true)
            // SharedBank still inherits @JsonTypeInfo from SharedTwoBase (const kind stays live); amount stays live too,
            // and both removed siblings stay keyed by type id under subtypes.
            shared.lostNames().subtypes.assert().isEqualTo(
                mapOf(
                    "${SharedPlainBankHolder::class.java.name}#payment" to mapOf(
                        "card" to setOf("holder"),
                        "cash" to setOf("amount", "cashier"),
                    ),
                ),
            )
            shared.check().assert().isZero()
        }
    }

    @Test
    fun `property-level union key survives JsonAlias property rename and allOf description wrapper`(
        @TempDir directory: File,
    ) {
        fun completeEvent(holder: Class<*>, version: String): me.ahoo.wow.manifest.Manifest {
            val loader = LostNamesTransitionsTest::class.java.classLoader
            val defs = SchemaIntrospector(loader)
                .complete(SchemaIntrospectorFixtures.stateFragment(holder)).defs

            @Suppress("UNCHECKED_CAST")
            val body = defs.values.map { it as Map<String, Any?> }.single { it[CLASS_KEYWORD] == holder.name }
            val extra = defs.filterValues { it !== body }
            val manifest = BASELINE.def("shop.ItemAdded", body)

            @Suppress("UNCHECKED_CAST")
            return extra.entries.fold(manifest) { acc, (k, v) -> acc.def(k, v as Map<String, Any?>) }
                .copyWith(service = ServiceInfo("shop-service", version))
        }

        // (a) @JsonAlias property rename: `payment` -> `@JsonAlias("payment") val pay`.
        val aliasBuild = Build(File(directory, "prop-alias"))
        aliasBuild.write(completeEvent(PropUnionTwoHolder::class.java, "10.1.0"))
        aliasBuild.record()
        aliasBuild.write(completeEvent(PropUnionRemovedHolder::class.java, "11.0.0"))
        aliasBuild.record(discardHistory = true)
        aliasBuild.write(completeEvent(PropUnionRenamedPayHolder::class.java, "12.0.0"))
        aliasBuild.record()
        aliasBuild.lostNames().subtypes.assert().isEqualTo(
            mapOf("${PropUnionRenamedPayHolder::class.java.name}#pay" to mapOf("card" to setOf("holder", "number"))),
        )
        aliasBuild.check().assert().isZero()
        aliasBuild.write(completeEvent(PropUnionRenamedRestoredHolder::class.java, "13.0.0"))
        assertThrows<IllegalStateException> { aliasBuild.record(discardHistory = true) }.message.assert()
            .contains("${Member.EVENT.path}.schema.pay.anyOf[0].number", "which no version and no flag allows")

        // (b) Holder wrapped in `allOf` when `@JsonPropertyDescription` is added on `box`.
        val boxBuild = Build(File(directory, "prop-allof"))
        boxBuild.write(completeEvent(BoxHolderPlain::class.java, "10.1.0"))
        boxBuild.record()
        boxBuild.write(completeEvent(BoxHolderRemoved::class.java, "11.0.0"))
        boxBuild.record(discardHistory = true)
        boxBuild.write(completeEvent(BoxHolderDescribed::class.java, "12.0.0"))
        boxBuild.record()
        boxBuild.lostNames().subtypes.assert().isEqualTo(
            mapOf("${UnionBoxRemoved::class.java.name}#payment" to mapOf("card" to setOf("holder", "number"))),
        )
        boxBuild.check().assert().isZero()
    }

    @Test
    fun `uncompared generator revision checks returning subtype and returning computed property`(
        @TempDir directory: File,
    ) {
        // (a) Returning subtype across uncompared revision: refused if reclaiming field, moved to classes if clean.
        val subDir = File(directory, "uncompared-sub")
        val subBase = File(subDir, "baseline.json")
        val subCur = File(subDir, "manifest.json")
        val subRep = File(subDir, "report.txt")
        val removedManifest = Member.EVENT.manifest(GrowFieldLessHolder::class.java, "10.1.0")
        Baseline.of(
            removedManifest,
            10,
            generatorRevision = 99,
            lostNames = LostNames(subtypes = mapOf(GrowPairLess::class.java.name to mapOf("bank" to setOf("iban")))),
        ).write(subBase)
        ManifestJson.write(Member.EVENT.manifest(GrowPairLessHolder::class.java, "11.0.0"), subCur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(subCur, subBase, true, subRep, owner, discardHistory = true)
        }.message.assert().contains("iban", "which no version and no flag allows")

        // Returning subtype WITHOUT `iban` moves `iban` into `lostNames.classes[Bank]` -> immediate check passes!
        val bankNoIban = BASELINE.def(
            "shop.ItemAdded",
            schema(
                "payment" to mapOf(
                    "anyOf" to listOf(
                        mapOf(
                            "type" to "object",
                            "properties" to mapOf("kind" to mapOf("const" to "card"), "holder" to STRING),
                            "required" to listOf("kind", "holder"),
                            CLASS_KEYWORD to "shop.Card",
                            JsonReading.GIVEN_UP to listOf("number"),
                        ),
                        mapOf(
                            "type" to "object",
                            "properties" to mapOf("kind" to mapOf("const" to "bank")),
                            "required" to listOf("kind"),
                            CLASS_KEYWORD to "shop.Bank",
                        ),
                    ),
                    CLASS_KEYWORD to GrowPairLess::class.java.name,
                ),
            ) + (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(bankNoIban, subCur)
        ManifestTools.recordBaseline(subCur, subBase, true, subRep, owner)
        Baseline.read(subBase).lostNames.classes.assert().isEqualTo(
            mapOf("shop.Bank" to setOf("iban")),
        )
        ManifestTools.checkCompatibility(subBase, subCur, subRep, owner).assert().isZero()
    }

    @Test
    fun `uncompared generator revision drops returning computed property from lostNames`(
        @TempDir directory: File,
    ) {
        // (b) Returning computed property drops from lostNames so immediate check passes with zero drift.
        val compDir = File(directory, "uncompared-computed")
        val compBase = File(compDir, "baseline.json")
        val compCur = File(compDir, "manifest.json")
        val compRep = File(compDir, "report.txt")
        val withComputed = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "total" to (STRING + ("readOnly" to true)), required = listOf("productId")) +
                (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        Baseline.of(
            withComputed,
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.ItemAdded" to setOf("total"))),
        ).write(compBase)
        ManifestJson.write(withComputed, compCur)
        ManifestTools.recordBaseline(compCur, compBase, false, compRep, owner)
        Baseline.read(compBase).lostNames.isEmpty().assert().isTrue()
        ManifestTools.checkCompatibility(compBase, compCur, compRep, owner).assert().isZero()
    }

    @Test
    fun `uncompared generator revision carries renamed root class and self-listed polymorphic class`(
        @TempDir directory: File,
    ) {
        // (c) Renamed root class carries both lostNames and x-wow-given-up across uncompared revision.
        val renDir = File(directory, "uncompared-rename")
        val renBase = File(renDir, "baseline.json")
        val renCur = File(renDir, "manifest.json")
        val renRep = File(renDir, "report.txt")
        val oldRoot = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) +
                (CLASS_KEYWORD to "shop.OldEvent") + (JsonReading.GIVEN_UP to listOf("count")),
        ).copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(
            oldRoot,
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.OldEvent" to setOf("summary"))),
        ).write(renBase)
        val newRootDropped = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + (CLASS_KEYWORD to "shop.NewEvent"),
        ).copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(newRootDropped, renCur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(renCur, renBase, true, renRep, owner, discardHistory = true)
        }.message.assert().contains("count", "was given up before")
        val newRootKept = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) +
                (CLASS_KEYWORD to "shop.NewEvent") + (JsonReading.GIVEN_UP to listOf("count")),
        ).copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(newRootKept, renCur)
        ManifestTools.recordBaseline(renCur, renBase, false, renRep, owner)
        Baseline.read(renBase).lostNames.classes.assert().isEqualTo(mapOf("shop.NewEvent" to setOf("summary")))
        ManifestTools.checkCompatibility(renBase, renCur, renRep, owner).assert().isZero()

        // (d) Self-listed polymorphic class (`@JsonSubTypes` listing itself) keeps its x-wow-given-up without false refusal.
        val selfDir = File(directory, "uncompared-self-listed")
        val selfBase = File(selfDir, "baseline.json")
        val selfCur = File(selfDir, "manifest.json")
        val selfRep = File(selfDir, "report.txt")
        val selfManifest = Member.EVENT.manifest(SelfListedHolder::class.java, "11.0.0")
        Baseline.of(selfManifest, 10, generatorRevision = 99).write(selfBase)
        ManifestJson.write(selfManifest, selfCur)
        ManifestTools.recordBaseline(selfCur, selfBase, false, selfRep, owner)
        ManifestTools.checkCompatibility(selfBase, selfCur, selfRep, owner).assert().isZero()
    }
}

private interface PropPay
private data class PropCard(val holder: String, val number: String) : PropPay
private data class PropCardIntNumber(val holder: String, val number: Int? = null) : PropPay
private data class PropBank(val iban: String) : PropPay
private data class PropCash(val cashier: String) : PropPay

private data class PropUnionTwoHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(PropCard::class, name = "card"),
        JsonSubTypes.Type(PropBank::class, name = "bank"),
    )
    val payment: PropPay,
)

private data class PropUnionRemovedHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(PropBank::class, name = "bank"),
        JsonSubTypes.Type(PropCash::class, name = "cash"),
    )
    val payment: PropPay,
)

private data class PropUnionRestoredHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(PropCardIntNumber::class, name = "card"),
        JsonSubTypes.Type(PropBank::class, name = "bank"),
        JsonSubTypes.Type(PropCash::class, name = "cash"),
    )
    val payment: PropPay,
)

@JsonIgnoreProperties
private data class PropPlainBankHolder(val payment: PropBank)

private data class PropUnionSingleBankHolder(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(JsonSubTypes.Type(PropBank::class, name = "bank"))
    val payment: PropPay,
)

private data class PropUnionRenamedPayHolder(
    @param:JsonAlias("payment")
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(PropBank::class, name = "bank"),
        JsonSubTypes.Type(PropCash::class, name = "cash"),
    )
    val pay: PropPay,
)

private data class PropUnionRenamedRestoredHolder(
    @param:JsonAlias("payment")
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(PropCardIntNumber::class, name = "card"),
        JsonSubTypes.Type(PropBank::class, name = "bank"),
        JsonSubTypes.Type(PropCash::class, name = "cash"),
    )
    val pay: PropPay,
)

private data class UnionBoxTwo(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(PropCard::class, name = "card"),
        JsonSubTypes.Type(PropBank::class, name = "bank"),
    )
    val payment: PropPay,
)

private data class UnionBoxRemoved(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @field:JsonSubTypes(
        JsonSubTypes.Type(PropBank::class, name = "bank"),
        JsonSubTypes.Type(PropCash::class, name = "cash"),
    )
    val payment: PropPay,
)

private data class BoxHolderPlain(val payment: UnionBoxTwo)
private data class BoxHolderRemoved(val payment: UnionBoxRemoved)
private data class BoxHolderDescribed(@param:JsonPropertyDescription("wrapped box") val payment: UnionBoxRemoved)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
private sealed interface NarrowPayment {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : NarrowPayment

    @JsonTypeName("bank")
    data class Bank(val iban: String) : NarrowPayment
}

private data class NarrowUnionHolder(val payment: NarrowPayment)
private data class NarrowBankDirectHolder(val payment: NarrowPayment.Bank)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(SharedCard::class, name = "card"),
    JsonSubTypes.Type(SharedBank::class, name = "bank"),
    JsonSubTypes.Type(SharedCash::class, name = "cash"),
)
private interface SharedUnionBase

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(SharedCard::class, name = "card"),
    JsonSubTypes.Type(SharedBank::class, name = "bank"),
)
private interface SharedTwoBase

private data class SharedCard(val holder: String) : SharedUnionBase, SharedTwoBase
private data class SharedBank(val iban: String, val amount: String) : SharedUnionBase, SharedTwoBase
private data class SharedCash(val amount: String, val cashier: String) : SharedUnionBase

private data class SharedThreeUnionHolder(val payment: SharedUnionBase)
private data class SharedTwoUnionHolder(val payment: SharedTwoBase)
private data class SharedPlainBankHolder(val payment: SharedBank)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(SelfListedBase::class, name = "base"),
    JsonSubTypes.Type(SelfListedSub::class, name = "sub"),
)
@JsonIgnoreProperties("legacy")
private open class SelfListedBase(val id: String)

private class SelfListedSub(id: String, val extra: String) : SelfListedBase(id)
private data class SelfListedHolder(val payment: SelfListedBase)
