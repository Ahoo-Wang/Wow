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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.EnclosingOwner
import me.ahoo.wow.manifest.tools.compat.LegacyRemovedFields
import me.ahoo.wow.manifest.tools.compat.LostNames
import me.ahoo.wow.manifest.tools.compat.UnreadableBaselineException
import me.ahoo.wow.manifest.tools.schema.JsonReading
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Edge-case tests for nested alias transitions, anonymous union targets, and legacy baseline checks (#10491).
 */
class LostNamesEdgeCasesTest {
    private val owner = "project ':shop-server'"

    @Test
    fun `nested alias rename during transition and empty plain to union are handled`(
        @TempDir directory: File,
    ) {
        val aliasDir = File(directory, "nested-alias")
        val aliasBase = File(aliasDir, "baseline.json")
        val aliasCur = File(aliasDir, "manifest.json")
        val aliasRep = File(aliasDir, "report.txt")
        val addrV1 = schema("zip" to STRING) + (CLASS_KEYWORD to "shop.Address")
        val cardBranch = schema("kind" to mapOf("const" to "card"), "holder" to STRING) + (CLASS_KEYWORD to "shop.Card")
        val bankBranch = schema(
            "kind" to mapOf("const" to "bank"),
            "oldAddr" to mapOf("\$ref" to "#/\$defs/shop.Address"),
        ) + (CLASS_KEYWORD to "shop.Bank")
        val plainRenamed = schema(
            "newAddr" to mapOf("\$ref" to "#/\$defs/shop.Address"),
        ) + (CLASS_KEYWORD to "shop.PaymentInfo") + (JsonReading.ALIAS to mapOf("newAddr" to listOf("oldAddr")))
        val payUnion = mapOf("anyOf" to listOf(cardBranch, bankBranch), CLASS_KEYWORD to "shop.Pay")
        val v1 = BASELINE
            .def("shop.ItemAdded", schema("payment" to payUnion) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .def("shop.Address", addrV1)
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(v1, 10, lostNames = LostNames(classes = mapOf("shop.Address" to setOf("summary")))).write(aliasBase)
        val v2 = v1.def("shop.ItemAdded", schema("payment" to plainRenamed) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(v2, aliasCur)
        ManifestTools.recordBaseline(aliasCur, aliasBase, true, aliasRep, owner, discardHistory = true)
        Baseline.read(aliasBase).lostNames.classes["shop.Address"].assert().isEqualTo(setOf("summary"))

        val empDir = File(directory, "empty-plain-to-union")
        val empBase = File(empDir, "baseline.json")
        val empCur = File(empDir, "manifest.json")
        val empRep = File(empDir, "report.txt")
        val emptyPlain = schema() + (CLASS_KEYWORD to "shop.EmptyPay")
        val anonUnion = mapOf(
            "anyOf" to listOf(
                schema("kind" to mapOf("const" to "card"), "holder" to STRING),
                schema("kind" to mapOf("const" to "bank"), "iban" to STRING),
            ),
            CLASS_KEYWORD to "shop.Pay",
        )
        val ev1 = BASELINE.def("shop.ItemAdded", schema("payment" to emptyPlain) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        val ev2 = BASELINE.def("shop.ItemAdded", schema("payment" to anonUnion) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(ev1, empCur)
        ManifestTools.recordBaseline(empCur, empBase, false, empRep, owner)
        ManifestJson.write(ev2, empCur)
        ManifestTools.recordBaseline(empCur, empBase, true, empRep, owner, discardHistory = true)
    }

    @Test
    fun `plain to root anonymous union and legacy defs-only command check are refused`(
        @TempDir directory: File,
    ) {
        val anonSubDir = File(directory, "plain-to-anon-subtype")
        val anonSubBase = File(anonSubDir, "baseline.json")
        val anonSubCur = File(anonSubDir, "manifest.json")
        val anonSubRep = File(anonSubDir, "report.txt")
        val oldPlain = schema("legacy" to STRING) + (CLASS_KEYWORD to "shop.OldPay")
        val rootAnonUnion = mapOf(
            "anyOf" to listOf(
                schema("kind" to mapOf("const" to "card"), "holder" to STRING),
                schema("kind" to mapOf("const" to "bank"), "iban" to STRING),
            ),
        )
        val p1 = BASELINE.def("shop.ItemAdded", oldPlain).copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        val p2 = BASELINE.def("shop.ItemAdded", rootAnonUnion).copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(p1, anonSubCur)
        ManifestTools.recordBaseline(anonSubCur, anonSubBase, false, anonSubRep, owner)
        ManifestJson.write(p2, anonSubCur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(anonSubCur, anonSubBase, true, anonSubRep, owner, discardHistory = true)
        }.message.assert().contains("cannot keep lost name 'legacy'")

        val legDir = File(directory, "legacy-defs-only")
        val legBase = File(legDir, "baseline.json")
        val legCur = File(legDir, "manifest.json")
        val legRep = File(legDir, "report.txt")
        val m = BASELINE.def("shop.ItemAdded", schema("id" to STRING) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        ManifestJson.write(m, legCur)
        Baseline.of(m, 10).write(legBase)

        @Suppress("UNCHECKED_CAST")
        val raw = StateJson.mapper.readValue(legBase.readText(), MutableMap::class.java) as MutableMap<String, Any?>
        raw["storedCommands"] = mapOf("shop.cart.AddItem" to mapOf("\$defs" to mapOf("Old" to STRING)))
        raw["eventTombstones"] = mapOf("shop.cart.ItemAdded" to mapOf("fields" to emptyMap<String, Any?>()))
        legBase.writeText(StateJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(raw))
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(legBase, legCur, legRep, owner)
        }.message.assert().contains("(legacy \$defs)", "(no fields)")
    }

    @Test
    fun `LostNames read errors, EnclosingOwner aliases, and LegacyRemovedFields rendering without current`(
        @TempDir directory: File,
    ) {
        val dummy = File(directory, "baseline.json")
        assertThrows<UnreadableBaselineException> { LostNames.read(dummy, 42) }
        assertThrows<UnreadableBaselineException> { LostNames.read(dummy, mapOf("bogus" to emptyMap<String, Any>())) }
        assertThrows<UnreadableBaselineException> { LostNames.read(dummy, mapOf("classes" to 42)) }
        assertThrows<UnreadableBaselineException> { LostNames.read(dummy, mapOf("subtypes" to 42)) }
        assertThrows<UnreadableBaselineException> { LostNames.read(dummy, mapOf("subtypes" to mapOf("X" to 42))) }
        assertThrows<UnreadableBaselineException> { LostNames.read(dummy, mapOf("classes" to mapOf("X" to 42))) }
        val blankName = mapOf("classes" to mapOf("X" to listOf("")))
        assertThrows<UnreadableBaselineException> { LostNames.read(dummy, blankName) }

        val aliased = EnclosingOwner(oldClass = "shop.Order", newClass = "shop.Order").withAlias("oldPay", "newPay")
        aliased.keyFor("newPay", baselineSide = true).assert().isEqualTo("shop.Order#oldPay")
        aliased.keyFor("newPay.inner", baselineSide = true).assert().isEqualTo("shop.Order#oldPay.inner")
        aliased.keyFor("newPay[0]", baselineSide = true).assert().isEqualTo("shop.Order#oldPay[0]")
        aliased.keyFor("other", baselineSide = true).assert().isEqualTo("shop.Order#other")
        aliased.keyFor("newPay", baselineSide = false).assert().isEqualTo("shop.Order#newPay")

        val legacy = LegacyRemovedFields.read(
            dummy,
            mapOf(
                "eventTombstones" to mapOf("shop.cart.ItemAdded" to mapOf("fields" to mapOf("note" to STRING))),
                "storedCommands" to mapOf("shop.cart.AddItem" to mapOf("fields" to mapOf("old" to STRING))),
            ),
        )!!
        legacy.refusalMessage(owner, "baseline.json", "updateWowManifestBaseline", current = null)
            .assert().contains(
                "eventTombstones of shop.cart.ItemAdded: note",
                "storedCommands of shop.cart.AddItem: old"
            )
    }

    @Test
    fun `unidentified union removal and plain to named-base anonymous-subtype union are handled`(
        @TempDir directory: File,
    ) {
        // (a) Union whose alternatives have no type id: removing one is refused, and prior subtypes are carried.
        val unidDir = File(directory, "unidentified-union")
        val unidBase = File(unidDir, "baseline.json")
        val unidCur = File(unidDir, "manifest.json")
        val unidRep = File(unidDir, "report.txt")
        val altA = schema("a" to STRING)
        val altB = schema("b" to STRING)
        val altC = schema("c" to STRING)
        val u1 = mapOf("anyOf" to listOf(altA, altB), CLASS_KEYWORD to "shop.Pay")
        val u2 = mapOf("anyOf" to listOf(altB, altC), CLASS_KEYWORD to "shop.Pay")
        val m1 = BASELINE.def("shop.ItemAdded", schema("payment" to u1) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        val m2 = BASELINE.def("shop.ItemAdded", schema("payment" to u2) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        Baseline.of(m1, 10, lostNames = LostNames(subtypes = mapOf("shop.Pay" to mapOf("old" to setOf("x")))))
            .write(unidBase)
        ManifestJson.write(m2, unidCur)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(unidCur, unidBase, true, unidRep, owner, discardHistory = false)
        }.message.assert().contains("union's type id cannot be told")
        ManifestTools.recordBaseline(unidCur, unidBase, true, unidRep, owner, discardHistory = true)
        Baseline.read(unidBase).lostNames.subtypes["shop.Pay"].assert().isEqualTo(mapOf("old" to setOf("x")))

        // (b) Plain with field -> named union whose subtypes lack x-wow-class records under lostNames.subtypes.
        val namedDir = File(directory, "plain-to-named-anon-subtypes")
        val namedBase = File(namedDir, "baseline.json")
        val namedCur = File(namedDir, "manifest.json")
        val namedRep = File(namedDir, "report.txt")
        val oldPlain = schema("legacy" to STRING) + (CLASS_KEYWORD to "shop.OldPay")
        val namedUnion = mapOf(
            "anyOf" to listOf(
                schema("kind" to mapOf("const" to "card"), "holder" to STRING),
                schema("kind" to mapOf("const" to "bank"), "iban" to STRING),
            ),
            CLASS_KEYWORD to "shop.Pay",
        )
        val n1 = BASELINE.def("shop.ItemAdded", schema("payment" to oldPlain) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        val n2 = BASELINE.def("shop.ItemAdded", schema("payment" to namedUnion) + (CLASS_KEYWORD to "shop.ItemAdded"))
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(n1, namedCur)
        ManifestTools.recordBaseline(namedCur, namedBase, false, namedRep, owner)
        ManifestJson.write(n2, namedCur)
        ManifestTools.recordBaseline(namedCur, namedBase, true, namedRep, owner, discardHistory = true)
        Baseline.read(namedBase).lostNames.subtypes["shop.Pay"].assert()
            .isEqualTo(mapOf("bank" to setOf("legacy"), "card" to setOf("legacy")))
    }
}
