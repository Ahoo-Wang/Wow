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
 * may; so do [READABLE], the shapes the service still reads (a field its class names as given up or reads as another
 * property, and a state, whose snapshot that does not read is replayed from the log). [LOST] are the fields an event's
 * class no longer reads and does not name (#10338): no version and no flag lets them pass.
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

    /** `ItemAdded` with [changes] to its properties (null removes one), requiring [required], and saying [names]. */
    private fun Manifest.event(
        vararg changes: Pair<String, Any?>,
        required: List<String> = REQUIRED,
        names: Map<String, Any?> = emptyMap(),
    ): Manifest {
        val properties = PROPERTIES.toMutableMap()
        changes.forEach { (name, schema) -> if (schema == null) properties.remove(name) else properties[name] = schema }
        return def("shop.ItemAdded", schema(*properties.toList().toTypedArray(), required = required) + names)
    }

    private fun givenUp(vararg names: String) = mapOf("x-wow-given-up" to names.toList())

    private fun readAs(property: String, vararg names: String) =
        mapOf("x-wow-json-alias" to mapOf(property to names.toList()))

    private fun listOrText(item: Map<String, Any?>) =
        mapOf("anyOf" to listOf(mapOf("type" to "array", "items" to item), STRING))

    /** A payment told by its type id, `kind`, so that a field one of its subtypes loses is told as that subtype's. */
    private fun told(card: Map<String, Any?>): Manifest = HISTORY
        .def("shop.Card", card)
        .def("shop.Wallet", schema("kind" to mapOf("const" to "wallet"), required = listOf("kind")))

    /** `label`, renamed `title` earlier, whose former name the records still hold. */
    private val RENAMED = HISTORY.event("label" to null, "title" to STRING, names = readAs("title", "label"))

    private val KIND = "kind" to mapOf("const" to "card")
    private val TOLD_CARD = schema(KIND, "number" to STRING, "holder" to STRING, required = listOf("kind", "number"))
    private val CARD_LESS = schema(KIND, "number" to STRING, required = listOf("kind", "number"))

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
            "a required field no longer read from its former name, which its class gives up",
            HISTORY.event("label" to null, "title" to STRING, required = REQUIRED + "title", names = givenUp("label")),
            "$EVENT.schema.title",
            "required field no longer read from 'label' (@JsonAlias): its records stored at revision 2",
            baseline = RENAMED,
        ),
        Row(
            "a former name held again, in another shape",
            HISTORY.event("label" to INTEGER, "title" to STRING),
            "$EVENT.schema.label",
            REVISED,
            baseline = RENAMED,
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
            HISTORY.event("note" to null, names = givenUp("note")),
            "$EVENT.schema.note",
            "field removed",
        ),
        Row(
            "an event's field renamed, read under its former name too",
            HISTORY.event("note" to null, "remark" to NOTE, names = readAs("remark", "note")),
            "$EVENT.schema.note",
            "field removed",
        ),
        Row(
            "an event's required field renamed, read under its former name too",
            HISTORY.event(
                "label" to null,
                "title" to STRING,
                required = REQUIRED + "title",
                names = readAs("title", "label"),
            ),
            "$EVENT.schema.label",
            "field removed",
            baseline = HISTORY.event(required = REQUIRED + "label"),
        ),
        Row(
            "a field that became computed, of another type, given up by its class",
            HISTORY.event("note" to INTEGER + ("readOnly" to true), names = givenUp("note")),
            "$EVENT.schema.note",
            "type changed from [null, string] to [integer]",
        ),
        Row(
            "a nested value's field removed, given up by the value's class",
            HISTORY.def("shop.Line", schema("sku" to STRING, required = listOf("sku")) + givenUp("qty")),
            "$EVENT.schema.line.qty",
            "field removed",
        ),
        Row(
            "a subtype's field removed, given up by the subtype",
            told(CARD_LESS + givenUp("holder")),
            "$EVENT.schema.payment.anyOf[0]",
            "alternative no longer accepted",
            baseline = told(TOLD_CARD),
        ),
        Row(
            "a constant removed, whose value the type told",
            HISTORY,
            "$EVENT.schema.channel",
            "field removed",
            baseline = HISTORY.event("channel" to mapOf("const" to "web")),
        ),
        Row(
            "a field removed of a computed value, which nothing read back",
            HISTORY.event("total" to schema("net" to INT64) + ("readOnly" to true)),
            "$EVENT.schema.total.gross",
            "field removed",
            baseline = HISTORY.event("total" to schema("net" to INT64, "gross" to INT64) + ("readOnly" to true)),
        ),
        Row(
            "a field removed at a raised revision",
            HISTORY.itemAdded { it.copyWith(revision = 3) }.event("note" to null),
            "$EVENT.schema.note",
            "field removed",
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
    )

    /** Fields an event's class no longer reads and does not name, each a readers' break beside or none (#10338). */
    val LOST = listOf(
        Row(
            "an event's field removed",
            HISTORY.event("note" to null),
            "$EVENT.schema.note",
            "@JsonAlias(\"note\") on the property that takes the value over, or @JsonIgnoreProperties(\"note\")",
        ),
        Row(
            "an event's field renamed in place",
            HISTORY.event("note" to null, "remark" to NOTE),
            "$EVENT.schema.note",
            "has no field 'note' any more, and Wow's JSON leaves out a name the class does not have",
        ),
        Row(
            "a field removed beside one the class gives up already",
            HISTORY.event("note" to null, "label" to null, names = givenUp("label")),
            "$EVENT.schema.note",
            "@JsonIgnoreProperties(\"label\", \"note\")",
        ),
        Row(
            "two fields removed, told with one line to copy",
            HISTORY.event("note" to null, "label" to null),
            "$EVENT.schema.label",
            "@JsonIgnoreProperties(\"label\", \"note\")",
        ),
        Row(
            "a field that became computed",
            HISTORY.event("note" to NOTE + ("readOnly" to true)),
            "$EVENT.schema.note",
            "@JsonIgnoreProperties(value = [\"note\"], allowGetters = true)",
        ),
        Row(
            "a field renamed, its former name kept as a computed one",
            HISTORY.event(
                "label" to STRING + ("readOnly" to true),
                "title" to STRING,
                names = readAs("title", "label"),
            ),
            "$EVENT.schema.label",
            "computes field 'label' now and reads nothing into it",
        ),
        Row(
            "a former name its property lists no more",
            HISTORY.event("label" to null, "title" to STRING),
            "$EVENT.schema.label",
            "@JsonAlias(\"label\") on the property that takes the value over, or @JsonIgnoreProperties(\"label\")",
            baseline = RENAMED,
        ),
        Row(
            "a former name of a nested value's property, listed no more",
            HISTORY.def("shop.Line", schema("sku" to STRING, "count" to INT64, required = listOf("sku"))),
            "$EVENT.schema.line.qty",
            "@JsonIgnoreProperties(\"qty\")",
            baseline = HISTORY.def(
                "shop.Line",
                schema("sku" to STRING, "count" to INT64, required = listOf("sku")) + readAs("count", "qty"),
            ),
        ),
        Row(
            "a former name that is computed now",
            HISTORY.event("label" to STRING + ("readOnly" to true), "title" to STRING),
            "$EVENT.schema.label",
            "@JsonIgnoreProperties(value = [\"label\"], allowGetters = true)",
            baseline = RENAMED,
        ),
        Row(
            "a former name with a dot, listed no more",
            HISTORY.event("label" to null, "title" to STRING),
            "$EVENT.schema.label.by",
            "no path tells a field whose name holds '.', '[' or '{' from one inside another",
            baseline = HISTORY.event("label" to null, "title" to STRING, names = readAs("title", "label.by")),
        ),
        Row(
            "a former name moved to a property that does not take what was stored",
            HISTORY.event("label" to null, "title" to STRING, "size" to INTEGER, names = readAs("size", "label")),
            "$EVENT.schema.label",
            "size (@JsonAlias) reads the field now, and not every value stored there",
            baseline = RENAMED,
        ),
        Row(
            "a former name moved to a property the records hold beside it",
            HISTORY.event("label" to null, "title" to STRING, names = readAs("note", "label")),
            "$EVENT.schema.label",
            "records hold 'label' beside 'note'",
            baseline = RENAMED,
        ),
        Row(
            "a field that became computed, of another type",
            HISTORY.event("note" to INTEGER + ("readOnly" to true)),
            "$EVENT.schema.note",
            "@JsonIgnoreProperties(value = [\"note\"], allowGetters = true)",
        ),
        Row(
            "a field read as a property the records hold beside it",
            HISTORY.event("note" to null, "remark" to NOTE, names = readAs("remark", "note")),
            "$EVENT.schema.note",
            "@JsonIgnoreProperties(\"note\") on the class, in place of the @JsonAlias, to give it up",
            baseline = HISTORY.event("remark" to NOTE),
        ),
        Row(
            "two fields the records hold together, read as one property",
            HISTORY.event("note" to null, "remark" to NOTE, names = readAs("remark", "note", "memo")),
            "$EVENT.schema.memo",
            "records hold 'memo' beside 'note', and remark (@JsonAlias) keeps one of the two values",
            baseline = HISTORY.event("memo" to NOTE),
        ),
        Row(
            "a field whose name a path does not tell",
            HISTORY,
            "$EVENT.schema.note.by",
            "no path tells a field whose name holds '.', '[' or '{' from one inside another",
            baseline = HISTORY.event("note.by" to STRING),
        ),
        Row(
            "such a field beside the one its name begins with, which is given up",
            HISTORY.event("note" to null, names = givenUp("note")),
            "$EVENT.schema.note.by",
            REVISED,
            baseline = HISTORY.event("note.by" to STRING),
        ),
        Row(
            "a field renamed, read as a property that does not take what was stored",
            HISTORY.event("note" to null, "remark" to INTEGER, names = readAs("remark", "note")),
            "$EVENT.schema.note",
            "remark (@JsonAlias) reads the field now, and not every value stored there",
        ),
        Row(
            "a field lost inside the value another property takes over",
            HISTORY.event("line" to null, "row" to mapOf("\$ref" to ref("shop.Row")), names = readAs("row", "line"))
                .def("shop.Row", schema("sku" to STRING, required = listOf("sku"))),
            "$EVENT.schema.row.qty",
            REVISED,
        ),
        Row(
            "a nested value's field removed",
            HISTORY.def("shop.Line", schema("sku" to STRING, required = listOf("sku"))),
            "$EVENT.schema.line.qty",
            REVISED,
        ),
        Row(
            "a subtype's field removed",
            told(CARD_LESS),
            "$EVENT.schema.payment.anyOf[0].holder",
            "@JsonIgnoreProperties(\"holder\")",
            baseline = told(TOLD_CARD),
        ),
        Row(
            "a field removed of a subtype no type id tells",
            HISTORY.def("shop.Card", schema("number" to STRING, required = listOf("number"))),
            "$EVENT.schema.payment.anyOf[0]",
            "no type id tells this alternative, each one there now lacks a field it held",
        ),
        Row(
            "a field removed of the items of an alternative beside a string",
            HISTORY.event("payment" to listOrText(schema("number" to STRING))),
            "$EVENT.schema.payment.anyOf[0]",
            REVISED,
            baseline = HISTORY.event("payment" to listOrText(CARD)),
        ),
        Row(
            "an event's open object closed",
            HISTORY,
            "$EVENT.schema{}",
            "the object held names beside its class's properties, which no schema tells",
            baseline = HISTORY.def("shop.ItemAdded", ITEM_ADDED + ("additionalProperties" to true)),
        ),
        Row(
            "a map turned into a class of properties",
            HISTORY.event("counts" to schema("total" to INT64)),
            "$EVENT.schema.counts{}",
            REVISED,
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
            "a former name its property lists no more, given up by the class",
            HISTORY.event("label" to null, "title" to STRING, names = givenUp("label")),
            "$EVENT.schema.label",
            "",
            baseline = RENAMED,
        ),
        Row(
            "a former name its property still lists",
            RENAMED,
            "$EVENT.schema.label",
            "",
            baseline = RENAMED,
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
