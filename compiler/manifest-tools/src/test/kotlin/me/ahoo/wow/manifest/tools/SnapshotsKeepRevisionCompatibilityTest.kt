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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.QueryAlias
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.INTEGER
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A state field renamed with `@QueryAlias`, or a state value narrowed from `null`, while the aggregate's state revision
 * stays: stored snapshots keep the old name or `null`, so queries by its value miss them; the check names the
 * `@AggregateRoot(stateRevision)` to write and `updateWowManifestBaseline` warns of it (#10798).
 */
class SnapshotsKeepRevisionCompatibilityTest {
    private val nullable = mapOf("type" to listOf("string", "null"))
    private val money = mapOf("\$ref" to "#/\$defs/shop.Money")
    private val readers =
        "the state read's clients and the snapshot query's clients and the subscribers of its published stream"

    private fun service(vararg state: Pair<String, Any?>): Manifest = BASELINE
        .def(
            "shop.CartState",
            schema(
                "total" to money,
                "parts" to mapOf("type" to "array", "items" to money),
                "byName" to mapOf("type" to "object", "additionalProperties" to money),
                "paid" to mapOf("anyOf" to listOf(money, STRING)),
                *state,
            ),
        )
        .def("shop.Money", schema("amount" to INTEGER))

    private fun requiredCart(vararg properties: Pair<String, Any?>, required: List<String>): Manifest = service().def(
        "shop.CartState",
        schema(
            "total" to money,
            "parts" to mapOf("type" to "array", "items" to money),
            "byName" to mapOf("type" to "object", "additionalProperties" to money),
            "paid" to mapOf("anyOf" to listOf(money, STRING)),
            *properties,
            required = required,
        ),
    )

    private fun Manifest.snapshots(enabled: Boolean = true, revision: Int = 1): Manifest =
        cart { it.copyWith(snapshot = SnapshotManifest(enabled, revision)) }

    private fun changesOfState(baseline: Manifest, current: Manifest): List<String> =
        ManifestCompatibility.compare(baseline, current).changes
            .filter { it.path.startsWith("$CART.state") }.map { it.toString() }

    private fun stateCases(rows: List<Triple<String, Pair<Manifest, Manifest>, List<String>>>): List<DynamicTest> =
        rows.map { (name, sides, expected) ->
            dynamicTest(name) {
                changesOfState(sides.first, sides.second).assert().containsExactlyInAnyOrderElementsOf(expected)
            }
        }

    private fun generated(type: Class<*>): Manifest {
        val written = SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(type))
        return BASELINE.copyWith(defs = BASELINE.defs + written.defs)
            .def("shop.CartState", SchemaIntrospectorFixtures.defOf(written, type))
    }

    private fun Manifest.without(type: Class<*>, property: String): Manifest {
        fun written(schema: Any?): Any? = when (schema) {
            is List<*> -> schema.map(::written)
            is Map<*, *> -> {
                val properties = (schema["properties"] as? Map<*, *>).orEmpty()
                if (schema["x-wow-class"] == type.name && property in properties) {
                    val required = (schema["required"] as? List<*>).orEmpty() - property
                    schema + mapOf("properties" to properties - property, "required" to required)
                } else {
                    schema.mapValues { written(it.value) }
                }
            }
            else -> schema
        }
        val without = defs.mapValues { written(it.value) }
        without.assert().isNotEqualTo(defs)
        return copyWith(defs = without)
    }

    private fun keepsName(path: String, target: String, queryPath: String, revision: Int = 2): String =
        "BREAKING $CART.state.$path: field renamed to $target (its query alias keeps queries by $queryPath, not the " +
            "name the JSON carries): stored snapshots keep the old name until their aggregates commit again or are " +
            "loaded past the cache, and a query by either name takes the field as null there: one by its value misses " +
            "them; write @AggregateRoot(stateRevision = $revision) to have them written again; the change stays " +
            "breaking, as $readers read the state"

    private fun keepsNull(path: String, change: String, revision: Int = 2): String =
        "BREAKING $CART.state.$path: $change: stored snapshots that hold null keep it until their aggregates commit " +
            "again, or, where the state's shape changes too, are loaded past the cache, and a query by its value " +
            "misses them; write @AggregateRoot(stateRevision = $revision) to have them written again; the change " +
            "stays breaking, as $readers read the state"

    private fun readersOnly(path: String, change: String): String =
        "BREAKING $CART.state.$path: $change: $readers read the state, which a new state revision does not change"

    private fun rebuilt(path: String, change: String, revision: Int = 2): String =
        "BREAKING $CART.state.$path: $change: snapshots are rebuilt at state revision $revision, but $readers read " +
            "the state"

    private fun refused(path: String): String =
        "BREAKING $CART.state.$path: alternative no longer accepted: $readers read the state, which a new state " +
            "revision does not change"

    class BodyNamedState {
        var name: String = ""
            private set
    }

    class BodyRenamedState {
        @field:QueryAlias("state.name")
        var title: String = ""
            private set
    }

    class BodyNullableNamedState {
        var name: String? = null
            private set
    }

    class BodyNullableRenamedState {
        @field:QueryAlias("state.name")
        var title: String? = null
            private set
    }

    class BodyNullableNoteState {
        var note: String? = null
            private set
    }

    class BodyNonNullNoteState {
        var note: String = ""
            private set
    }

    data class NullableDefaultState(val note: String? = null)

    data class NonNullDefaultState(val note: String = "")

    data class NullableNoDefaultState(val note: String?)

    data class NonNullNoDefaultState(val note: String)

    data class NullableCountState(val count: Int? = null)

    data class NonNullCountState(val count: Int = 0)

    class NullableComputedState {
        var checkouts: Int = 0
            private set

        val label: String? get() = if (checkouts > 0) "used" else null
    }

    class NonNullComputedState {
        var checkouts: Int = 0
            private set

        val label: String get() = if (checkouts > 0) "used" else "empty"
    }

    data class Price(val amount: Long, val currency: String)

    enum class OrderStatus { OPEN, CLOSED }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(Payment.Card::class, name = "card"),
        JsonSubTypes.Type(Payment.Transfer::class, name = "transfer"),
    )
    sealed interface Payment {
        data class Card(val price: Price?, val note: String?, val opened: Boolean) : Payment
        data class Transfer(val account: String) : Payment
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(NarrowedPayment.Card::class, name = "card"),
        JsonSubTypes.Type(NarrowedPayment.Transfer::class, name = "transfer"),
    )
    sealed interface NarrowedPayment {
        data class Card(val price: Price?, val note: String, val opened: Boolean) : NarrowedPayment
        data class Transfer(val account: String) : NarrowedPayment
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(RenamedPayment.Card::class, name = "card"),
        JsonSubTypes.Type(RenamedPayment.Transfer::class, name = "transfer"),
    )
    sealed interface RenamedPayment {
        data class Card(
            val price: Price?,
            @field:QueryAlias("state.payment.note")
            val memo: String?,
            val opened: Boolean,
        ) : RenamedPayment

        data class Transfer(val account: String) : RenamedPayment
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(RenamedWidenedPayment.Card::class, name = "card"),
        JsonSubTypes.Type(RenamedWidenedPayment.Transfer::class, name = "transfer"),
    )
    sealed interface RenamedWidenedPayment {
        data class Card(
            val price: Price?,
            @field:QueryAlias("state.payment.note")
            val memo: String?,
            val opened: Boolean?,
        ) : RenamedWidenedPayment

        data class Transfer(val account: String) : RenamedWidenedPayment
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(GainedWidenedPayment.Card::class, name = "card"),
        JsonSubTypes.Type(GainedWidenedPayment.Transfer::class, name = "transfer"),
    )
    sealed interface GainedWidenedPayment {
        data class Card(
            val price: Price?,
            val note: String?,
            val opened: Boolean?,
            val extra: Boolean,
        ) : GainedWidenedPayment

        data class Transfer(val account: String) : GainedWidenedPayment
    }

    class HoldingPaymentState {
        var payment: Payment = Payment.Transfer("a")
    }

    class NarrowedSubtypeState {
        var payment: NarrowedPayment = NarrowedPayment.Transfer("a")
    }

    class RenamedSubtypeState {
        var payment: RenamedPayment = RenamedPayment.Transfer("a")
    }

    class RenamedWidenedSubtypeState {
        var payment: RenamedWidenedPayment = RenamedWidenedPayment.Transfer("a")
    }

    class GainedWidenedSubtypeState {
        var payment: GainedWidenedPayment = GainedWidenedPayment.Transfer("a")
    }

    data class LineItem(val sku: String, val note: String? = null)

    data class RenamedLineItem(
        @field:QueryAlias("state.lines.sku")
        val productId: String,
        @field:QueryAlias("state.lines.note")
        val memo: String? = null,
    )

    class ListItemsState {
        var lines: List<LineItem> = emptyList()
            private set
    }

    class RenamedListItemsState {
        var lines: List<RenamedLineItem> = emptyList()
            private set
    }

    class NullableRefsState {
        var discount: Price? = null
            private set

        var status: OrderStatus? = null
            private set

        var refund: Payment? = null
            private set
    }

    class NonNullRefsState {
        var discount: Price = Price(0, "EUR")
            private set

        var status: OrderStatus = OrderStatus.OPEN
            private set

        var refund: Payment = Payment.Transfer("a")
            private set
    }

    data class NullableStringPaymentState(val payment: String? = null)

    data class UnionPaymentState(val payment: Payment = Payment.Transfer("a"))

    @TestFactory
    fun `a renamed state field names the state revision to write`(): List<DynamicTest> {
        val aliased = { path: String, type: Map<String, Any?> -> type + ("x-wow-alias" to listOf(path)) }
        return stateCases(
            listOf(
                Triple(
                    "nested field renamed at a later state revision",
                    service("address" to schema("city" to STRING)).snapshots(revision = 4) to
                        service("address" to schema("town" to aliased("state.address.city", STRING)))
                            .snapshots(revision = 4),
                    listOf(
                        keepsName("address.city", "town", "state.address.city", revision = 5),
                        "ADDITIVE $CART.state.address.town: query alias state.address.city added",
                    ),
                ),
                Triple(
                    "tuple item field renamed with @QueryAlias",
                    service(
                        "pair" to mapOf("type" to "array", "prefixItems" to listOf(schema("sku" to STRING))),
                    ) to service(
                        "pair" to mapOf(
                            "type" to "array",
                            "prefixItems" to listOf(schema("productId" to aliased("state.pair.sku", STRING))),
                        ),
                    ),
                    listOf(
                        keepsName("pair[0].sku", "productId", "state.pair.sku"),
                        "ADDITIVE $CART.state.pair[0].productId: query alias state.pair.sku added",
                    ),
                ),
                Triple(
                    "renamed and narrowed from null at once",
                    service("name" to nullable) to
                        requiredCart("title" to aliased("state.name", STRING), required = listOf("title")),
                    listOf(
                        keepsName("name", "title", "state.name"),
                        keepsNull("title", "field made required"),
                        keepsNull("title", "type narrowed from [null, string] to [string]"),
                        "ADDITIVE $CART.state.title: query alias state.name added",
                    ),
                ),
            ),
        )
    }

    @TestFactory
    fun `a type narrowed from null names the state revision to write`(): List<DynamicTest> {
        val nullableMoney = mapOf("anyOf" to listOf(mapOf("type" to "null"), money))
        return stateCases(
            listOf(
                Triple(
                    "nullable scalar narrowed to non-null",
                    service("note" to nullable) to service("note" to STRING),
                    listOf(keepsNull("note", "type narrowed from [null, string] to [string]")),
                ),
                Triple(
                    "any narrowed to non-null scalar",
                    service("note" to emptyMap<String, Any?>()) to service("note" to STRING),
                    listOf(keepsNull("note", "type narrowed from any to [string]")),
                ),
                Triple(
                    "nullable ref narrowed to non-null ref",
                    service("fee" to nullableMoney) to service("fee" to money),
                    listOf(keepsNull("fee", "type narrowed from [null, object] to [object]")),
                ),
                Triple(
                    "list and map elements narrowed from null",
                    service(
                        "tags" to mapOf("type" to "array", "items" to nullable),
                        "labels" to mapOf("type" to "object", "additionalProperties" to nullable),
                    ) to service(
                        "tags" to mapOf("type" to "array", "items" to STRING),
                        "labels" to mapOf("type" to "object", "additionalProperties" to STRING),
                    ),
                    listOf(
                        keepsNull("tags[]", "type narrowed from [null, string] to [string]"),
                        keepsNull("labels{}", "type narrowed from [null, string] to [string]"),
                    ),
                ),
                Triple(
                    "union losing const-null branch names state revision",
                    service("status" to mapOf("anyOf" to listOf(mapOf("const" to null), STRING))) to
                        service("status" to mapOf("anyOf" to listOf(STRING, INTEGER))),
                    listOf(
                        keepsNull("status.anyOf[0]", "alternative no longer accepted"),
                        "BREAKING $CART.state.status.anyOf[1]: alternative added: $readers read it",
                    ),
                ),
                Triple(
                    "union losing enum-null branch names state revision",
                    service("status" to mapOf("anyOf" to listOf(mapOf("enum" to listOf(null)), STRING))) to
                        service("status" to mapOf("anyOf" to listOf(STRING, INTEGER))),
                    listOf(
                        keepsNull("status.anyOf[0]", "alternative no longer accepted"),
                        "BREAKING $CART.state.status.anyOf[1]: alternative added: $readers read it",
                    ),
                ),
            ),
        )
    }

    @TestFactory
    fun `an enum or const narrowed from null names the state revision to write`(): List<DynamicTest> {
        val nullableEnum = mapOf("type" to listOf("null", "string"), "enum" to listOf(null, "A", "B"))
        val nonNullEnum = mapOf("type" to "string", "enum" to listOf("A", "B"))
        val narrowedEnum = mapOf("type" to "string", "enum" to listOf("A"))
        return stateCases(
            listOf(
                Triple(
                    "nullable enum narrowed to non-null",
                    service("status" to nullableEnum) to service("status" to nonNullEnum),
                    listOf(
                        keepsNull("status", "type narrowed from [null, string] to [string]"),
                        keepsNull("status", "enum value null removed"),
                    ),
                ),
                Triple(
                    "nullable enum losing both null and another constant names revision only on null and type",
                    service("status" to nullableEnum) to service("status" to narrowedEnum),
                    listOf(
                        keepsNull("status", "type narrowed from [null, string] to [string]"),
                        keepsNull("status", "enum value null removed"),
                        readersOnly("status", "enum value B removed"),
                    ),
                ),
                Triple(
                    "untyped enum losing null",
                    service("status" to mapOf("enum" to listOf(null, "A"))) to
                        service("status" to mapOf("enum" to listOf("A"))),
                    listOf(keepsNull("status", "enum value null removed")),
                ),
                Triple(
                    "nullable type restricted to enum without null",
                    service("status" to nullable) to service("status" to (nullable + ("enum" to listOf("A", "B")))),
                    listOf(keepsNull("status", "values restricted to the enum [A, B]")),
                ),
                Triple(
                    "nullable type restricted to non-null const",
                    service("status" to nullable) to service("status" to (nullable + ("const" to "A"))),
                    listOf(keepsNull("status", "const A imposed")),
                ),
            ),
        )
    }

    @TestFactory
    fun `a narrowing without snapshots staying names no state revision`(): List<DynamicTest> = stateCases(
        listOf(
            Triple(
                "field made required without losing null does not name a state revision",
                service("note" to STRING) to requiredCart("note" to STRING, required = listOf("note")),
                listOf(readersOnly("note", "field made required")),
            ),
            Triple(
                "narrowed from null with state revision raised names rebuild",
                service("note" to nullable) to service("note" to STRING).snapshots(revision = 2),
                listOf(rebuilt("note", "type narrowed from [null, string] to [string]")),
            ),
            Triple(
                "narrowed from null with snapshots off names readers alone",
                service("note" to nullable).snapshots(enabled = false) to
                    service("note" to STRING).snapshots(enabled = false),
                listOf(readersOnly("note", "type narrowed from [null, string] to [string]")),
            ),
            Triple(
                "narrowed from null with snapshots until now names readers alone",
                service("note" to nullable) to service("note" to STRING).snapshots(enabled = false),
                listOf(readersOnly("note", "type narrowed from [null, string] to [string]")),
            ),
            Triple(
                "narrowed from null with snapshots from now on names readers alone",
                service("note" to nullable).snapshots(enabled = false) to service("note" to STRING),
                listOf(readersOnly("note", "type narrowed from [null, string] to [string]")),
            ),
        ),
    )

    @TestFactory
    fun `generated states renamed or narrowed from null name the state revision to write`(): List<DynamicTest> =
        stateCases(
            listOf(
                Triple(
                    "body property renamed with @QueryAlias",
                    generated(BodyNamedState::class.java) to generated(BodyRenamedState::class.java),
                    listOf(
                        keepsName("name", "title", "state.name"),
                        "ADDITIVE $CART.state.title: query alias state.name added",
                    ),
                ),
                Triple(
                    "nullable body property renamed with @QueryAlias",
                    generated(BodyNullableNamedState::class.java) to generated(BodyNullableRenamedState::class.java),
                    listOf(
                        keepsName("name", "title", "state.name"),
                        "ADDITIVE $CART.state.title: query alias state.name added",
                    ),
                ),
                Triple(
                    "body property String? made String",
                    generated(BodyNullableNoteState::class.java) to generated(BodyNonNullNoteState::class.java),
                    listOf(
                        keepsNull("note", "field made required"),
                        keepsNull("note", "type narrowed from [null, string] to [string]"),
                    ),
                ),
                Triple(
                    "constructor property with default String? made String",
                    generated(NullableDefaultState::class.java) to generated(NonNullDefaultState::class.java),
                    listOf(keepsNull("note", "type narrowed from [null, string] to [string]")),
                ),
                Triple(
                    "constructor property without default String? made String",
                    generated(NullableNoDefaultState::class.java) to generated(NonNullNoDefaultState::class.java),
                    listOf(
                        keepsNull("note", "field made required"),
                        keepsNull("note", "type narrowed from [null, string] to [string]"),
                    ),
                ),
                Triple(
                    "constructor property default removed without losing null",
                    generated(NonNullDefaultState::class.java) to generated(NonNullNoDefaultState::class.java),
                    listOf(readersOnly("note", "field made required")),
                ),
                Triple(
                    "computed property String? made String",
                    generated(NullableComputedState::class.java) to generated(NonNullComputedState::class.java),
                    listOf(keepsNull("label", "type narrowed from [null, string] to [string]")),
                ),
                Triple(
                    "boxed primitive Int? made Int",
                    generated(NullableCountState::class.java) to generated(NonNullCountState::class.java),
                    listOf(keepsNull("count", "type narrowed from [integer, null] to [integer]")),
                ),
            ),
        )

    @TestFactory
    fun `generated list and subtype states renamed with @QueryAlias name the state revision`(): List<DynamicTest> =
        stateCases(
            listOf(
                Triple(
                    "non-null and nullable fields renamed inside a list element",
                    generated(ListItemsState::class.java) to generated(RenamedListItemsState::class.java),
                    listOf(
                        keepsName("lines[].sku", "productId", "state.lines.sku"),
                        "ADDITIVE $CART.state.lines[].productId: query alias state.lines.sku added",
                        keepsName("lines[].note", "memo", "state.lines.note"),
                        "ADDITIVE $CART.state.lines[].memo: query alias state.lines.note added",
                    ),
                ),
                Triple(
                    "nullable field renamed inside a polymorphic subtype",
                    generated(HoldingPaymentState::class.java) to generated(RenamedSubtypeState::class.java),
                    listOf(
                        keepsName("payment.anyOf[0].note", "memo", "state.payment.note"),
                        "ADDITIVE $CART.state.payment.anyOf[0].memo: query alias state.payment.note added",
                    ),
                ),
                Triple(
                    "subtype field renamed while sibling becomes nullable keeps both breaks",
                    generated(HoldingPaymentState::class.java) to generated(RenamedWidenedSubtypeState::class.java),
                    listOf(
                        keepsName("payment.anyOf[0].note", "memo", "state.payment.note"),
                        "ADDITIVE $CART.state.payment.anyOf[0].memo: query alias state.payment.note added",
                        "BREAKING $CART.state.payment.anyOf[0].opened: field made optional: $readers read it",
                        "BREAKING $CART.state.payment.anyOf[0].opened: type widened from [boolean] to " +
                            "[boolean, null]: $readers read it",
                    ),
                ),
                Triple(
                    "subtype gaining required field while sibling becomes nullable keeps both breaks",
                    generated(HoldingPaymentState::class.java) to generated(GainedWidenedSubtypeState::class.java),
                    listOf(
                        "BREAKING $CART.state.payment.anyOf[0].extra: required field added: stored snapshots stay " +
                            "without it until their aggregates commit again or are loaded past the cache, and a " +
                            "query takes it as null there: one by its value misses them; write " +
                            "@AggregateRoot(stateRevision = 2) to have them written again; the change stays " +
                            "breaking, as $readers read the state",
                        "BREAKING $CART.state.payment.anyOf[0].opened: field made optional: $readers read it",
                        "BREAKING $CART.state.payment.anyOf[0].opened: type widened from [boolean] to " +
                            "[boolean, null]: $readers read it",
                    ),
                ),
            ),
        )

    @TestFactory
    fun `generated polymorphic and reference states narrowed from null name the state revision`(): List<DynamicTest> =
        stateCases(
            listOf(
                Triple(
                    "nullable scalar changed to non-null polymorphic union",
                    generated(NullableStringPaymentState::class.java) to generated(UnionPaymentState::class.java),
                    listOf(
                        keepsNull("payment.anyOf[0]", "alternative no longer accepted"),
                        "ADDITIVE $CART.state.payment.anyOf[0]: alternative added",
                        "ADDITIVE $CART.state.payment.anyOf[1]: alternative added",
                        "BREAKING $CART.state.payment: type widened from [null, string] to any: $readers read it",
                    ),
                ),
                Triple(
                    "nullable value, enum, and multi-subtype polymorphic union made non-null",
                    generated(NullableRefsState::class.java) to generated(NonNullRefsState::class.java),
                    listOf(
                        keepsNull("discount", "field made required"),
                        keepsNull("discount", "type narrowed from [null, object] to [object]"),
                        keepsNull("status", "field made required"),
                        keepsNull("status", "type narrowed from [null, string] to [string]"),
                        keepsNull("refund", "field made required"),
                        keepsNull("refund.anyOf[0]", "alternative no longer accepted"),
                    ),
                ),
                Triple(
                    "nullable one-subtype polymorphic union made non-null",
                    generated(GrowNullableOneHolder::class.java) to generated(GrowPropertyOneHolder::class.java),
                    listOf(
                        keepsNull("payment", "field made required"),
                        keepsNull("payment.anyOf[0]", "alternative no longer accepted"),
                    ),
                ),
                Triple(
                    "subtype field narrowed from null is named at its own path",
                    generated(HoldingPaymentState::class.java) to generated(NarrowedSubtypeState::class.java),
                    listOf(
                        keepsNull("payment.anyOf[0].note", "field made required"),
                        keepsNull("payment.anyOf[0].note", "type narrowed from [null, string] to [string]"),
                    ),
                ),
                Triple(
                    "subtype field narrowed from null is named beside another break in the subtype",
                    generated(HoldingPaymentState::class.java) to generated(NarrowedSubtypeState::class.java)
                        .without(NarrowedPayment.Card::class.java, "price"),
                    listOf(
                        refused("payment.anyOf[0]"),
                        keepsNull("payment.anyOf[0].note", "field made required"),
                        keepsNull("payment.anyOf[0].note", "type narrowed from [null, string] to [string]"),
                        "ADDITIVE $CART.state.payment.anyOf[0]: alternative added",
                    ),
                ),
            ),
        )

    @Test
    fun `an event or command narrowed from null says nothing of snapshots`() {
        val before = BASELINE
            .def("shop.ItemAdded", schema("productId" to STRING, "note" to nullable, required = listOf("productId")))
            .def("shop.AddItem", schema("productId" to STRING, "note" to nullable, required = listOf("productId")))
        val after = BASELINE
            .def("shop.ItemAdded", schema("productId" to STRING, "note" to STRING, required = listOf("productId")))
            .def("shop.AddItem", schema("productId" to STRING, "note" to STRING, required = listOf("productId")))
        ManifestCompatibility.compare(before, after).changes.map { it.toString() }.assert().containsExactlyInAnyOrder(
            "UNREADABLE $CART.events[ItemAdded].schema.note: type narrowed from [null, string] to [string]: its " +
                "records stored at revision 1 no longer read as written. Raise the event's @Revision, with its " +
                "@Upgrade from revision 1",
            "BREAKING $CART.commands[AddItem].schema.note: type narrowed from [null, string] to [string]",
        )
    }

    @Test
    fun `recording a renamed state field or one narrowed from null warns unless the state revision is raised`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val warnings = mutableListOf<String>()
        fun record(manifest: Manifest, allowBreaking: Boolean = true) {
            warnings.clear()
            ManifestJson.write(manifest, current)
            val report = File(directory, "build/baseline.txt")
            ManifestTools.recordBaseline(
                current,
                baseline,
                allowBreaking,
                report,
                "shop-server",
                warn = { warnings += it },
            )
        }
        record(generated(BodyNamedState::class.java), allowBreaking = false)
        record(generated(BodyRenamedState::class.java))
        warnings.assert().containsExactly(keepsName("name", "title", "state.name").removePrefix("BREAKING "))

        record(generated(ListItemsState::class.java))
        record(generated(RenamedListItemsState::class.java))
        warnings.assert().containsExactlyInAnyOrder(
            keepsName("lines[].sku", "productId", "state.lines.sku").removePrefix("BREAKING "),
            keepsName("lines[].note", "memo", "state.lines.note").removePrefix("BREAKING "),
        )

        record(generated(BodyNullableNoteState::class.java))
        record(generated(BodyNonNullNoteState::class.java))
        warnings.assert().containsExactlyInAnyOrder(
            keepsNull("note", "field made required").removePrefix("BREAKING "),
            keepsNull("note", "type narrowed from [null, string] to [string]").removePrefix("BREAKING "),
        )

        record(generated(BodyNullableNoteState::class.java).snapshots(revision = 2))
        record(generated(BodyNonNullNoteState::class.java).snapshots(revision = 3))
        warnings.assert().isEmpty()
    }
}
