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

import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.ADD_ITEM
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CONTEXT
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.INTEGER
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import java.io.File

/**
 * The changes of #8431's table, each from [HISTORY], the baseline of a service whose log holds `ItemAdded` at
 * revision 2, under its name and its former name `ProductAdded`, and the retired `ItemDropped`.
 *
 * [STORED] leave the service's own history unreadable, which no version allows: each with the path it is reported at
 * and the text that names its fix. [BOTH] of them break a client too. [WIRE] break a client alone, which a later major
 * may; so do [READABLE], the shapes the service still reads (a field its class gives up or renames whole, and a state,
 * whose snapshot that does not read is replayed from the log). [PINNED] change what a stored event reads at its revision
 * (#10338): no version and no flag lets them pass. [EventReadsTest] holds which changes do.
 */
internal object HistoryRows {
    const val EVENT = "$CART.events[ItemAdded]"
    const val OWNER = "project ':shop-server'"

    /** Same line; an open pre-release of it, a service never released; a later major; a later major's pre-release. */
    val VERSIONS = listOf("10.1.0", "10.0.0-SNAPSHOT", "11.0.0", "11.0.0-SNAPSHOT")

    private val INT64 = mapOf("type" to "integer", "format" to "int64")
    private val INT32 = mapOf("type" to "integer", "format" to "int32")
    private val KINDS = mapOf("type" to "string", "enum" to listOf("A", "B"))
    private val NOTE = mapOf("type" to listOf("string", "null"))
    private val OFFSET_TIME =
        mapOf("type" to "string", "format" to "date-time", "x-wow-class" to "java.time.OffsetDateTime")
    private val INSTANT = mapOf("type" to "string", "format" to "date-time")
    private val UTIL_DATE = mapOf("type" to "string", "format" to "date-time", "x-wow-class" to "java.util.Date")
    private val LOCAL_TIME = mapOf("type" to "string", "format" to "time", "x-wow-class" to "java.time.LocalTime")
    private val OFFSET_CLOCK = mapOf("type" to "string", "format" to "time")
    private val DURATION = mapOf("type" to "string", "format" to "duration")
    private val KOTLIN_DURATION =
        mapOf("type" to "string", "format" to "duration", "x-wow-class" to "kotlin.time.Duration")
    private val PERIOD = mapOf("type" to "string", "format" to "duration", "x-wow-class" to "java.time.Period")
    private val URI = mapOf("type" to "string", "format" to "uri")
    private val URL = mapOf("type" to "string", "format" to "uri", "x-wow-class" to "java.net.URL")
    private val TAG_LIST = mapOf("type" to "array", "items" to KINDS)
    private val TAG_SET = TAG_LIST + ("uniqueItems" to true)
    private fun ref(key: String) = Manifest.schemaRef(key)

    /** `ItemAdded`'s properties, each a shape a row changes: a scalar, a nested value, an array, a map, a union. */
    private val PROPERTIES: Map<String, Any?> = linkedMapOf(
        "productId" to STRING,
        "quantity" to INT64,
        "kind" to KINDS,
        "note" to NOTE,
        "at" to OFFSET_TIME,
        "label" to STRING,
        "line" to mapOf("\$ref" to ref("shop.Line")),
        "tags" to mapOf("type" to "array", "items" to KINDS),
        "counts" to mapOf("type" to "object", "additionalProperties" to INT64),
        "payment" to mapOf("anyOf" to listOf(mapOf("\$ref" to ref("shop.Card")), mapOf("\$ref" to ref("shop.Wallet")))),
    )
    private val REQUIRED = listOf("productId")
    private val LINE = schema("sku" to STRING, "qty" to INT64, required = listOf("sku"))
    private val CARD = schema("number" to STRING, "holder" to STRING, required = listOf("number"))
    private val WALLET = schema("walletId" to INTEGER, required = listOf("walletId"))
    private val ITEM_ADDED = schema(*PROPERTIES.toList().toTypedArray(), required = REQUIRED)

