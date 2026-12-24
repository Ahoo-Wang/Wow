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
import me.ahoo.wow.manifest.tools.compat.EventTombstone
import me.ahoo.wow.manifest.tools.compat.EventTombstones
import me.ahoo.wow.manifest.tools.compat.UnreadableBaselineException
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Per-event removed-field tombstones in [Baseline] (#8486): removing a field its class gives up at the same revision breaks
 * only readers, so a major or `-Pwow.manifest.allowBreaking` records it, and the baseline remembers the field's last schema at that
 * revision. Re-adding the same name at that revision with an incompatible shape is [ChangeKind.UNREADABLE] on every
 * line and version; raising `@Revision` clears the event's tombstones.
 */
class EventTombstonesTest {
    private val owner = "project ':shop-server'"
    private val eventPath = "$CART.events[ItemAdded]"
    private val int32 = mapOf("type" to "integer", "format" to "int32")
    private val int64 = mapOf("type" to "integer", "format" to "int64")
    private val nullableString = mapOf("type" to listOf("string", "null"))
    private val nullableInt32 = mapOf("type" to listOf("integer", "null"), "format" to "int32")
    private val nullableInt64 = mapOf("type" to listOf("integer", "null"), "format" to "int64")

    /** That a class gives [names] up, as it has to say of each field it loses at one revision (#10338). */
    private fun givenUp(vararg names: String) = mapOf("x-wow-given-up" to names.toList())

    /** A baseline of [manifest] that keeps `count`, an `int32`, as lost, recorded by a Wow before #10338: no class gives it up. */
    private fun countLost(manifest: Manifest): Baseline {
        val tombstone = EventTombstone(1, mapOf("count" to int32))
        return Baseline.of(manifest, 10, eventTombstones = mapOf("shop.cart.ItemAdded" to tombstone))
    }

    private fun writeCurrent(manifest: Manifest, version: String, file: File) {
        ManifestJson.write(manifest.copyWith(service = ServiceInfo("shop-service", version)), file)
    }

    @Test
    fun `re-adding a removed event field with an incompatible type at the same revision should fail as UNREADABLE`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        // Release 1 (line 10): ItemAdded(rev 1) holds productId and count: Int.
        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "count" to int32, required = listOf("productId"))
        )
        writeCurrent(v1, "10.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        baseline.readText().assert().doesNotContain(Baseline.EVENT_TOMBSTONES)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Release 2 (major 11): count is given up at rev 1 (breaks readers only); baseline records a tombstone.
        val v2 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + givenUp("count")
        )
        writeCurrent(v2, "11.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        baseline.readText().assert().contains(Baseline.EVENT_TOMBSTONES, "\"shop.cart.ItemAdded\"")
        Baseline.read(baseline).eventTombstones.assert().containsKey("shop.cart.ItemAdded")
        // Unchanged build passes the gate with the tombstone preserved.
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Release 3 (same rev 1): re-adding optional count: String? fails as UNREADABLE on every line and version.
        val v3Incompatible = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "count" to nullableString, required = listOf("productId")),
        )
        listOf("11.1.0", "12.0.0", "12.0.0-SNAPSHOT").forEach { version ->
            writeCurrent(v3Incompatible, version, current)
            assertThrows<IllegalStateException> {
                ManifestTools.checkCompatibility(baseline, current, report, owner)
            }.message.assert().describedAs("gate at $version").contains(
                "leave the service's own stored history unreadable, which no version allows",
                "$eventPath.schema.count",
                "type narrowed from [integer] to [null, string]",
                "field 'count' was previously removed from ItemAdded at revision 1",
                "Raise the event's @Revision, with its @Upgrade from revision 1, or use a new field name",
            )
            // Misleading ADDITIVE optional field added must not sit beside the UNREADABLE failure.
            report.readText().assert().doesNotContain("ADDITIVE $eventPath.schema.count: optional field added")
            // allowBreaking alone cannot record an UNREADABLE tombstone violation.
            assertThrows<IllegalStateException> {
                ManifestTools.recordBaseline(current, baseline, allowBreaking = true, recordReport, owner)
            }.message.assert().contains("leave the service's own stored history unreadable")
        }

        // Using a new field name at rev 1 is additive and keeps the tombstone for count.
        val v3NewName = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "countText" to nullableString, required = listOf("productId")) + givenUp("count"),
        )
        writeCurrent(v3NewName, "11.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).eventTombstones["shop.cart.ItemAdded"]?.fields?.keys.assert().containsExactly("count")
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Raising @Revision to 2 allows the incompatible shape (with @Upgrade) and clears the tombstone.
        val v4Revised = v3Incompatible.itemAdded { it.copyWith(revision = 2) }
        writeCurrent(v4Revised, "12.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).eventTombstones.assert().isEmpty()
        baseline.readText().assert().doesNotContain(Baseline.EVENT_TOMBSTONES)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    fun `discardHistory should allow recording a tombstoned incompatible re-add and clear its tombstone`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        val v2 = BASELINE.def("shop.ItemAdded", schema("productId" to STRING, required = listOf("productId")))
        val v3 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "count" to nullableString, required = listOf("productId"))
        )

        countLost(v2).write(baseline)
        writeCurrent(v3, "10.2.0", current)
        ManifestTools.recordBaseline(
            current,
            baseline,
            allowBreaking = false,
            recordReport,
            owner,
            discardHistory = true
        )
        Baseline.read(baseline).eventTombstones.assert().isEmpty()
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    fun `re-adding a removed event field with a compatible wider type should pass and clear the tombstone`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        val v2 = BASELINE.def("shop.ItemAdded", schema("productId" to STRING, required = listOf("productId")))
        val v3Compatible = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "count" to nullableInt64, required = listOf("productId"))
        )

        countLost(v2).write(baseline)
        writeCurrent(v3Compatible, "11.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).eventTombstones.assert().isEmpty()
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    fun `narrowing range, nullability, enum or parsed class against a tombstone should fail as UNREADABLE`() {
        val offsetTime = mapOf("type" to "string", "format" to "date-time", "x-wow-class" to "java.time.OffsetDateTime")
        val localTime = mapOf("type" to "string", "x-wow-class" to "java.time.LocalDateTime")
        val enumAB = mapOf("type" to "string", "enum" to listOf("A", "B"))
        val enumA = mapOf("type" to "string", "enum" to listOf("A"))
        val tombstone = EventTombstone(
            revision = 1,
            fields = mapOf(
                "qty" to int64,
                "note" to nullableString,
                "kind" to enumAB,
                "at" to offsetTime,
            ),
        )
        val without = BASELINE.def("shop.ItemAdded", schema("productId" to STRING, required = listOf("productId")))
        val readded = BASELINE.def(
            "shop.ItemAdded",
            schema(
                "productId" to STRING,
                "qty" to nullableInt32,
                "note" to STRING,
                "kind" to enumA,
                "at" to localTime,
                required = listOf("productId"),
            ),
        )
        val report = ManifestCompatibility.compare(
            without,
            readded,
            emptyList(),
            "baseline",
            "current",
            mapOf("shop.cart.ItemAdded" to tombstone),
        )
        report.unreadable.map { it.path }.assert().containsExactlyInAnyOrder(
            "$eventPath.schema.qty",
            "$eventPath.schema.note",
            "$eventPath.schema.kind",
            "$eventPath.schema.at",
        )
    }

    @Test
    fun `readOnly properties should be tombstoned when removed and should not clear tombstones when re-added`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val recordReport = File(directory, "build/report/baseline.txt")

        // Release 1: computed (readOnly) String property written into stored event JSON.
        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema(
                "productId" to STRING,
                "summary" to (STRING + ("readOnly" to true)),
                required = listOf("productId"),
            ),
        )
        writeCurrent(v1, "10.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)

        // Release 2: removed -> tombstoned.
        val v2 = BASELINE.def("shop.ItemAdded", schema("productId" to STRING, required = listOf("productId")))
        writeCurrent(v2, "11.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).eventTombstones["shop.cart.ItemAdded"]?.fields?.keys.assert().containsExactly("summary")

        // Release 3: re-added as a readOnly Int (never read back) -> allowed, and tombstone stays!
        val v3ReadOnly = BASELINE.def(
            "shop.ItemAdded",
            schema(
                "productId" to STRING,
                "summary" to (nullableInt32 + ("readOnly" to true)),
                required = listOf("productId"),
            ),
        )
        writeCurrent(v3ReadOnly, "11.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).eventTombstones["shop.cart.ItemAdded"]?.fields?.keys.assert().containsExactly("summary")

        // Release 4: made a real stored field (readOnly dropped) -> caught against the original String tombstone!
        val v4RealField = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "summary" to nullableInt32, required = listOf("productId")),
        )
        writeCurrent(v4RealField, "11.2.0", current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, allowBreaking = true, recordReport, owner)
        }.message.assert().contains("$eventPath.schema.summary", "previously removed from ItemAdded at revision 1")
    }

    @Test
    @Suppress("LongMethod")
    fun `nested objects, arrays, maps, tuples and recursive types should preserve tombstones`(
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
                ),
            )
            .def("shop.Line", schema("sku" to STRING, "price" to int32, required = listOf("sku")))
            .def(
                "shop.Node",
                schema("v" to int32, "next" to mapOf("anyOf" to listOf(mapOf("type" to "null"), nodeRef))),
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
                ),
            )
            .def("shop.Line", schema("sku" to STRING, required = listOf("sku")) + givenUp("price"))
        writeCurrent(v2, "11.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).eventTombstones.getValue("shop.cart.ItemAdded").fields.keys.assert()
            .containsExactlyInAnyOrder("line.price", "tags[].code", "counts{}.weight", "pair[0].x")

        val v3 = v2
            .def("shop.Line", schema("sku" to STRING, "price" to nullableString, required = listOf("sku")))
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
                ),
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
    @Suppress("LongMethod")
    fun `removed object fields should snapshot defs, disambiguate collisions and preserve partial sub-field tombstones`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val addressRef = mapOf("\$ref" to Manifest.schemaRef("shop.Address"))
        val moneyRef = mapOf("\$ref" to Manifest.schemaRef("shop.Money"))
        val v1 = BASELINE
            .def(
                "shop.ItemAdded",
                schema(
                    "productId" to STRING,
                    "address" to addressRef,
                    "moneyA" to moneyRef,
                    "moneyB" to moneyRef,
                    required = listOf("productId"),
                ),
            )
            .def("shop.Address", schema("city" to STRING, required = listOf("city")))
            .def("shop.Money", schema("amount" to int32, required = listOf("amount")))

        // Each release loses a field no class gives up, and one is partly held again: recorded by a Wow before #10338.
        fun recorded(last: Baseline, next: Manifest) =
            Baseline.of(next, 10, eventTombstones = EventTombstones.next(last, next))

        val v2 = v1
            .copyWith(defs = v1.defs - "shop.Address")
            .def("shop.ItemAdded", schema("productId" to STRING, "moneyB" to moneyRef, required = listOf("productId")))
        val second = recorded(Baseline.of(v1, 10), v2)
        second.eventTombstones.getValue("shop.cart.ItemAdded").defs.keys.assert()
            .containsExactlyInAnyOrder("shop.Address", "shop.Money")

        // Release 2.5: shop.Money widens to int64 while moneyB is still present.
        val v2b = v2.def("shop.Money", schema("amount" to int64, required = listOf("amount")))

        val addrV2 = mapOf(
            "anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to Manifest.schemaRef("shop.AddressV2"))),
        )
        // Release 3: remove moneyB (whose shop.Money is now int64, colliding with moneyA's int32 shop.Money -> #2!)
        // and re-add address partially as {zip: String?} (without city) -> address.city tombstone is preserved!
        val v3 = v2b
            .def("shop.AddressV2", schema("zip" to nullableString))
            .def("shop.ItemAdded", schema("productId" to STRING, "address" to addrV2, required = listOf("productId")))
        val third = recorded(recorded(second, v2b), v3).also { it.write(baseline) }
        val t3 = third.eventTombstones.getValue("shop.cart.ItemAdded")
        t3.fields.keys.assert().containsExactlyInAnyOrder("address.city", "moneyA", "moneyB")
        t3.defs.keys.assert().containsExactlyInAnyOrder("shop.Money", "shop.Money#2")

        val v4 = v3
            .def("shop.AddressV2", schema("zip" to nullableString, "city" to nullableInt32))
            .def(
                "shop.ItemAdded",
                schema(
                    "productId" to STRING,
                    "address" to addrV2,
                    "moneyA" to nullableString,
                    "moneyB" to nullableInt32,
                    required = listOf("productId"),
                ),
            )
        writeCurrent(v4, "11.0.0", current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains(
            "$eventPath.schema.address.city",
            "$eventPath.schema.moneyA",
            "$eventPath.schema.moneyB",
        )
    }

    @Test
    fun `event rename via @Alias should carry tombstones forward and retiring should clear them`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "count" to int32, required = listOf("productId"))
        )
        val v2 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, required = listOf("productId")) + givenUp("count")
        )
        writeCurrent(v1, "10.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        writeCurrent(v2, "11.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)

        // Rename ItemAdded -> LineAdded with @Alias("ItemAdded") at the same revision.
        val renamed = v2.itemAdded { it.copyWith(name = "LineAdded", aliases = listOf("ItemAdded")) }
        writeCurrent(renamed, "12.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).eventTombstones.keys.assert().containsExactly("shop.cart.LineAdded")

        // Re-adding count as String? on LineAdded at rev 1 still fails as UNREADABLE!
        val readdedOnRenamed = renamed.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "count" to nullableString, required = listOf("productId")),
        )
        writeCurrent(readdedOnRenamed, "12.1.0", current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains("events[LineAdded].schema.count")

        // Retiring LineAdded (and its alias) clears its tombstones.
        val retired = renamed.cart { it.copyWith(events = emptyList(), retired = listOf("LineAdded", "ItemAdded")) }
        writeCurrent(retired, "12.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).eventTombstones.assert().isEmpty()
    }

    @Test
    fun `legacy baseline without eventTombstones should read cleanly and malformed tombstones should fail`(
        @TempDir directory: File,
    ) {
        val file = File(directory, "baseline.json")
        file.writeText("""{"format":1,"line":10,"generatorRevision":1,"contexts":[]}""")
        Baseline.read(file).eventTombstones.assert().isEmpty()

        // Valid Long revision within Int range decodes cleanly.
        file.writeText(
            """{"format":1,"line":10,"generatorRevision":1,"contexts":[],"eventTombstones":{"shop.cart.E":{"revision":1,"fields":{"x":{"type":"string"}}}}}""",
        )
        Baseline.read(file).eventTombstones["shop.cart.E"]?.revision.assert().isEqualTo(1)

        val malformed = mapOf(
            "non-object eventTombstones" to """{"format":1,"generatorRevision":1,"contexts":[],"eventTombstones":[]}""",
            "non-object entry" to """{"format":1,"generatorRevision":1,"contexts":[],"eventTombstones":{"a":1}}""",
            "missing revision" to """{"format":1,"generatorRevision":1,"contexts":[],"eventTombstones":{"a":{"fields":{}}}}""",
            "non-int revision" to """{"format":1,"generatorRevision":1,"contexts":[],"eventTombstones":{"a":{"revision":"1","fields":{}}}}""",
            "overflow revision" to """{"format":1,"generatorRevision":1,"contexts":[],"eventTombstones":{"a":{"revision":2147483648,"fields":{}}}}""",
            "missing fields" to """{"format":1,"generatorRevision":1,"contexts":[],"eventTombstones":{"a":{"revision":1}}}""",
            "bad field schema" to """{"format":1,"generatorRevision":1,"contexts":[],"eventTombstones":{"a":{"revision":1,"fields":{"x":"string"}}}}""",
            "non-object defs" to """{"format":1,"generatorRevision":1,"contexts":[],"eventTombstones":{"a":{"revision":1,"fields":{},"${'$'}defs":[]}}}""",
        )
        malformed.forEach { (kind, json) ->
            file.writeText(json)
            assertThrows<UnreadableBaselineException> { Baseline.read(file) }
                .reason.assert().describedAs(kind).contains(Baseline.EVENT_TOMBSTONES)
        }
    }

    @Test
    fun `EventTombstones next should carry prior tombstones without diffing schemas on generatorRevision mismatch`() {
        val v1 = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "count" to int32, required = listOf("productId"))
        )
        val v2 = BASELINE.def("shop.ItemAdded", schema("productId" to STRING, required = listOf("productId")))
        val other = SchemaIntrospector.REVISION + 1
        val oldBaseline = Baseline.of(v1, 10, generatorRevision = other)
        // Without prior tombstones, a revision change does not diff schemas across generator revisions.
        EventTombstones.next(oldBaseline, v2).assert().isEmpty()
        // But for a generator whose schemas only say less, over which a lost field is kept as over its own (#10338).
        val earlier = Baseline.of(v1, 10, generatorRevision = SchemaIntrospector.COMPARED_SINCE)
        EventTombstones.next(earlier, v2).getValue("shop.cart.ItemAdded").fields.keys.assert().containsExactly("count")
        EventTombstones.next(null, v2).assert().isEmpty()
        // With prior tombstones, a revision change carries them forward intact (#8944).
        val prior = mapOf("shop.cart.ItemAdded" to EventTombstone(1, mapOf("count" to int32)))
        val withTombstone = Baseline.of(v2, 10, generatorRevision = other, eventTombstones = prior)
        EventTombstones.next(withTombstone, v2).assert().isEqualTo(prior)
        // Raising or lowering revision clears tombstones even across a generator revision change.
        val lowered = v2.itemAdded { it.copyWith(revision = 0) }
        EventTombstones.next(withTombstone, lowered).assert().isEmpty()
    }

    @Test
    @Suppress("LongMethod")
    fun `event tombstones and defs should survive a schema generator revision upgrade and still refuse incompatible re-adds`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val moneyRef = mapOf("\$ref" to Manifest.schemaRef("shop.Money"))

        // Release 1: ItemAdded holds productId, count: Int, and money: Money.
        val v1 = BASELINE
            .def(
                "shop.ItemAdded",
                schema("productId" to STRING, "count" to int32, "money" to moneyRef, required = listOf("productId")),
            )
            .def("shop.Money", schema("amount" to int32, required = listOf("amount")))
        writeCurrent(v1, "10.1.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)

        // Release 2: remove count and money -> tombstones recorded with snapshotted shop.Money def.
        val v2 = v1
            .copyWith(defs = v1.defs - "shop.Money")
            .def(
                "shop.ItemAdded",
                schema("productId" to STRING, required = listOf("productId")) + givenUp("count", "money")
            )
        writeCurrent(v2, "11.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        val recordedBeforeUpgrade = Baseline.read(baseline)
        recordedBeforeUpgrade.eventTombstones.getValue("shop.cart.ItemAdded").let { tombstone ->
            tombstone.fields.keys.assert().containsExactlyInAnyOrder("count", "money")
            tombstone.defs.keys.assert().containsExactly("shop.Money")
        }

        // Simulate baseline recorded under an earlier schema generator revision, then re-record under current revision.
        recordedBeforeUpgrade.copy(generatorRevision = SchemaIntrospector.REVISION + 1).write(baseline)
        val warnings = mutableListOf<String>()
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner, warn = { warnings += it })
        warnings.assert().isNotEmpty()
        val afterUpgrade = Baseline.read(baseline)
        afterUpgrade.generatorRevision.assert().isEqualTo(SchemaIntrospector.REVISION)
        afterUpgrade.eventTombstones.assert().isEqualTo(recordedBeforeUpgrade.eventTombstones)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // Release 3 after generator upgrade: re-adding count or money at an incompatible type is still UNREADABLE!
        val v3Incompatible = v2.def(
            "shop.ItemAdded",
            schema(
                "productId" to STRING,
                "count" to nullableString,
                "money" to nullableString,
                required = listOf("productId"),
            ),
        )
        writeCurrent(v3Incompatible, "12.0.0", current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains(
            "leave the service's own stored history unreadable",
            "$eventPath.schema.count",
            "$eventPath.schema.money",
        )

        // Renaming via @Alias across a generator revision change carries tombstones under the new name.
        afterUpgrade.copy(generatorRevision = SchemaIntrospector.REVISION + 1).write(baseline)
        val renamed = v2.itemAdded { it.copyWith(name = "LineAdded", aliases = listOf("ItemAdded")) }
        writeCurrent(renamed, "12.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).eventTombstones.keys.assert().containsExactly("shop.cart.LineAdded")
        Baseline.read(baseline).eventTombstones.getValue("shop.cart.LineAdded").fields.keys.assert()
            .containsExactlyInAnyOrder("count", "money")

        // Raising @Revision across a generator revision change clears the event's tombstones.
        Baseline.read(baseline).copy(generatorRevision = SchemaIntrospector.REVISION + 1).write(baseline)
        val revised = renamed.itemAdded { it.copyWith(revision = 2) }
        writeCurrent(revised, "13.0.0", current)
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        Baseline.read(baseline).eventTombstones.assert().isEmpty()
    }

    @Test
    fun `a field whose schema accepts nothing on either side is not walked into`() {
        val value = schema("x" to STRING)
        val before = schema("a" to value, "b" to false)
        val after = schema("a" to false, "b" to value)
        val ref = Manifest.schemaRef("shop.E")
        EventTombstones.nextRemoved(
            ref,
            ref,
            mapOf("shop.E" to before),
            mapOf("shop.E" to after),
            emptyMap(),
            emptyMap()
        )
            .first.assert().isEmpty()
    }
}
