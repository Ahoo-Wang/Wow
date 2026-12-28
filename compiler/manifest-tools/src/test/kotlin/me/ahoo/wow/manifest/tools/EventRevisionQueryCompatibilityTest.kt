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
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.INTEGER
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.EventFloors
import me.ahoo.wow.manifest.tools.compat.isWarned
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Raising an event's revision past 1 stays additive, and the first raise (1 -> >1) warns which body fields lose
 * filtering, sorting, grouping and metrics in the events query and which other events of the aggregate share them
 * (#10390), matching `EventsQuerySchemas`'s rule.
 */
class EventRevisionQueryCompatibilityTest {
    private val eventsQuery = QueryManifest(
        QueryRoutes.EVENTS,
        listOf(RouteManifest("POST", "/shop/cart/events/query")),
    )

    private fun Manifest.withEventsQuery(): Manifest =
        cart { it.copyWith(queries = it.queries + eventsQuery) }

    private fun Manifest.withEvents(vararg events: Pair<EventManifest, Map<String, Any?>>): Manifest {
        val defs = events.associate { (event, body) -> Manifest.schemaKey(event.schema) to body }
        return cart { it.copyWith(events = events.map { (event, _) -> event }) }
            .copyWith(defs = this.defs + defs)
    }

    private fun event(name: String, revision: Int = 1): EventManifest =
        EventManifest(name = name, revision = revision, schema = Manifest.schemaRef("shop.$name"))

    private fun revisionChange(baseline: Manifest, current: Manifest, name: String = "ItemAdded"): ManifestChange =
        ManifestCompatibility.compare(baseline, current).changes
            .single { it.path == "$CART.events[$name].revision" }

    @Test
    fun `first raise from revision 1 to 2 stays additive and names lost fields and sharing events`() {
        val added = schema("productId" to STRING, "quantity" to INTEGER, required = listOf("productId"))
        val removed = schema("productId" to STRING, "reason" to STRING, required = listOf("productId"))
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to added,
            event("ItemRemoved", revision = 1) to removed,
        )
        val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
        val report = ManifestCompatibility.compare(baseline, current)
        report.failed.assert().isFalse()
        val change = report.additive.single { it.path == "$CART.events[ItemAdded].revision" }
        change.isWarned.assert().isTrue()
        change.description.assert().contains(
            "revision raised from 1 to 2",
            "body.productId, body.quantity",
            "ItemRemoved (body.productId)",
            "projection",
            "dataset",
        ).doesNotContain("body.reason")
    }

    @Test
    fun `raising from revision 2 to 3 is not the first raise and emits no events-query warning`() {
        val added = schema("productId" to STRING, required = listOf("productId"))
        val removed = schema("productId" to STRING, required = listOf("productId"))
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 2) to added,
            event("ItemRemoved", revision = 1) to removed,
        )
        val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 3) else it }
        val report = ManifestCompatibility.compare(baseline, current)
        report.failed.assert().isFalse()
        val change = report.additive.single { it.path == "$CART.events[ItemAdded].revision" }
        change.description.assert().isEqualTo("revision raised from 2 to 3")
        change.isWarned.assert().isFalse()
    }

    @Test
    fun `jumping directly from revision 1 to 3 still warns as the first raise`() {
        val baseline = BASELINE.withEventsQuery()
        val current = baseline.itemAdded { it.copyWith(revision = 3) }
        val change = revisionChange(baseline, current)
        change.kind.assert().isEqualTo(ChangeKind.ADDITIVE)
        change.isWarned.assert().isTrue()
        change.description.assert().contains("revision raised from 1 to 3", "body.productId")
            .doesNotContain("also shared with")
    }

    @Test
    fun `containers keep presence loss while paths below free objects, open values and recursion are excluded`() {
        val price = schema("net" to INTEGER)
        val line = schema("sku" to STRING)
        val addedBody = schema(
            "price" to price,
            "tags" to mapOf("type" to "array", "items" to STRING),
            "lines" to mapOf("type" to "array", "items" to line),
            "meta" to mapOf("type" to "object", "additionalProperties" to STRING),
            "extra" to mapOf("type" to "object"),
            "anyVal" to mapOf("description" to "any"),
            "node" to mapOf("\$ref" to "#/\$defs/shop.Node"),
        )
        val otherBody = schema(
            "meta" to schema("region" to STRING),
            "extra" to schema("flag" to STRING),
            "anyVal" to schema("deep" to STRING),
            "lines" to mapOf("type" to "array", "items" to line),
            "untouched" to STRING,
        )
        val nodeDef = schema(
            "label" to STRING,
            "next" to mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/shop.Node"))),
        )
        val baseline = BASELINE.withEventsQuery()
            .def("shop.Node", nodeDef)
            .withEvents(
                event("ItemAdded", revision = 1) to addedBody,
                event("ItemTagged", revision = 1) to otherBody,
            )
        val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
        val change = revisionChange(baseline, current)
        change.kind.assert().isEqualTo(ChangeKind.ADDITIVE)
        change.isWarned.assert().isTrue()
        val expected = listOf(
            "body.anyVal", "body.extra", "body.lines", "body.lines.sku",
            "body.meta", "body.meta.*", "body.meta.region",
            "body.node", "body.node.label", "body.node.next",
            "body.price", "body.price.net", "body.tags",
            "ItemTagged (body.anyVal, body.extra, body.lines, body.lines.sku, body.meta, body.meta.region)",
        )
        expected.forEach { change.description.assert().contains(it) }
        listOf("body.extra.*", "body.extra.flag", "body.anyVal.*", "body.anyVal.deep", "body.node.next.*", "untouched")
            .forEach { change.description.assert().doesNotContain(it) }
    }

    @Test
    fun `root map omits always-stripped body wildcard and reports only depth-1 fields of siblings`() {
        val rootMap = mapOf("type" to "object", "additionalProperties" to STRING)
        val named = schema("own" to STRING, "nested" to schema("inner" to STRING))
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to rootMap,
            event("ItemRemoved", revision = 1) to named,
        )
        val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
        val change = revisionChange(baseline, current)
        change.isWarned.assert().isTrue()
        change.description.assert()
            .contains("body.nested, body.own", "ItemRemoved (body.nested, body.own)")
            .doesNotContain("body.*", "body.nested.inner")

        // A solo root-map event loses nothing new because system events already strip root-map keys at revision 1.
        val soloBaseline = BASELINE.withEventsQuery().withEvents(event("ItemAdded", revision = 1) to rootMap)
        val soloCurrent = soloBaseline.itemAdded { it.copyWith(revision = 2) }
        val soloChange = revisionChange(soloBaseline, soloCurrent)
        soloChange.description.assert().isEqualTo("revision raised from 1 to 2")
        soloChange.isWarned.assert().isFalse()
    }

    @Test
    fun `sibling map keys stripped by RevisionStableAdapter name matching are reported, and mirrored baseline rev 2 is skipped`() {
        // Class vs map: ItemAdded{m: {region}} strips ItemTagged's m.* (bodyNames = [m]).
        val classVsMap = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("m" to schema("region" to STRING)),
            event("ItemTagged", revision = 1) to schema("m" to mapOf("type" to "object", "additionalProperties" to STRING)),
        )
        revisionChange(
            classVsMap,
            classVsMap.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it },
        ).description.assert().contains(
            "body.m, body.m.*, body.m.region",
            "ItemTagged (body.m, body.m.*, body.m.region)",
        )

        // Scalar vs map: ItemAdded{m: string} also strips ItemTagged's m.*.
        val scalarVsMap = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("m" to STRING),
            event("ItemTagged", revision = 1) to schema("m" to mapOf("type" to "object", "additionalProperties" to STRING)),
        )
        revisionChange(
            scalarVsMap,
            scalarVsMap.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it },
        ).description.assert().contains("body.m, body.m.*", "ItemTagged (body.m, body.m.*)")

        // Class vs map-of-class: ItemAdded{m: {a}} strips ItemTagged's m, m.*, and m.*.a.
        val classVsMapOfClass = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("m" to schema("a" to STRING)),
            event("ItemTagged", revision = 1) to schema(
                "m" to mapOf("type" to "object", "additionalProperties" to schema("a" to STRING, "b" to STRING)),
            ),
        )
        revisionChange(
            classVsMapOfClass,
            classVsMapOfClass.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it },
        ).description.assert()
            .contains(
                "body.m, body.m.*, body.m.*.a, body.m.a",
                "ItemTagged (body.m, body.m.*, body.m.*.a, body.m.a)",
            )
            .doesNotContain("body.m.*.b")

        // Mirror: baseline rev-2 event with m: {region} already stripped m and m.* in baseline.
        val mirror = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("m" to mapOf("type" to "object", "additionalProperties" to STRING)),
            event("ItemAdjusted", revision = 2) to schema("m" to schema("region" to STRING)),
        )
        val mirrorChange = revisionChange(
            mirror,
            mirror.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it },
        )
        mirrorChange.description.assert().isEqualTo("revision raised from 1 to 2")
        mirrorChange.isWarned.assert().isFalse()
    }

    @Test
    fun `confidential fields and their ancestors are excluded while plain siblings and display fields stay`() {
        val confidential = STRING + ("x-wow-sensitive" to mapOf("level" to "confidential"))
        val display = STRING + ("x-wow-sensitive" to mapOf("level" to "display"))
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema(
                "phone" to confidential,
                "email" to display,
                "contact" to schema("secret" to confidential, "city" to STRING),
                "productId" to STRING,
            ),
            event("ItemUpdated", revision = 1) to schema("phone" to STRING, "email" to STRING),
        )
        val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
        val change = revisionChange(baseline, current)
        change.isWarned.assert().isTrue()
        change.description.assert()
            .contains("body.contact.city, body.email, body.productId", "ItemUpdated (body.email)")
            .doesNotContain("body.phone", "body.contact,", "body.contact.secret")
    }

    @Test
    fun `fields first added by the raise are not reported unless a sibling declared them in baseline`() {
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("productId" to STRING, "oldField" to STRING),
            event("ItemPriced", revision = 1) to schema("currency" to STRING),
        )
        // Adds brandNew (nowhere in baseline), adds currency (shared with baseline ItemPriced), removes oldField,
        // and retypes productId.
        val current = baseline
            .def("shop.ItemAdded", schema("productId" to INTEGER, "currency" to STRING, "brandNew" to STRING))
            .itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
        val change = revisionChange(baseline, current)
        change.kind.assert().isEqualTo(ChangeKind.ADDITIVE)
        change.isWarned.assert().isTrue()
        change.description.assert()
            .contains("body.currency, body.productId", "ItemPriced (body.currency)")
            .doesNotContain("body.brandNew", "body.oldField")
    }

    @Test
    fun `self-referencing event body stops at the first recursive reference like ManifestSchemaReader`() {
        val recursiveBody = schema(
            "label" to STRING,
            "children" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/shop.NodeAdded")),
        )
        val sibling = schema(
            "children" to mapOf("type" to "array", "items" to schema("other" to STRING)),
        )
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("NodeAdded", revision = 1) to recursiveBody,
            event("NodeLinked", revision = 1) to sibling,
        )
        val current = baseline.itemAdded { if (it.name == "NodeAdded") it.copyWith(revision = 2) else it }
        val change = revisionChange(baseline, current, name = "NodeAdded")
        change.isWarned.assert().isTrue()
        change.description.assert()
            .contains("body.children, body.label", "NodeLinked (body.children)")
            .doesNotContain("body.children.label", "body.children.children", "body.children.other")
    }

    @Test
    fun `open map with baseline rev-2 scalar map emits no warning when nothing is newly lost`() {
        val scalarMap = schema("meta" to mapOf("type" to "object", "additionalProperties" to STRING))
        val openMap = schema("meta" to mapOf("type" to "object", "additionalProperties" to true))
        val deepOther = schema("meta" to schema("region" to schema("code" to STRING)))
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to openMap,
            event("ItemAdjusted", revision = 2) to scalarMap,
            event("ItemTagged", revision = 1) to deepOther,
        )
        val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
        val change = revisionChange(baseline, current)
        change.description.assert().isEqualTo("revision raised from 1 to 2")
        change.isWarned.assert().isFalse()
    }

    @Test
    fun `free object body root, empty body, undescribed schema, writeOnly and non-segment names emit no lost fields`() {
        val freeRoot = mapOf("type" to "object")
        val emptyClosed = schema()
        val writeOnlyAndBadSegment = schema(
            "secret" to (STRING + ("writeOnly" to true)),
            "bad.name" to STRING,
        )
        val other = schema("secret" to STRING, "own" to STRING)
        listOf(
            "free root" to freeRoot,
            "empty closed" to emptyClosed,
            "writeOnly and invalid segment" to writeOnlyAndBadSegment,
        ).forEach { (label, body) ->
            val baseline = BASELINE.withEventsQuery().withEvents(
                event("ItemAdded", revision = 1) to body,
                event("ItemRemoved", revision = 1) to other,
            )
            val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
            val change = revisionChange(baseline, current)
            change.description.assert().describedAs(label).isEqualTo("revision raised from 1 to 2")
            change.isWarned.assert().describedAs(label).isFalse()
        }
        val undescribedBaseline = BASELINE.withEventsQuery().cart {
            it.copyWith(
                events = listOf(EventManifest("ItemAdded", revision = 1, schema = Manifest.schemaRef("shop.Missing"))),
            )
        }
        val undescribedCurrent = undescribedBaseline.itemAdded { it.copyWith(revision = 2) }
        val undescribedChange = revisionChange(undescribedBaseline, undescribedCurrent)
        undescribedChange.description.assert().isEqualTo("revision raised from 1 to 2")
        undescribedChange.isWarned.assert().isFalse()
    }

    @Test
    fun `fields already disabled by another revision greater than 1 event in baseline are not reported as newly lost`() {
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("productId" to STRING, "quantity" to INTEGER),
            event("ItemAdjusted", revision = 2) to schema("productId" to STRING),
            event("ItemRemoved", revision = 1) to schema("productId" to STRING, "quantity" to INTEGER),
        )
        val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
        val change = revisionChange(baseline, current)
        change.isWarned.assert().isTrue()
        change.description.assert()
            .contains("body.quantity", "ItemRemoved (body.quantity)")
            .doesNotContain("body.productId", "ItemAdjusted")

        val allDisabledBaseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("productId" to STRING),
            event("ItemAdjusted", revision = 2) to schema("productId" to STRING),
        )
        val allDisabledCurrent = allDisabledBaseline.itemAdded {
            if (it.name == "ItemAdded") it.copyWith(revision = 2) else it
        }
        val allDisabledChange = revisionChange(allDisabledBaseline, allDisabledCurrent)
        allDisabledChange.description.assert().isEqualTo("revision raised from 1 to 2")
        allDisabledChange.isWarned.assert().isFalse()
    }

    @Test
    fun `writeOnly on another event suppresses the shared field across the aggregate`() {
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema(
                "productId" to STRING,
                "token" to STRING,
                "nestedSecret" to schema("pin" to STRING, "ok" to STRING),
            ),
            event("ItemRemoved", revision = 1) to schema(
                "token" to (STRING + ("writeOnly" to true)),
                "nestedSecret" to mapOf(
                    "type" to "array",
                    "items" to schema("pin" to (STRING + ("writeOnly" to true))),
                ),
            ),
        )
        val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
        val change = revisionChange(baseline, current)
        change.isWarned.assert().isTrue()
        change.description.assert()
            .contains("body.nestedSecret.ok", "body.productId")
            .doesNotContain("body.token", "body.nestedSecret.pin")
    }

    @Test
    fun `published stream consumer note and events-query warning compose cleanly`() {
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("productId" to STRING),
            event("ItemRemoved", revision = 1) to schema("productId" to STRING),
        )
        val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
        val floors = EventFloors(emptyMap(), mapOf("shop.cart.ItemAdded" to 1))
        val report = ManifestCompatibility.compare(
            baseline,
            current,
            emptyList(),
            "baseline",
            "current",
            floors = floors,
        )
        val change = report.additive.single { it.path == "$CART.events[ItemAdded].revision" }
        change.isWarned.assert().isTrue()
        change.description.assert().contains(
            "revision raised from 1 to 2. A typed consumer on the JVM with this api reads its records from revision 1 on. " +
                "A consumer generated from the Manifest reads revision 2 alone. ",
            "body.productId",
            "ItemRemoved (body.productId)",
        )
    }

    @Test
    fun `BaselineGate prints the warning on stale check and warns when recording the new baseline`(
        @TempDir directory: File,
    ) {
        val baselineManifest = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("productId" to STRING),
            event("ItemRemoved", revision = 1) to schema("productId" to STRING),
        )
        val currentManifest = baselineManifest.itemAdded {
            if (it.name == "ItemAdded") it.copyWith(revision = 2) else it
        }
        val baselineFile = File(directory, "manifest/baseline.json")
        val currentFile = File(directory, "build/manifest.json")
        val reportFile = File(directory, "build/report.txt")
        Baseline.of(baselineManifest, 10).write(baselineFile)
        ManifestJson.write(currentManifest, currentFile)

        val staleMessage = assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baselineFile, currentFile, reportFile, "shop-server")
        }.message
        staleMessage.assert().contains(
            "Warnings:",
            "$CART.events[ItemAdded].revision",
            "body.productId",
            "ItemRemoved (body.productId)",
        )
        reportFile.readText().assert().contains(
            "ADDITIVE $CART.events[ItemAdded].revision: revision raised from 1 to 2.",
            "body.productId",
            "ItemRemoved (body.productId)",
        )

        val warnings = mutableListOf<String>()
        ManifestTools.recordBaseline(
            currentFile,
            baselineFile,
            allowBreaking = false,
            reportFile,
            "shop-server",
            warn = { warnings += it },
        )
        warnings.assert().hasSize(1)
        warnings.single().assert().contains(
            "$CART.events[ItemAdded].revision",
            "body.productId",
            "ItemRemoved (body.productId)",
        )
        ManifestTools.checkCompatibility(baselineFile, currentFile, reportFile, "shop-server").assert().isZero()
    }

    @Test
    fun `valid allOf, oneOf unions, prefixItems tuples and open additionalProperties are walked accurately`() {
        val composed = mapOf(
            "allOf" to listOf(
                mapOf("\$ref" to "#/\$defs/shop.RefPart"),
                schema("common" to STRING, "detail" to mapOf("type" to "object", "additionalProperties" to true)),
            ),
            "properties" to mapOf(
                "payment" to mapOf("oneOf" to listOf(schema("card" to STRING), schema("bank" to STRING))),
                "tuple" to mapOf("type" to "array", "prefixItems" to listOf(STRING, schema("code" to STRING))),
                "objectTuple" to mapOf(
                    "type" to "array",
                    "prefixItems" to listOf(schema("id" to STRING), schema("code" to STRING)),
                ),
                "untypedArray" to mapOf("type" to "array"),
                "onlyNull" to mapOf("anyOf" to listOf(mapOf("type" to "null"))),
                "constTag" to mapOf("const" to "V"),
            ),
        )
        val other = schema(
            "common" to STRING,
            "payment" to schema("card" to STRING),
            "detail" to schema("shallow" to STRING, "nested" to schema("deep" to STRING)),
        )
        val baseline = BASELINE.withEventsQuery()
            .def("shop.RefPart", schema("fromRef" to STRING) + ("additionalProperties" to false))
            .withEvents(
                event("ItemAdded", revision = 1) to composed,
                event("ItemPaid", revision = 1) to other,
            )
        val current = baseline.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it }
        val change = revisionChange(baseline, current)
        change.isWarned.assert().isTrue()
        val expected = listOf(
            "body.common", "body.constTag", "body.detail", "body.detail.*", "body.detail.shallow",
            "body.fromRef", "body.objectTuple", "body.objectTuple.code", "body.objectTuple.id",
            "body.onlyNull", "body.payment", "body.payment.bank", "body.payment.card",
            "body.tuple", "body.untypedArray",
            "ItemPaid (body.common, body.detail, body.detail.nested, body.detail.shallow, body.payment, body.payment.card)",
        )
        expected.forEach { change.description.assert().contains(it) }
        listOf("body.detail.nested.deep", "body.tuple.code", "body.untypedArray.*").forEach {
            change.description.assert().doesNotContain(it)
        }
    }

    @Test
    fun `aggregates without events query on both sides and uncompared schemas emit no events-query warning`() {
        val withoutQuery = BASELINE
        val withQuery = BASELINE.withEventsQuery()
        revisionChange(withoutQuery, withoutQuery.itemAdded { it.copyWith(revision = 2) })
            .description.assert().isEqualTo("revision raised from 1 to 2")
        revisionChange(withoutQuery, withQuery.itemAdded { it.copyWith(revision = 2) })
            .description.assert().isEqualTo("revision raised from 1 to 2")
        revisionChange(withQuery, withoutQuery.itemAdded { it.copyWith(revision = 2) })
            .description.assert().isEqualTo("revision raised from 1 to 2")
        val uncompared = ManifestCompatibility.compare(
            withQuery,
            withQuery.itemAdded { it.copyWith(revision = 2) },
            emptyList(),
            "baseline",
            "current",
            schemas = false,
        ).changes.single { it.path == "$CART.events[ItemAdded].revision" }
        uncompared.description.assert().isEqualTo("revision raised from 1 to 2")
        uncompared.isWarned.assert().isFalse()
    }

    @Test
    fun `nested additionalProperties object and renamed event do not misreport self`() {
        val nestedMap = schema(
            "meta" to mapOf("type" to "object", "additionalProperties" to schema("code" to STRING)),
        )
        val other = schema(
            "meta" to mapOf("type" to "object", "additionalProperties" to schema("code" to STRING)),
        )
        val baseline = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to nestedMap,
            event("ItemTagged", revision = 1) to other,
        )
        val current = baseline.itemAdded {
            if (it.name == "ItemAdded") {
                it.copyWith(name = "ItemPut", aliases = listOf("ItemAdded"), revision = 2)
            } else {
                it
            }
        }
        val change = revisionChange(baseline, current, name = "ItemPut")
        change.kind.assert().isEqualTo(ChangeKind.ADDITIVE)
        change.isWarned.assert().isTrue()
        change.description.assert()
            .contains(
                "body.meta",
                "body.meta.*",
                "body.meta.*.code",
                "ItemTagged (body.meta, body.meta.*, body.meta.*.code)",
            )
            .doesNotContain("ItemPut (")
    }

    @Test
    fun `array element scopes propagate loss to sibling item fields, skip disagreed scopes, and handle confidential arrays`() {
        val linesSku = mapOf("type" to "array", "items" to schema("sku" to STRING))
        val linesSkuPrice = mapOf("type" to "array", "items" to schema("sku" to STRING, "price" to INTEGER))
        val diffItems = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("lines" to linesSku),
            event("OrderPlaced", revision = 1) to schema("lines" to linesSkuPrice),
        )
        revisionChange(
            diffItems,
            diffItems.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it },
        ).description.assert().contains(
            "body.lines, body.lines.price, body.lines.sku",
            "OrderPlaced (body.lines, body.lines.price, body.lines.sku)",
        )

        // Rev-2 mirror: baseline rev-2 event already stripped `lines`, so raising {lines: [{price}]} loses nothing.
        val rev2Mirror = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("lines" to mapOf("type" to "array", "items" to schema("price" to INTEGER))),
            event("ItemAdjusted", revision = 2) to schema("lines" to linesSku),
        )
        revisionChange(
            rev2Mirror,
            rev2Mirror.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it },
        ).description.assert().isEqualTo("revision raised from 1 to 2")

        // Object vs array: `x.a` has no single element scope at rev 1, so only `x` is reported as lost.
        val objVsArr = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("x" to schema("a" to STRING)),
            event("OrderPlaced", revision = 1) to schema("x" to mapOf("type" to "array", "items" to schema("a" to STRING))),
        )
        revisionChange(
            objVsArr,
            objVsArr.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it },
        ).description.assert().contains("body.x", "OrderPlaced (body.x)").doesNotContain("body.x.a")
    }

    @Test
    fun `confidential array containers keep scope only when holding an unprotected leaf`() {
        val confidential = STRING + ("x-wow-sensitive" to mapOf("level" to "confidential"))
        val mixedArr = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema(
                "lines" to mapOf("type" to "array", "items" to schema("sku" to STRING, "secret" to confidential)),
                "secrets" to mapOf(
                    "type" to "array",
                    "items" to schema("pin" to confidential, "empty" to mapOf("type" to "null")),
                ),
                "openArr" to mapOf(
                    "type" to "array",
                    "items" to schema("pin" to confidential, "anyVal" to mapOf("description" to "any")),
                ),
                "mapArr" to mapOf(
                    "type" to "array",
                    "items" to (
                        schema("pin" to confidential) + ("additionalProperties" to STRING)
                        ),
                ),
                "unionArr" to mapOf(
                    "oneOf" to listOf(
                        mapOf("type" to "array", "items" to schema("pin" to confidential, "tag" to STRING)),
                        mapOf("type" to "array", "items" to schema("pin" to confidential)),
                    ),
                ),
            ),
        )
        revisionChange(mixedArr, mixedArr.itemAdded { it.copyWith(revision = 2) }).description.assert()
            .contains("body.lines, body.lines.sku", "body.openArr", "body.mapArr", "body.unionArr")
            .doesNotContain("body.lines.secret", "body.secrets,")
    }

    @Test
    fun `root-map and nested-map siblings are named as sharing lost named fields`() {
        val rootMapSibling = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("own" to STRING),
            event("ItemNoted", revision = 1) to mapOf("type" to "object", "additionalProperties" to STRING),
        )
        revisionChange(
            rootMapSibling,
            rootMapSibling.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it },
        ).description.assert().contains("body.own", "ItemNoted (body.own)")

        val nestedMapSibling = BASELINE.withEventsQuery().withEvents(
            event("ItemAdded", revision = 1) to schema("m" to schema("k" to schema("a" to STRING))),
            event("ItemTagged", revision = 1) to schema(
                "m" to mapOf("type" to "object", "additionalProperties" to schema("a" to STRING, "b" to STRING)),
            ),
        )
        revisionChange(
            nestedMapSibling,
            nestedMapSibling.itemAdded { if (it.name == "ItemAdded") it.copyWith(revision = 2) else it },
        ).description.assert().contains(
            "body.m, body.m.*, body.m.k, body.m.k.a",
            "ItemTagged (body.m, body.m.*, body.m.k, body.m.k.a)",
        ).doesNotContain("body.m.*.a", "body.m.*.b")
    }
}