    val HISTORY: Manifest = BASELINE
        .itemAdded { it.copyWith(aliases = listOf("ProductAdded"), revision = 2) }
        .cart { it.copyWith(retired = listOf("ItemDropped")) }
        .def("shop.ItemAdded", ITEM_ADDED)
        .def("shop.Line", LINE)
        .def("shop.Card", CARD)
        .def("shop.Wallet", WALLET)

    /** `ItemAdded` with [changes] to its properties (null removes one), requiring [required], its class [reading] so. */
    private fun Manifest.event(
        vararg changes: Pair<String, Any?>,
        required: List<String> = REQUIRED,
        reading: Map<String, Any?> = emptyMap(),
    ): Manifest {
        val properties = PROPERTIES.toMutableMap()
        changes.forEach { (name, schema) -> if (schema == null) properties.remove(name) else properties[name] = schema }
        return def("shop.ItemAdded", schema(*properties.toList().toTypedArray(), required = required) + reading)
    }

    private fun givenUp(vararg names: String) = mapOf("x-wow-given-up" to names.toList())

    private fun alias(property: String, name: String) = mapOf("x-wow-json-alias" to mapOf(property to listOf(name)))

    /** A payment told by its type id, `kind`, so that a field one of its subtypes loses is told as that subtype's. */
    private fun told(vararg card: Pair<String, Any?>): Manifest = HISTORY
        .def("shop.Card", schema("kind" to mapOf("const" to "card"), *card, required = listOf("kind")))
        .def("shop.Wallet", schema("kind" to mapOf("const" to "wallet"), required = listOf("kind")))

    /** One change: its [name], the Manifest built after it, where it is reported and what its text names. */
    class Row(
        val name: String,
        val manifest: Manifest,
        val path: String,
        val fix: String,
        val baseline: Manifest = HISTORY,
    ) {
        override fun toString(): String = name
    }

    private const val REVISED = "Raise the event's @Revision, with its @Upgrade from revision 2"

