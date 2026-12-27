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
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Build
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Member
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.LostNames
import me.ahoo.wow.manifest.tools.compat.UnreadableBaselineException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Tests for #10491: [LostNames] encoding/validation, legacy `eventTombstones` / `storedCommands.*.fields` migration
 * refusal, 10 additive releases leaving `lostNames` absent, removed type id on plain class, subtype removal &
 * transition to plain / union, class rename carry, and the `asNullableAgainst` `x-wow-given-up` fix.
 */
class LostNamesTest {
    private val owner = "project ':shop-server'"
    private val nullableString = mapOf("type" to listOf("string", "null"))
    private val int32 = mapOf("type" to "integer", "format" to "int32")

    @Test
    @Suppress("LongMethod")
    fun `gate and recordBaseline should refuse legacy eventTombstones and storedCommands fields listing every field`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val manifest = BASELINE.copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        ManifestJson.write(manifest, current)
        Baseline.of(manifest, 10).write(baseline)
        val withLegacy = baseline.readText().trimEnd().removeSuffix("}") +
            """,
  "eventTombstones" : {
    "shop.cart.ItemAdded" : {
      "revision" : 1,
      "fields" : {
        "count" : { "type" : "integer" },
        "payment.kind" : { "const" : "card" },
        "summary" : { "type" : "string", "readOnly" : true }
      }
    }
  },
  "storedCommands" : {
    "shop.cart.AddItem" : {
      "fields" : {
        "note" : { "type" : "string" },
        "payment.anyOf[kind=\"card\"].number" : { "type" : "string" }
      }
    }
  }
}"""
        baseline.writeText(withLegacy)

        // Both gate and recordBaseline (with 0 or 1 flag) refuse listing every field and the 3 steps.
        listOf(
            { ManifestTools.checkCompatibility(baseline, current, report, owner) },
            { ManifestTools.recordBaseline(current, baseline, allowBreaking = false, recordReport, owner) },
            { ManifestTools.recordBaseline(current, baseline, allowBreaking = true, recordReport, owner) },
            {
                ManifestTools.recordBaseline(
                    current,
                    baseline,
                    allowBreaking = false,
                    recordReport,
                    owner,
                    discardHistory = true,
                )
            },
        ).forEach { run ->
            assertThrows<IllegalStateException> { run() }.message.assert().contains(
                "eventTombstones of shop.cart.ItemAdded, revision 1: count, payment.kind (a type id), summary (computed)",
                "storedCommands of shop.cart.AddItem: note, payment.anyOf[kind=\"card\"].number (of a subtype)",
                "@JsonIgnoreProperties",
                "Delete eventTombstones",
                "keep the entry as {}",
                "-Pwow.manifest.allowBreaking -Pwow.manifest.discardHistory",
            )
        }

