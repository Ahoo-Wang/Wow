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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.LostNames
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Per-event given-up names and [LostNames] in [Baseline] (#8486, #10338, #10491):
 * - a field a class gives up stays in `$defs` (`x-wow-given-up`) and cannot be used again at that revision, even at
 *   the same type, nor bypassed by any flag; raising `@Revision` clears it;
 * - a removed computed (`readOnly`) property is kept in `lostNames.classes`: re-adding it as `readOnly` passes,
 *   turning it into a real stored field fails at any type, and raising `@Revision` clears it.
 */
class EventTombstonesTest {
    private val owner = "project ':shop-server'"
    private val eventPath = "$CART.events[ItemAdded]"
    private val int32 = mapOf("type" to "integer", "format" to "int32")
    private val nullableString = mapOf("type" to listOf("string", "null"))
    private val nullableInt32 = mapOf("type" to listOf("integer", "null"), "format" to "int32")
    private val eventClass = CLASS_KEYWORD to "shop.ItemAdded"

    private fun givenUp(vararg names: String) = mapOf("x-wow-given-up" to names.toList())

    private fun writeCurrent(manifest: Manifest, version: String, file: File) {
        ManifestJson.write(manifest.copyWith(service = ServiceInfo("shop-service", version)), file)
    }

    @Test
    @Suppress("LongMethod")
    fun `re-adding a given-up event field at the same revision should fail at any type until revision is raised`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        // Release 1 (line 10): ItemAdded(rev 1) holds productId and count: Int.
        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "count" to int32, required = listOf("productId")) + eventClass,
        )
        writeCurrent(v1, "10.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        baseline.readText().assert().doesNotContain(Baseline.LOST_NAMES, Baseline.LEGACY_EVENT_TOMBSTONES)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Release 2 (major 11): count is given up at rev 1; baseline keeps it in $defs (x-wow-given-up) with no lostNames.
        val v2 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + givenUp("count") + eventClass,
        )
        writeCurrent(v2, "11.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        baseline.readText().assert().contains("\"x-wow-given-up\"").doesNotContain(Baseline.LOST_NAMES)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Release 3 (same rev 1): re-adding count (at another type OR even at its former type!) fails on every line.
        listOf(
            "incompatible" to nullableString,
            "same type" to nullableInt32,
        ).forEach { (kind, type) ->
            val v3Readded = BASELINE.def(
                "shop.ItemAdded",
                schema("productId" to STRING, "count" to type, required = listOf("productId")) + eventClass,
            )
            listOf("11.1.0", "12.0.0", "12.0.0-SNAPSHOT").forEach { version ->
                writeCurrent(v3Readded, version, current)
                assertThrows<IllegalStateException> {
                    ManifestTools.checkCompatibility(baseline, current, report, owner)
                }.message.assert().describedAs("$kind at $version").contains(
                    "which no version and no flag allows",
                    "$eventPath.schema.count",
                    "'count' of shop.ItemAdded is not read as it was",
                    "Raise the event's @Revision, with its @Upgrade from revision 1",
                )
                report.readText().assert().doesNotContain("ADDITIVE $eventPath.schema.count: optional field added")
                // Neither allowBreaking nor discardHistory bypasses a given-up name (#10338, #10491).
                assertThrows<IllegalStateException> {
                    ManifestTools.recordBaseline(
                        current,
                        baseline,
                        allowBreaking = true,
                        recordReport,
                        owner,
                        discardHistory = true,
                    )
                }.message.assert().contains("which no version and no flag allows")
            }
        }

        // Using a new field name at rev 1 is additive and keeps count given up.
        val v3NewName = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "countText" to nullableString, required = listOf("productId")) +
                givenUp("count") + eventClass,
        )
        writeCurrent(v3NewName, "11.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Raising @Revision to 2 allows the field back (with @Upgrade) and clears x-wow-given-up.
        val v4Revised = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "count" to nullableString, required = listOf("productId")) + eventClass,
        ).itemAdded { it.copyWith(revision = 2) }
        writeCurrent(v4Revised, "12.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        baseline.readText().assert().doesNotContain("\"x-wow-given-up\"", Baseline.LOST_NAMES)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    @Suppress("LongMethod")
    fun `removed readOnly properties should be kept in lostNames, allow readOnly re-add, and refuse real fields`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        // Release 1: computed (readOnly) String property written into stored event JSON.
        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema(
                "productId" to STRING,
                "summary" to (STRING + ("readOnly" to true)),
                required = listOf("productId"),
            ) + eventClass,
        )
        writeCurrent(v1, "10.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()

        // Release 2: removed -> kept in lostNames.classes under shop.ItemAdded.
        val v2 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + eventClass,
        )
        writeCurrent(v2, "11.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(mapOf("shop.ItemAdded" to setOf("summary")))
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Direct jump to Release 4 (skipping computed re-add): refused by lostNames at any type!
        val v4RealField = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "summary" to nullableInt32, required = listOf("productId")) + eventClass,
        )
        writeCurrent(v4RealField, "11.1.0", current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains("$eventPath.schema.summary", "'summary' of shop.ItemAdded")
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(
                current,
                baseline,
                allowBreaking = true,
                recordReport,
                owner,
                discardHistory = true
            )
        }.message.assert().contains("$eventPath.schema.summary")

        // Release 3: re-added as a readOnly Int (never read back) -> allowed, and drops from lostNames because $defs holds it!
        val v3ReadOnly = BASELINE.def(
            "shop.ItemAdded",
            schema(
                "productId" to STRING,
                "summary" to (nullableInt32 + ("readOnly" to true)),
                required = listOf("productId"),
            ) + eventClass,
        )
        writeCurrent(v3ReadOnly, "11.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Release 4: made a real stored field (readOnly dropped) -> still refused!
        writeCurrent(v4RealField, "11.2.0", current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, allowBreaking = true, recordReport, owner)
        }.message.assert().contains("$eventPath.schema.summary")

        // Raising @Revision to 2 clears it cleanly.
        writeCurrent(v4RealField.itemAdded { it.copyWith(revision = 2) }, "12.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    @Suppress("LongMethod")
    fun `nested objects, arrays, maps, tuples and recursive types should refuse re-adding given-up fields`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val lineRef = mapOf("\$ref" to Manifest.schemaRef("shop.Line"))
        val nodeRef = mapOf("\$ref" to Manifest.schemaRef("shop.Node"))
        val v1 = BASELINE
            .def(
                "shop.ItemAdded",
                schema(
                    "productId" to STRING,
                    "line" to lineRef,
                    "tags" to mapOf("type" to "array", "items" to schema("code" to int32)),
                    "counts" to mapOf("type" to "object", "additionalProperties" to schema("weight" to int32)),
                    "pair" to mapOf("type" to "array", "prefixItems" to listOf(schema("x" to int32))),
                    "node" to nodeRef,
                    required = listOf("productId"),
                ) + eventClass,
            )
            .def(
                "shop.Line",
                schema("sku" to STRING, "price" to int32, required = listOf("sku")) + (CLASS_KEYWORD to "shop.Line")
            )
            .def(
                "shop.Node",
                schema("v" to int32, "next" to mapOf("anyOf" to listOf(mapOf("type" to "null"), nodeRef))) +
                    (CLASS_KEYWORD to "shop.Node"),
            )
        writeCurrent(v1, "10.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)

        val v2 = v1
            .def(
                "shop.ItemAdded",
                schema(
                    "productId" to STRING,
                    "line" to lineRef,
                    "tags" to mapOf("type" to "array", "items" to schema() + givenUp("code")),
                    "counts" to mapOf("type" to "object", "additionalProperties" to schema() + givenUp("weight")),
                    "pair" to mapOf("type" to "array", "prefixItems" to listOf(schema() + givenUp("x"))),
                    "node" to nodeRef,
                    required = listOf("productId"),
                ) + eventClass,
            )
            .def(
                "shop.Line",
                schema("sku" to STRING, required = listOf("sku")) + givenUp("price") + (CLASS_KEYWORD to "shop.Line")
            )
        writeCurrent(v2, "11.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()

        val v3 = v2
            .def(
                "shop.Line",
                schema("sku" to STRING, "price" to nullableString, required = listOf("sku")) + (CLASS_KEYWORD to "shop.Line")
            )
            .def(
                "shop.ItemAdded",
                schema(
                    "productId" to STRING,
                    "line" to lineRef,
                    "tags" to mapOf("type" to "array", "items" to schema("code" to nullableString)),
                    "counts" to mapOf("type" to "object", "additionalProperties" to schema("weight" to nullableString)),
                    "pair" to mapOf("type" to "array", "prefixItems" to listOf(schema("x" to nullableString))),
                    "node" to nodeRef,
                    required = listOf("productId"),
                ) + eventClass,
            )
        writeCurrent(v3, "12.0.0", current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains(
            "$eventPath.schema.line.price",
            "$eventPath.schema.tags[].code",
            "$eventPath.schema.counts{}.weight",
            "$eventPath.schema.pair[0].x",
        )
    }

    @Test
    fun `event rename via @Alias should preserve lostNames and retiring should clear them`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "summary" to (STRING + ("readOnly" to true)), required = listOf("productId")) +
                eventClass,
        )
        val v2 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + eventClass,
        )
        writeCurrent(v1, "10.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        writeCurrent(v2, "11.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(mapOf("shop.ItemAdded" to setOf("summary")))

        // Rename ItemAdded -> LineAdded with @Alias("ItemAdded") at the same revision.
        val renamed = v2.itemAdded { it.copyWith(name = "LineAdded", aliases = listOf("ItemAdded")) }
        writeCurrent(renamed, "12.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.classes.assert().isEqualTo(mapOf("shop.ItemAdded" to setOf("summary")))

        // Re-adding summary as a real field on LineAdded at rev 1 still fails as UNREADABLE!
        val readdedOnRenamed = renamed.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "summary" to nullableString, required = listOf("productId")) + eventClass,
        )
        writeCurrent(readdedOnRenamed, "12.1.0", current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains("events[LineAdded].schema.summary")

        // Retiring LineAdded (and its alias) clears its lostNames.
        val retired = renamed.cart { it.copyWith(events = emptyList(), retired = listOf("LineAdded", "ItemAdded")) }
        writeCurrent(retired, "12.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
    }

    @Test
    fun `lostNames should survive a schema generator revision upgrade and clear when revision is raised`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "summary" to (STRING + ("readOnly" to true)), required = listOf("productId")) +
                eventClass,
        )
        val v2 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + eventClass,
        )
        writeCurrent(v1, "10.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        writeCurrent(v2, "11.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        val beforeUpgrade = Baseline.read(baseline)
        beforeUpgrade.lostNames.assert().isEqualTo(LostNames(classes = mapOf("shop.ItemAdded" to setOf("summary"))))

        // Simulate baseline recorded under an uncompared generator revision, then re-record under current revision.
        beforeUpgrade.copy(generatorRevision = SchemaIntrospector.REVISION + 1).write(baseline)
        val warnings = mutableListOf<String>()
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner, warn = { warnings += it })
        warnings.assert().isNotEmpty()
        val afterUpgrade = Baseline.read(baseline)
        afterUpgrade.generatorRevision.assert().isEqualTo(SchemaIntrospector.REVISION)
        afterUpgrade.lostNames.assert().isEqualTo(beforeUpgrade.lostNames)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Re-adding summary as a real field after generator upgrade is still UNREADABLE!
        val v3 = v2.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "summary" to nullableString, required = listOf("productId")) + eventClass,
        )
        writeCurrent(v3, "12.0.0", current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains("$eventPath.schema.summary")

        // Renaming via @Alias across a generator revision change carries lostNames.
        afterUpgrade.copy(generatorRevision = SchemaIntrospector.REVISION + 1).write(baseline)
        val renamed = v2.itemAdded { it.copyWith(name = "LineAdded", aliases = listOf("ItemAdded")) }
        writeCurrent(renamed, "12.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.assert().isEqualTo(beforeUpgrade.lostNames)

        // Raising @Revision across a generator revision change clears lostNames.
        Baseline.read(baseline).copy(generatorRevision = SchemaIntrospector.REVISION + 1).write(baseline)
        val revised = renamed.itemAdded { it.copyWith(revision = 2) }
        writeCurrent(revised, "13.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).lostNames.isEmpty().assert().isTrue()
    }
}