    val STORED = listOf(
        Row(
            "an event removed, no name retired",
            HISTORY.cart { it.copyWith(events = emptyList()) },
            EVENT,
            "List ItemAdded, ProductAdded in @AggregateRoot(retiredEvents) to retire it",
        ),
        Row(
            "an event retired without its former name",
            HISTORY.cart { it.copyWith(events = emptyList(), retired = it.retired + "ItemAdded") },
            EVENT,
            "event retired without its former names ProductAdded: their records no longer load",
        ),
        Row(
            "an event retired under another aggregate's full name",
            HISTORY.cart {
                it.copyWith(events = emptyList(), retired = it.retired + "billing.cart.ItemAdded" + "ProductAdded")
            },
            EVENT,
            "event retired without its former names ItemAdded: their records no longer load",
        ),
        Row(
            "an event renamed, its alias another aggregate's full name",
            HISTORY.itemAdded {
                it.copyWith(name = "LineAdded", aliases = listOf("ProductAdded", "billing.cart.ItemAdded"))
            },
            EVENT,
            "List ItemAdded, ProductAdded in @AggregateRoot(retiredEvents) to retire it",
        ),
        Row(
            "an event's alias removed",
            HISTORY.itemAdded { it.copyWith(aliases = emptyList()) },
            "$EVENT.aliases",
            "Keep it with @Alias(\"ProductAdded\")",
        ),
        Row(
            "a retired name no longer retired",
            HISTORY.cart { it.copyWith(retired = emptyList()) },
            "$CART.retired",
            "Keep it in @AggregateRoot(retiredEvents)",
        ),
        Row(
            "an event's revision lowered",
            HISTORY.itemAdded { it.copyWith(revision = 1) },
            "$EVENT.revision",
            "Keep the revision at 2 or above",
        ),
        Row(
            "a range narrowed at the same revision",
            HISTORY.event("quantity" to INT32),
            "$EVENT.schema.quantity",
            REVISED,
        ),
        Row(
            "an enum value removed at the same revision",
            HISTORY.event("kind" to KINDS + ("enum" to listOf("A"))),
            "$EVENT.schema.kind",
            "enum value B removed: its records stored at revision 2 no longer read as written",
        ),
        Row("a nullable field made non-null", HISTORY.event("note" to STRING), "$EVENT.schema.note", REVISED),
        Row(
            "a field made required at the same revision",
            HISTORY.event(required = REQUIRED + "quantity"),
            "$EVENT.schema.quantity",
            "field made required: its records stored at revision 2 no longer read as written",
        ),
        Row(
            "a required field added at the same revision",
            HISTORY.event("sku" to STRING, required = REQUIRED + "sku"),
            "$EVENT.schema.sku",
            "required field added: its records stored at revision 2 no longer read as written",
        ),
        Row(
            "a string read as a ZoneId",
            HISTORY.event("label" to mapOf("type" to "string", "x-wow-class" to "java.time.ZoneId")),
            "$EVENT.schema.label",
            "read as java.time.ZoneId, where a string was written",
        ),
        Row(
            "a string read as a Char",
            HISTORY.event("label" to mapOf("type" to "string", "x-wow-class" to "java.lang.Character")),
            "$EVENT.schema.label",
            "read as java.lang.Character, where a string was written",
        ),
        Row(
            "a string read as a UUID",
            HISTORY.event("label" to mapOf("type" to "string", "format" to "uuid")),
            "$EVENT.schema.label",
            "format uuid imposed",
        ),
        Row(
            "a nested value's field made required",
            HISTORY.def("shop.Line", schema("sku" to STRING, "qty" to INT64, required = listOf("sku", "qty"))),
            "$EVENT.schema.line.qty",
            REVISED,
        ),
        Row(
            "an array item's enum value removed",
            HISTORY.event("tags" to mapOf("type" to "array", "items" to KINDS + ("enum" to listOf("A")))),
            "$EVENT.schema.tags[]",
            REVISED,
        ),
        Row(
            "a map value's range narrowed",
            HISTORY.event("counts" to mapOf("type" to "object", "additionalProperties" to INT32)),
            "$EVENT.schema.counts{}",
            REVISED,
        ),
        Row(
            "a List turned into a Set",
            HISTORY.event("tags" to TAG_SET),
            "$EVENT.schema.tags",
            "uniqueItems true imposed",
        ),
        Row(
            "a java.time.Duration read as a kotlin.time.Duration",
            HISTORY.event("span" to KOTLIN_DURATION),
            "$EVENT.schema.span",
            "read as kotlin.time.Duration, where java.time.Duration was written",
            baseline = HISTORY.event("span" to DURATION),
        ),
        Row(
            "an Instant read as a Date",
            HISTORY.event("at" to UTIL_DATE),
            "$EVENT.schema.at",
            "read as java.util.Date, where java.time.Instant was written",
            baseline = HISTORY.event("at" to INSTANT),
        ),
    )

    /**
     * Stored breaks that break a client too: each is also a breaking change, at its path or beside it (a format lifted,
     * an alternative added to what readers meet).
     */
    val BOTH = listOf(
        Row(
            "an OffsetDateTime read as a LocalDateTime",
            HISTORY.event("at" to mapOf("type" to "string", "x-wow-class" to "java.time.LocalDateTime")),
            "$EVENT.schema.at",
            "read as java.time.LocalDateTime, where java.time.OffsetDateTime was written",
        ),
        Row(
            "a LocalTime read as an OffsetTime",
            HISTORY.event("opensAt" to OFFSET_CLOCK),
            "$EVENT.schema.opensAt",
            "read as java.time.OffsetTime, where java.time.LocalTime was written",
            baseline = HISTORY.event("opensAt" to LOCAL_TIME),
        ),
        Row(
            "an OffsetTime read as a LocalTime",
            HISTORY.event("opensAt" to LOCAL_TIME),
            "$EVENT.schema.opensAt",
            "read as java.time.LocalTime, where java.time.OffsetTime was written",
            baseline = HISTORY.event("opensAt" to OFFSET_CLOCK),
        ),
        Row(
            "a Duration read as a Period",
            HISTORY.event("span" to PERIOD),
            "$EVENT.schema.span",
            "read as java.time.Period, where java.time.Duration was written",
            baseline = HISTORY.event("span" to DURATION),
        ),
        Row(
            "a Period read as a Duration",
            HISTORY.event("span" to DURATION),
            "$EVENT.schema.span",
            "read as java.time.Duration, where java.time.Period was written",
            baseline = HISTORY.event("span" to PERIOD),
        ),
        Row(
            "a URI read as a URL",
            HISTORY.event("link" to URL),
            "$EVENT.schema.link",
            "read as java.net.URL, where java.net.URI was written",
            baseline = HISTORY.event("link" to URI),
        ),
        Row(
            "a URL read as a URI",
            HISTORY.event("link" to URI),
            "$EVENT.schema.link",
            "read as java.net.URI, where java.net.URL was written",
            baseline = HISTORY.event("link" to URL),
        ),
        Row(
            "an alternative's field retyped",
            HISTORY.def("shop.Card", schema("number" to INTEGER, "holder" to STRING, required = listOf("number"))),
            "$EVENT.schema.payment.anyOf[0]",
            "alternative no longer accepted",
        ),
        Row(
            "an aggregate removed (or renamed)",
            HISTORY.context {
                it.copyWith(aggregates = emptyList(), published = emptyList(), subscriptions = emptyList())
            },
            CART,
            "An aggregate's name has no alias: it is the storage key of its log and snapshots",
        ),
        Row(
            "a context removed (or renamed)",
            HISTORY.copyWith(contexts = emptyList()),
            CONTEXT,
            "A context's name has no alias: it is the storage key of its aggregates' logs and snapshots",
        ),
    )