        // Both flags drop the old members, keep once-scheduled storedCommands as {}, and still compare the rest!
        val warnings = mutableListOf<String>()
        ManifestTools.recordBaseline(
            current,
            baseline,
            allowBreaking = true,
            recordReport,
            owner,
            discardHistory = true,
            warn = { warnings += it },
        )
        warnings.joinToString(
            "\n"
        ).assert().contains("eventTombstones of shop.cart.ItemAdded", "storedCommands of shop.cart.AddItem")
        recordReport.readText().assert().contains("dropped legacy eventTombstones of shop.cart.ItemAdded")
        Baseline.read(baseline).let { recorded ->
            recorded.legacy.assert().isNull()
            recorded.storedCommands.assert().isEqualTo(setOf("shop.cart.AddItem"))
        }
        baseline.readText().assert()
            .doesNotContain(Baseline.LEGACY_EVENT_TOMBSTONES)
            .contains("\"storedCommands\" : {\n    \"shop.cart.AddItem\" : { }")
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    fun `dropping legacy members with both flags still refuses pinned event-read violations`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val recordReport = File(directory, "build/report/baseline.txt")
        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "count" to int32, required = listOf("productId")) +
                (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(v1, 10).write(baseline)
        baseline.writeText(
            baseline.readText().trimEnd().removeSuffix("}") +
                """, "eventTombstones": { "shop.cart.ItemAdded": { "revision": 1, "fields": { "old": { "type": "string" } } } } }""",
        )
        // Current also drops `count` without @JsonIgnoreProperties -> pinned refusal MUST still fail!
        val v2 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(v2, current)

        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(
                current,
                baseline,
                allowBreaking = true,
                recordReport,
                owner,
                discardHistory = true,
            )
        }.message.assert().contains("which no version and no flag allows", "events[ItemAdded].schema.count")
    }

    @Test
    fun `ten additive releases at one revision leave lostNames absent`(@TempDir directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        val props = linkedMapOf<String, Any?>("productId" to STRING)
        repeat(10) { step ->
            if (step > 0) props["extra$step"] = nullableString
            val manifest = BASELINE.def(
                "shop.ItemAdded",
                mapOf(
                    "type" to "object",
                    "properties" to props.toMap(),
                    "required" to listOf("productId"),
                    CLASS_KEYWORD to "shop.ItemAdded",
                ),
            ).copyWith(service = ServiceInfo("shop-service", "10.$step.0"))
            ManifestJson.write(manifest, current)
            ManifestTools.recordBaseline(current, baseline, allowBreaking = true, recordReport, owner)
            ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
            baseline.readText().assert().doesNotContain(Baseline.LOST_NAMES, Baseline.LEGACY_EVENT_TOMBSTONES)
        }
    }

    @Test
    fun `type id of a polymorphic type that became a plain class is kept in lostNames and refused back`(
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        // Release 1: nullable one-subtype Card(kind = "card", holder, number).
        build.write(Member.EVENT.manifest(GrowNullableFieldOneHolder::class.java, "10.1.0"))
        build.record()
        // Release 2: becomes plain class GrowPlainHolderCard(holder) with @JsonIgnoreProperties("number"); `kind` was type id.
        build.write(Member.EVENT.manifest(GrowNullablePlainLessHolder::class.java, "11.0.0"))
        build.record()
        build.lostNames().classes.assert()
            .isEqualTo(mapOf(GrowPlainHolderCard::class.java.name to setOf("kind")))
        build.check().assert().isZero()

        // Release 3: adding `kind` back on the plain class fails as UNREADABLE (pinned)!
        build.write(Member.EVENT.manifest(PlainCardWithKindHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { build.check() }.message.assert()
            .contains("${Member.EVENT.path}.schema.payment.kind", "'kind' of")
        assertThrows<IllegalStateException> { build.record(discardHistory = true) }.message.assert()
            .contains("which no version and no flag allows")
    }

    @Test
    fun `nullable one-subtype giving up a field should refuse plain class re-adding it without tombstones`() {
        val before = Member.EVENT.manifest(GrowNullableFieldLessHolder::class.java, "11.0.0")
        val after = Member.EVENT.manifest(GrowNullablePlainBackHolder::class.java, "12.0.0")
        val report = ManifestCompatibility.compare(before, after)
        report.unreadable.map { it.path }.assert().contains("$CART.events[ItemAdded].schema.payment.number")
        report.unreadable.single { it.path.endsWith(".payment.number") }.pinned.assert().isTrue()
    }

    @Test
    fun `lostNames carries across class renames and stays alive when shared across events at different revisions`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        // Release 1: computed `summary` on shop.ItemAdded.
        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "summary" to (STRING + ("readOnly" to true)), required = listOf("productId")) +
                (CLASS_KEYWORD to "shop.OldEvent"),
        ).copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        ManifestJson.write(v1, current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)

        // Release 2: remove `summary` -> lostNames under shop.OldEvent.
        val v2 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + (CLASS_KEYWORD to "shop.OldEvent"),
        ).copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(v2, current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(mapOf("shop.OldEvent" to setOf("summary")))

        // Release 3: rename class shop.OldEvent -> shop.NewEvent (same shape, same rev) -> lostNames follows!
        val v3 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + (CLASS_KEYWORD to "shop.NewEvent"),
        ).copyWith(service = ServiceInfo("shop-service", "11.1.0"))
        ManifestJson.write(v3, current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(mapOf("shop.NewEvent" to setOf("summary")))
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Release 4: raise @Revision(2) -> clears lostNames.
        val v4 = v3.itemAdded { it.copyWith(revision = 2) }.copyWith(service = ServiceInfo("shop-service", "11.2.0"))
        ManifestJson.write(v4, current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
    }

    @Test
    fun `one-subtype with a previously removed subtype carries lostNames across unchanged builds and refuses returning field`(
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(Member.EVENT.manifest(GrowPairOneHolder::class.java, "10.1.0"))
        build.record()
        // Remove `bank` whole leaving only 1-subtype `card` (`anyOf[Card]` with `x-wow-type-id`).
        build.write(Member.EVENT.manifest(GrowFieldLessHolder::class.java, "11.0.0"))
        build.record(discardHistory = true)
        build.lostNames().subtypes.assert().isEqualTo(
            mapOf(GrowFieldLess::class.java.name to mapOf("bank" to setOf("iban")))
        )
        // Unchanged build over 1-subtype `anyOf[Card]` must carry `lostNames.subtypes` with zero drift!
        build.check().assert().isZero()

        // Bringing `bank` back with `iban` fails as UNREADABLE (pinned: discardHistory cannot override, single way-out)!
        build.write(Member.EVENT.manifest(GrowPairLessHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { build.check() }.message.assert()
            .contains("${Member.EVENT.path}.schema.payment.anyOf[0].iban")
        val pinnedFailure = assertThrows<IllegalStateException> {
            build.record(
                discardHistory = true
            )
        }.message.orEmpty()
        pinnedFailure.assert().contains("which no version and no flag allows")
        pinnedFailure.split("Raise the event's @Revision").size.assert().isEqualTo(2)
    }

    @Test
    fun `LostNames read should round-trip valid JSON and refuse malformed structures`(@TempDir directory: File) {
        val file = File(directory, "baseline.json")
        val lost = LostNames(
            classes = mapOf("shop.B" to setOf("z", "a"), "shop.A" to setOf("x")),
            subtypes = mapOf("shop.Pay" to mapOf("card" to setOf("number", "holder"))),
        )
        Baseline.of(BASELINE, 10, lostNames = lost).write(file)
        Baseline.read(file).lostNames.assert().isEqualTo(lost)

        val head = """{"format":1,"line":10,"generatorRevision":2,"contexts":[]"""
        mapOf(
            "non-object lostNames" to """$head,"lostNames":[]}""",
            "null lostNames" to """$head,"lostNames":null}""",
            "unexpected key" to """$head,"lostNames":{"other":{}}}""",
            "non-object classes" to """$head,"lostNames":{"classes":[]}}""",
            "null classes" to """$head,"lostNames":{"classes":null}}""",
            "non-array class names" to """$head,"lostNames":{"classes":{"a":{}}}}""",
            "blank class name" to """$head,"lostNames":{"classes":{"a":[" "]}}}""",
            "non-string class name" to """$head,"lostNames":{"classes":{"a":[1]}}}""",
            "non-object subtypes" to """$head,"lostNames":{"subtypes":[]}}""",
            "null subtypes" to """$head,"lostNames":{"subtypes":null}}""",
            "non-object subtype base" to """$head,"lostNames":{"subtypes":{"p":[]}}}""",
            "non-array subtype names" to """$head,"lostNames":{"subtypes":{"p":{"card":"x"}}}}""",
            "non-object legacy eventTombstones" to """$head,"eventTombstones":[]}""",
            "null legacy eventTombstones" to """$head,"eventTombstones":null}""",
            "non-object legacy eventTombstones entry" to """$head,"eventTombstones":{"a":1}}""",
            "non-object legacy eventTombstones fields" to """$head,"eventTombstones":{"a":{"fields":3}}}""",
            "malformed legacy eventTombstones field schema" to
                """$head,"eventTombstones":{"a":{"revision":1,"fields":{"x":{"allOf":3}}}}}""",
            "non-object legacy storedCommands fields" to """$head,"storedCommands":{"a":{"fields":3}}}""",
            "non-object legacy storedCommands defs" to """$head,"storedCommands":{"a":{"${'$'}defs":3}}}""",
        ).forEach { (kind, json) ->
            file.writeText(json)
            assertThrows<UnreadableBaselineException> { Baseline.read(file) }
                .reason.assert().describedAs(kind).isNotBlank()
        }
    }

    private fun plainCard(withKind: Boolean, withSummary: Boolean): Map<String, Any?> {
        val props = linkedMapOf<String, Any?>("holder" to STRING)
        if (withKind) props["kind"] = mapOf("const" to "card")
        if (withSummary) props["summary"] = STRING + ("readOnly" to true)
        val req = if (withKind) listOf("holder", "kind") else listOf("holder")
        return mapOf("type" to "object", "properties" to props, "required" to req, CLASS_KEYWORD to "shop.PlainCard")
    }

    private fun payUnion(
        cardClass: String? = "shop.Card",
        bankClass: String? = "shop.Bank",
        cardSummary: Boolean = false,
        bankSummary: Boolean = false,
    ): Map<String, Any?> {
        fun branch(id: String, cls: String?, extra: Boolean): Map<String, Any?> {
            val props = linkedMapOf<String, Any?>("kind" to mapOf("const" to id), "holder" to STRING)
            if (extra) props["summary"] = nullableString
            return buildMap {
                put("type", "object")
                put("properties", props)
                put("required", listOf("kind", "holder"))
                cls?.let { put(CLASS_KEYWORD, it) }
            }
        }
        return mapOf(
            "anyOf" to listOf(branch("card", cardClass, cardSummary), branch("bank", bankClass, bankSummary)),
            CLASS_KEYWORD to "shop.Pay",
        )
    }

    private fun paymentManifest(version: String, payment: Map<String, Any?>) = BASELINE.def(
        "shop.ItemAdded",
        schema("payment" to payment, required = listOf("payment")) + (CLASS_KEYWORD to "shop.ItemAdded"),
    ).copyWith(service = ServiceInfo("shop-service", version))

    @Test
    fun `plain class with matching const carries lostNames only to matching union subtype`(@TempDir directory: File) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")
        ManifestJson.write(paymentManifest("10.1.0", plainCard(withKind = true, withSummary = true)), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        ManifestJson.write(paymentManifest("11.0.0", plainCard(withKind = true, withSummary = false)), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(mapOf("shop.PlainCard" to setOf("summary")))

        // Growing into union where `bank` has `summary` passes (only `card` inherited `summary`).
        ManifestJson.write(paymentManifest("12.0.0", payUnion(bankSummary = true)), current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(mapOf("shop.Card" to setOf("summary")))

        // Returning `summary` on `card` fails as UNREADABLE.
        ManifestJson.write(paymentManifest("13.0.0", payUnion(cardSummary = true, bankSummary = true)), current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains("payment.anyOf[0].summary")
    }

    @Test
    fun `plain class without matching const carries lostNames to all subtypes including classless ones`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val report = File(directory, "report.txt")
        ManifestJson.write(paymentManifest("10.1.0", plainCard(withKind = false, withSummary = true)), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        ManifestJson.write(paymentManifest("11.0.0", plainCard(withKind = false, withSummary = false)), current)
        ManifestTools.recordBaseline(current, baseline, false, report, owner)
        ManifestJson.write(paymentManifest("12.0.0", payUnion(cardClass = null, bankClass = null)), current)
        ManifestTools.recordBaseline(current, baseline, true, report, owner, discardHistory = true)
        Baseline.read(baseline).lostNames.subtypes.assert().isEqualTo(
            mapOf("shop.Pay" to mapOf("card" to setOf("summary"), "bank" to setOf("summary"))),
        )
    }

    @Test
    fun `union without base class refuses subtype removal and returning classless subtype keeps lostNames`(
        @TempDir directory: File,
    ) {
        fun branch(id: String, extra: Pair<String, Map<String, Any?>>? = null): Map<String, Any?> {
            val props = linkedMapOf<String, Any?>("kind" to mapOf("const" to id), "holder" to STRING)
            extra?.let { props[it.first] = it.second }
            return mapOf("type" to "object", "properties" to props, "required" to listOf("kind", "holder"))
        }

        val noBaseBefore = BASELINE.def(
            "shop.ItemAdded",
            schema("payment" to mapOf("anyOf" to listOf(branch("card", "number" to STRING), branch("bank")))),
        )
        val noBaseAfter = BASELINE.def(
            "shop.ItemAdded",
            schema("payment" to mapOf("anyOf" to listOf(branch("bank"), branch("cash")))),
        )
        val report = ManifestCompatibility.compare(noBaseBefore, noBaseAfter)
        report.unreadable.map { it.description }.joinToString("\n").assert()
            .contains(
                "cannot keep lost names of removed subtype 'card' because neither the union nor its enclosing object has $CLASS_KEYWORD"
            )

        // Returning classless subtype without its previously lost field keeps lostNames under `subtypes`.
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val reportFile = File(directory, "report.txt")
        val withBase = BASELINE.def(
            "shop.ItemAdded",
            schema(
                "payment" to mapOf(
                    "anyOf" to listOf(branch("bank"), branch("cash")),
                    CLASS_KEYWORD to "shop.Pay",
                ),
            ) + (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(
            withBase,
            10,
            lostNames = LostNames(subtypes = mapOf("shop.Pay" to mapOf("card" to setOf("number")))),
        ).write(baseline)
        val cardReturns = withBase.def(
            "shop.ItemAdded",
            schema(
                "payment" to mapOf(
                    "anyOf" to listOf(branch("card"), branch("bank"), branch("cash")),
                    CLASS_KEYWORD to "shop.Pay",
                ),
            ) + (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(cardReturns, current)
        ManifestTools.recordBaseline(current, baseline, allowBreaking = true, reportFile, owner)
        Baseline.read(baseline).lostNames.subtypes.assert().isEqualTo(
            mapOf("shop.Pay" to mapOf("card" to setOf("number"))),
        )
    }

    @Test
    fun `legacy empty eventTombstones and defs-only storedCommands list clearly and alias rename preserves lostNames`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "baseline.json")
        val current = File(directory, "manifest.json")
        val reportFile = File(directory, "report.txt")
        val manifest = BASELINE.copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        ManifestJson.write(manifest, current)
        Baseline.of(manifest, 10).write(baseline)
        baseline.writeText(
            baseline.readText().trimEnd().removeSuffix("}") +
                """,
  "eventTombstones" : { "shop.cart.ItemAdded" : { "fields" : {} } },
  "storedCommands" : { "shop.cart.AddItem" : { "${'$'}defs" : {} } }
}""",
        )
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, reportFile, owner)
        }.message.assert().contains(
            "eventTombstones of shop.cart.ItemAdded: (no fields)",
            "storedCommands of shop.cart.AddItem: (legacy \$defs)",
        )

        // Event renamed with @Alias keeps its lostNames across uncompared generator-revision pruning.
        val aliasDir = File(directory, "alias")
        val aliasBaseline = File(aliasDir, "baseline.json")
        val aliasCurrent = File(aliasDir, "manifest.json")
        val aliasReport = File(aliasDir, "report.txt")
        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + (CLASS_KEYWORD to "shop.ItemAdded"),
        ).copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        Baseline.of(
            v1,
            10,
            generatorRevision = 99,
            lostNames = LostNames(classes = mapOf("shop.ItemAdded" to setOf("summary"))),
        ).write(aliasBaseline)
        val v2 = v1.itemAdded { it.copyWith(name = "LineAdded", aliases = listOf("ItemAdded")) }
            .copyWith(service = ServiceInfo("shop-service", "11.0.0"))
        ManifestJson.write(v2, aliasCurrent)
        ManifestTools.recordBaseline(aliasCurrent, aliasBaseline, allowBreaking = true, aliasReport, owner)
        Baseline.read(aliasBaseline).lostNames.classes.assert().isEqualTo(mapOf("shop.ItemAdded" to setOf("summary")))
        ManifestTools.checkCompatibility(aliasBaseline, aliasCurrent, aliasReport, owner).assert().isZero()
    }
}

private data class PlainCardWithKind(val holder: String, val kind: Int? = null)

private data class PlainCardWithKindHolder(val payment: PlainCardWithKind?)