    /** Breaks of a client alone, which a later major records and the service's own history does not see. */
    val WIRE = listOf(
        Row(
            "a context with no aggregate removed",
            HISTORY,
            "contexts[billing]",
            "context removed",
            baseline = HISTORY.copyWith(contexts = HISTORY.contexts + ContextManifest("billing")),
        ),
        Row(
            "a command removed",
            HISTORY.cart { it.copyWith(commands = it.commands - ADD_ITEM) },
            "$CART.commands[AddItem]",
            "command removed",
        ),
        Row(
            "an event renamed with its old name kept as an alias",
            HISTORY.itemAdded { it.copyWith(name = "LineAdded", aliases = listOf("ProductAdded", "ItemAdded")) },
            EVENT,
            "the alias keeps the service's own log readable, not its readers'",
        ),
    )

    /** What reads still: the readers' break alone, each kept as it was (#8431). */
    val READABLE = listOf(
        Row(
            "an event's field removed, given up by its class",
            HISTORY.event("note" to null, reading = givenUp("note")),
            "$EVENT.schema.note",
            "field removed",
        ),
        Row(
            "an event's field renamed whole",
            HISTORY.event("note" to null, "remark" to NOTE, reading = alias("remark", "note")),
            "$EVENT.schema.note",
            "field removed",
        ),
        Row(
            "a field that became computed, of another type, given up by its class",
            HISTORY.event("note" to INTEGER + ("readOnly" to true), reading = givenUp("note")),
            "$EVENT.schema.note",
            "type changed from [null, string] to [integer]",
        ),
        Row(
            "a field removed at a raised revision",
            HISTORY.itemAdded { it.copyWith(revision = 3) }.event("note" to null),
            "$EVENT.schema.note",
            "field removed: the service upgrades its records from revision 2",
        ),
        Row(
            "a range narrowed at a raised revision",
            HISTORY.itemAdded { it.copyWith(revision = 3) }.event("quantity" to INT32),
            "$EVENT.schema.quantity",
            "the service upgrades its records from revision 2",
        ),
        Row(
            "a state field retyped",
            HISTORY.def("shop.CartState", schema("items" to mapOf("type" to "array", "items" to INTEGER))),
            "$CART.state.items[]",
            "type narrowed",
        ),
        Row(
            "a Set turned into a List",
            HISTORY.event("tags" to TAG_LIST),
            "$EVENT.schema.tags",
            "uniqueItems true lifted",
            baseline = HISTORY.event("tags" to TAG_SET),
        ),
        Row(
            "a kotlin.time.Duration read as a java.time.Duration",
            HISTORY.event("span" to DURATION),
            "$EVENT.schema.span",
            "written from java.time.Duration, where its readers read kotlin.time.Duration",
            baseline = HISTORY.event("span" to KOTLIN_DURATION),
        ),
        Row(
            "a Date read as an Instant",
            HISTORY.event("at" to INSTANT),
            "$EVENT.schema.at",
            "written from java.time.Instant, where its readers read java.util.Date",
            baseline = HISTORY.event("at" to UTIL_DATE),
        ),
    )

    /** What changes what a stored event reads at its revision, some beside a break of its readers (#10338, #10399). */
    val PINNED = listOf(
        Row(
            "an event's field removed",
            HISTORY.event("note" to null),
            "$EVENT.schema.note",
            "$REVISED, or name \"note\" in @JsonIgnoreProperties on that class to give the value up",
        ),
        Row(
            "a field removed beside one the class gives up already",
            HISTORY.event("note" to null, "label" to null, reading = givenUp("label")),
            "$EVENT.schema.note",
            "records hold 'note', which the object neither reads nor names as given up",
        ),
        Row(
            "an event's field renamed in place",
            HISTORY.event("note" to null, "remark" to NOTE),
            "$EVENT.schema.note",
            "or list it as the @JsonAlias of the one new property of the same type",
        ),
        Row(
            "a former name listed no more",
            HISTORY.event("note" to null, "remark" to NOTE),
            "$EVENT.schema.note",
            REVISED,
            baseline = HISTORY.event("note" to null, "remark" to NOTE, reading = alias("remark", "note")),
        ),
        Row(
            "a former name listed by a property the class gives up, and writes",
            HISTORY.event(
                "note" to null,
                "remark" to NOTE + ("readOnly" to true),
                reading = givenUp("remark") + alias("remark", "note"),
            ),
            "$EVENT.schema.note",
            REVISED,
        ),
        Row(
            "a subtype's field removed",
            told("number" to STRING),
            "$EVENT.schema.payment.anyOf[0].holder",
            REVISED,
            baseline = told("number" to STRING, "holder" to STRING),
        ),
        Row(
            "an event's open object closed",
            HISTORY,
            "$EVENT.schema{}",
            "records may hold names beside the properties of the object",
            baseline = HISTORY.def("shop.ItemAdded", ITEM_ADDED + ("additionalProperties" to true)),
        ),
        Row(
            "a map turned into a class of properties",
            HISTORY.event("counts" to schema("total" to INT64)),
            "$EVENT.schema.counts{}",
            REVISED,
        ),
        Row(
            "a field added to a class that passes over what it does not know",
            HISTORY.event("remark" to NOTE, reading = mapOf("x-wow-json-reader" to "partial")),
            "$EVENT.schema.remark",
            "which Jackson does not read plainly",
        ),
    )

    /** What the service and its readers read alike: no change at all (#6843, #8431). */
    val SAME = listOf(
        Row(
            "an OffsetDateTime read as an Instant, both date-time",
            HISTORY.event("at" to mapOf("type" to "string", "format" to "date-time")),
            "$EVENT.schema.at",
            "",
        ),
        Row(
            "a string named as an application's value type",
            HISTORY.event("label" to mapOf("type" to "string", "x-wow-class" to "shop.Sku")),
            "$EVENT.schema.label",
            "",
        ),
        Row(
            "a string named as a String",
            HISTORY.event("label" to mapOf("type" to "string", "x-wow-class" to "java.lang.String")),
            "$EVENT.schema.label",
            "",
        ),
        Row(
            "an alias moved to the retired names",
            HISTORY.itemAdded { it.copyWith(aliases = emptyList()) }
                .cart { it.copyWith(retired = it.retired + "ProductAdded") },
            "$EVENT.aliases",
            "",
        ),
        Row(
            "a retired name rewritten as its full name",
            HISTORY.cart { it.copyWith(retired = listOf("shop.cart.ItemDropped")) },
            "$CART.retired",
            "",
        ),
        Row(
            "an alias rewritten as its full name",
            HISTORY.itemAdded { it.copyWith(aliases = listOf("shop.cart.ProductAdded")) },
            "$EVENT.aliases",
            "",
        ),
    )

    /** Writes [manifest] as the service's built Manifest at [version] into [current]. */
    fun build(manifest: Manifest, version: String, current: File) =
        ManifestJson.write(manifest.copyWith(service = ServiceInfo("shop-service", version)), current)
}
