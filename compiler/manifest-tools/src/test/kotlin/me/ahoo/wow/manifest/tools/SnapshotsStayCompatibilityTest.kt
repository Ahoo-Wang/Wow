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
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A state gains a field while its state revision stays: the stored snapshots stay without it, and a query takes it as
 * null there, until their aggregates commit again or are loaded past the cache. The check says so of a field that is
 * never null, whether the schema requires it or not, and of a computed one; a nullable field nobody has set is null
 * (#10332).
 */
class SnapshotsStayCompatibilityTest {
    private val nullable = mapOf("type" to listOf("string", "null"))
    private val urgent = mapOf("type" to "boolean")
    private val money = mapOf("\$ref" to "#/\$defs/shop.Money")

    /** A state that holds money in a value, a list, a map and one of two alternatives. */
    private fun service(vararg state: Pair<String, Any?>, held: Map<String, Any?> = emptyMap()): Manifest = BASELINE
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
        .def("shop.Money", schema("amount" to INTEGER, *held.toList().toTypedArray()))

    private fun Manifest.snapshots(enabled: Boolean = true, revision: Int = 1): Manifest =
        cart { it.copyWith(snapshot = SnapshotManifest(enabled, revision)) }

    private fun changesOfState(baseline: Manifest, current: Manifest): List<String> =
        ManifestCompatibility.compare(baseline, current).changes
            .filter { it.path.startsWith("$CART.state") }.map { it.toString() }

    private fun stays(path: String, revision: Int = 2): String =
        "ADDITIVE $CART.state.$path: optional field added: stored snapshots stay without it until their aggregates " +
            "commit again or are loaded past the cache, and a query takes it as null there: one by its value misses " +
            "them; write @AggregateRoot(stateRevision = $revision) to have them written again"

    /** A field the schema requires: a break at any state revision, whose snapshots lack it all the same. */
    private fun breaks(path: String): String =
        "BREAKING $CART.state.$path: required field added: stored snapshots stay without it until their aggregates " +
            "commit again or are loaded past the cache, and a query takes it as null there: one by its value misses " +
            "them; write @AggregateRoot(stateRevision = 2) to have them written again; the change stays breaking, as " +
            "the state read's clients and the snapshot query's clients and the subscribers of its published stream " +
            "read the state"

    private fun refused(path: String): String =
        "BREAKING $CART.state.$path: alternative no longer accepted: the state read's clients and the snapshot query's " +
            "clients and the subscribers of its published stream read the state, which a new state revision does not " +
            "change"

    private fun plain(path: String): String = "ADDITIVE $CART.state.$path: optional field added"

    @TestFactory
    fun `a field added to a state names the state revision to write unless it is null until it is set`(): List<DynamicTest> {
        val computed = mapOf("type" to "integer", "readOnly" to true)
        val before = service()
        return listOf(
            Triple("a field", before to service("urgent" to urgent), listOf(stays("urgent"))),
            Triple("a computed one", before to service("count" to computed), listOf(stays("count"))),
            Triple("a value", before to service("fee" to money), listOf(stays("fee"))),
            Triple(
                "in a value type, wherever the state holds it",
                before to service(held = mapOf("currency" to STRING)),
                listOf("total", "parts[]", "byName{}", "paid.anyOf[0]").map { stays("$it.currency") },
            ),
            Triple(
                "a computed one that may be null",
                before to service("last" to nullable + ("readOnly" to true)),
                listOf(stays("last")),
            ),
            Triple("a nullable field", before to service("note" to nullable), listOf(plain("note"))),
            Triple(
                "a nullable one in a value type",
                before to service(held = mapOf("note" to nullable)),
                listOf("total", "parts[]", "byName{}", "paid.anyOf[0]").map { plain("$it.note") },
            ),
            Triple(
                "at a later state revision",
                before.snapshots(revision = 4) to service("urgent" to urgent).snapshots(revision = 4),
                listOf(stays("urgent", revision = 5)),
            ),
            Triple(
                "with the state revision raised",
                before to service("urgent" to urgent).snapshots(revision = 2),
                listOf(plain("urgent")),
            ),
            Triple(
                "with no snapshots",
                before.snapshots(enabled = false) to service("urgent" to urgent).snapshots(enabled = false),
                listOf(plain("urgent")),
            ),
            Triple(
                "with snapshots until now",
                before to service("urgent" to urgent).snapshots(enabled = false),
                listOf(plain("urgent")),
            ),
            Triple(
                "with snapshots from now on",
                before.snapshots(enabled = false) to service("urgent" to urgent),
                listOf(plain("urgent")),
            ),
        ).map { (name, sides, expected) ->
            dynamicTest(name) {
                changesOfState(sides.first, sides.second).assert().containsExactlyInAnyOrderElementsOf(expected)
            }
        }
    }

    /** A state as most are written: its properties in the class body, each of which Wow's JSON always writes. */
    class BodyState {
        var checkouts: Int = 0
            private set

        var urgent: Boolean = false
            private set

        var note: String? = null
            private set
    }

    /** A state read through its constructor, whose parameter without a default no stored snapshot may lack. */
    data class ConstructorState(val checkouts: Int = 0, val urgent: Boolean = false, val opened: Boolean)

    data class Price(val amount: Long, val currency: String, val rounded: Boolean = false)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(Payment.Card::class, name = "card"),
        JsonSubTypes.Type(Payment.Transfer::class, name = "transfer"),
    )
    sealed interface Payment {
        /** Held by its union alone, so the build writes its fields within the union, not in a definition of its own. */
        data class Card(
            val price: Price?,
            val note: String?,
            val urgent: Boolean = false,
            val opened: Boolean,
        ) : Payment

        data class Transfer(val account: String) : Payment
    }

    class HoldingState {
        var total: Price = Price(0, "EUR")
        var parts: List<Price> = emptyList()
        var discount: Price? = null
        var payment: Payment = Payment.Transfer("a")
    }

    /** A state that holds the union twice, once with `null` beside its subtypes. */
    class RefundedState {
        var payment: Payment = Payment.Transfer("a")
        var refund: Payment? = null
    }

    private val card = Payment.Card::class.java

    /** Where [RefundedState] holds a [card]. */
    private val refunded = listOf("payment.anyOf[0]", "refund.anyOf[1]")

    /** A service whose cart has the state [type], its schema as the build writes it. */
    private fun generated(type: Class<*>): Manifest {
        val written = SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(type))
        return BASELINE.copyWith(defs = BASELINE.defs + written.defs)
            .def("shop.CartState", SchemaIntrospectorFixtures.defOf(written, type))
    }

    /** This service with no [property] in [type], wherever the build writes [type]: in a definition or where it is held. */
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

    @TestFactory
    fun `a field added to a state's class names the state revision to write, whatever the schema makes of it`(): List<DynamicTest> {
        val held = listOf("total", "parts[]", "discount", "payment.anyOf[0].price")
        return listOf(
            Triple(BodyState::class.java, BodyState::class.java to "urgent", listOf(breaks("urgent"))),
            Triple(BodyState::class.java, BodyState::class.java to "note", listOf(plain("note"))),
            Triple(ConstructorState::class.java, ConstructorState::class.java to "urgent", listOf(stays("urgent"))),
            Triple(ConstructorState::class.java, ConstructorState::class.java to "opened", listOf(breaks("opened"))),
            Triple(HoldingState::class.java, Price::class.java to "rounded", held.map { stays("$it.rounded") }),
            Triple(HoldingState::class.java, Price::class.java to "currency", held.map { breaks("$it.currency") }),
            Triple(HoldingState::class.java, card to "opened", listOf(breaks("payment.anyOf[0].opened"))),
            Triple(RefundedState::class.java, card to "opened", refunded.map { breaks("$it.opened") }),
            // The other forms of a type id, and a type of one subtype beside null.
            Triple(
                GrowArrayTwoHolder::class.java,
                GrowArrayTwo.Card::class.java to "number",
                listOf(breaks("payment.anyOf[1][1].number")),
            ),
            Triple(
                GrowObjectTwoHolder::class.java,
                GrowObjectTwo.Card::class.java to "number",
                listOf(breaks("payment.anyOf[1].card.number")),
            ),
            Triple(
                GrowNullableOneHolder::class.java,
                GrowPropertyOne.Card::class.java to "number",
                listOf(breaks("payment.anyOf[1].number")),
            ),
        ).map { (state, added, expected) ->
            val (type, property) = added
            dynamicTest("${type.simpleName}.$property of ${state.simpleName}") {
                val current = generated(state)
                changesOfState(current.without(type, property), current)
                    .assert().containsExactlyInAnyOrderElementsOf(expected)
            }
        }
    }

    @TestFactory
    fun `a field added to a subtype is named beside what else breaks the subtype`(): List<DynamicTest> {
        val union = "paid" to mapOf("anyOf" to listOf(mapOf("\$ref" to "#/\$defs/shop.Card"), STRING))
        fun paidBy(card: Map<String, Any?>): Manifest = service(union).def("shop.Card", card)
        val before = paidBy(schema("price" to INTEGER, "note" to nullable))
        val retyped = schema("price" to STRING, "note" to nullable, "opened" to urgent, required = listOf("opened"))

        // [state] before and after its card loses a field and gains another.
        fun changed(state: Class<*>): Pair<Manifest, Manifest> =
            generated(state).let { it.without(card, "urgent") to it.without(card, "note") }
        return listOf(
            Triple(
                "a field removed",
                before to paidBy(schema("price" to INTEGER, "urgent" to urgent)),
                mapOf("paid.anyOf[0]" to stays("paid.anyOf[0].urgent")),
            ),
            Triple(
                "a field retyped",
                before to paidBy(retyped),
                mapOf("paid.anyOf[0]" to breaks("paid.anyOf[0].opened")),
            ),
            Triple(
                "a field removed of a subtype written within its union",
                changed(HoldingState::class.java),
                mapOf("payment.anyOf[0]" to stays("payment.anyOf[0].urgent")),
            ),
            Triple(
                "a field removed of a subtype written within a union held twice",
                changed(RefundedState::class.java),
                refunded.associateWith { stays("$it.urgent") },
            ),
        ).map { (name, sides, named) ->
            dynamicTest(name) {
                changesOfState(sides.first, sides.second).assert().containsExactlyInAnyOrderElementsOf(
                    named.flatMap { (subtype, line) ->
                        listOf(refused(subtype), line, "ADDITIVE $CART.state.$subtype: alternative added")
                    },
                )
            }
        }
    }

    @Test
    fun `a field a type's one subtype gains is named when the type gains a second subtype too`() {
        changesOfState(
            generated(GrowPropertyOneHolder::class.java).without(GrowPropertyOne.Card::class.java, "number"),
            generated(GrowPropertyTwoHolder::class.java),
        ).assert().contains(breaks("payment.anyOf[1].number"))
    }

    @Test
    fun `a damaged alternative of a state in the baseline is told with its remedy, and recorded over`(
        @TempDir directory: File,
    ) {
        fun subtype(kind: String) = schema("kind" to mapOf("const" to kind), required = listOf("kind"))
        val union = listOf(subtype("card"), subtype("bank"))
        val damaged = listOf(union[0], union[1] + ("properties" to listOf("kind")))
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/baseline.txt")
        Baseline.of(service("paid" to mapOf("anyOf" to damaged)), 10).write(baseline)
        ManifestJson.write(service("paid" to mapOf("anyOf" to union)), current)
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, false, report, "shop-server")
        }.message.assert().contains("baseline.json", "properties", "-Pwow.manifest.allowBreaking")
        ManifestTools.recordBaseline(current, baseline, true, report, "shop-server", discardHistory = true)
        ManifestTools.checkCompatibility(baseline, current, report, "shop-server").assert().isZero()
    }

    @Test
    fun `a subtype taken away from a state's value is no field added, and still breaks`() {
        // The one that stays holds all its fields and one more, which is never null.
        val wallet = schema("amount" to INTEGER, "id" to STRING, required = listOf("id"))
        changesOfState(
            service("paid" to mapOf("anyOf" to listOf(money, wallet))),
            service("paid" to mapOf("anyOf" to listOf(wallet))),
        ).assert().containsExactly(refused("paid.anyOf[0]"))
    }

    @Test
    fun `an event's field that is never null says nothing of snapshots`() {
        val event = schema("productId" to STRING, "quantity" to INTEGER, required = listOf("productId"))
        ManifestCompatibility.compare(BASELINE, BASELINE.def("shop.ItemAdded", event)).changes.map { it.toString() }
            .assert().containsExactly("ADDITIVE $CART.events[ItemAdded].schema.quantity: optional field added")
    }

    @Test
    fun `recording such a field as the baseline warns of it`(@TempDir directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val warnings = mutableListOf<String>()
        fun record(manifest: Manifest) {
            ManifestJson.write(manifest, current)
            val report = File(directory, "build/baseline.txt")
            ManifestTools.recordBaseline(current, baseline, false, report, "shop-server", warn = { warnings += it })
        }
        record(service())
        record(service("note" to nullable))
        warnings.assert().isEmpty()
        record(service("note" to nullable, "urgent" to urgent))
        warnings.assert().containsExactly(stays("urgent").removePrefix("ADDITIVE "))
    }

    @Test
    fun `recording such a field the schema requires as the baseline warns of it too`(@TempDir directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val warnings = mutableListOf<String>()
        fun record(manifest: Manifest) {
            ManifestJson.write(manifest, current)
            val report = File(directory, "build/baseline.txt")
            ManifestTools.recordBaseline(current, baseline, true, report, "shop-server", warn = { warnings += it })
        }
        val after = generated(BodyState::class.java)
        record(after.without(BodyState::class.java, "urgent"))
        warnings.assert().isEmpty()
        record(after)
        warnings.assert().containsExactly(breaks("urgent").removePrefix("BREAKING "))
    }

    private val readers =
        "the state read's clients and the snapshot query's clients and the subscribers of its published stream"

    private fun keepsName(path: String, target: String, queryPath: String, revision: Int = 2): String =
        "BREAKING $CART.state.$path: field renamed to $target (its query alias keeps queries by $queryPath, not the " +
            "name the JSON carries): stored snapshots keep the old name until their aggregates commit again or are " +
            "loaded past the cache, and a query by either name takes the field as null there: one by its value misses " +
            "them; write @AggregateRoot(stateRevision = $revision) to have them written again; the change stays " +
            "breaking, as $readers read the state"

    private fun keepsNull(path: String, change: String, revision: Int = 2): String =
        "BREAKING $CART.state.$path: $change: stored snapshots that hold null keep it until their aggregates commit " +
            "again, and a query by its value misses them; write @AggregateRoot(stateRevision = $revision) to have " +
            "them written again; the change stays breaking, as $readers read the state"

    private fun readersOnly(path: String, change: String): String =
        "BREAKING $CART.state.$path: $change: $readers read the state, which a new state revision does not change"

    private fun rebuilt(path: String, change: String, revision: Int = 2): String =
        "BREAKING $CART.state.$path: $change: snapshots are rebuilt at state revision $revision, but $readers read " +
            "the state"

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

    class BodyNonNullNoteState {
        var checkouts: Int = 0
            private set

        var urgent: Boolean = false
            private set

        var note: String = ""
            private set
    }

    data class NullableDefaultState(val note: String? = null)

    data class NonNullDefaultState(val note: String = "")

    data class NullableNoDefaultState(val note: String?)

    data class NonNullNoDefaultState(val note: String)

    enum class OrderStatus { OPEN, CLOSED }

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

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(NarrowedPayment.Card::class, name = "card"),
        JsonSubTypes.Type(NarrowedPayment.Transfer::class, name = "transfer"),
    )
    sealed interface NarrowedPayment {
        data class Card(
            val price: Price?,
            val note: String,
            val urgent: Boolean = false,
            val opened: Boolean,
        ) : NarrowedPayment

        data class Transfer(val account: String) : NarrowedPayment
    }

    class NarrowedSubtypeState {
        var total: Price = Price(0, "EUR")
        var parts: List<Price> = emptyList()
        var discount: Price? = null
        var payment: NarrowedPayment = NarrowedPayment.Transfer("a")
    }

    class NarrowedSubtypeBrokenState {
        var total: Price = Price(0, "EUR")
        var parts: List<Price> = emptyList()
        var discount: Price? = null
        var payment: NarrowedPayment = NarrowedPayment.Transfer("a")
    }

    private fun stateCases(rows: List<Triple<String, Pair<Manifest, Manifest>, List<String>>>): List<DynamicTest> =
        rows.map { (name, sides, expected) ->
            dynamicTest(name) {
                changesOfState(sides.first, sides.second).assert().containsExactlyInAnyOrderElementsOf(expected)
            }
        }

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
                    generated(BodyState::class.java) to generated(BodyNonNullNoteState::class.java),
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
            ),
        )

    @TestFactory
    fun `generated polymorphic and reference states narrowed from null name the state revision`(): List<DynamicTest> =
        stateCases(
            listOf(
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
                    generated(HoldingState::class.java) to generated(NarrowedSubtypeState::class.java),
                    listOf(
                        keepsNull("payment.anyOf[0].note", "field made required"),
                        keepsNull("payment.anyOf[0].note", "type narrowed from [null, string] to [string]"),
                    ),
                ),
                Triple(
                    "subtype field narrowed from null is named beside another break in the subtype",
                    generated(HoldingState::class.java) to generated(NarrowedSubtypeBrokenState::class.java)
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
        val beforeEvent = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "note" to nullable, required = listOf("productId")),
        )
        val afterEvent = BASELINE.def(
            "shop.ItemAdded",
            schema("productId" to STRING, "note" to STRING, required = listOf("productId")),
        )
        ManifestCompatibility.compare(beforeEvent, afterEvent).changes.map { it.toString() }.assert().containsExactly(
            "UNREADABLE $CART.events[ItemAdded].schema.note: type narrowed from [null, string] to [string]: its " +
                "records stored at revision 1 no longer read as written. Raise the event's @Revision, with its " +
                "@Upgrade from revision 1",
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

        record(generated(BodyState::class.java))
        record(generated(BodyNonNullNoteState::class.java))
        warnings.assert().containsExactlyInAnyOrder(
            keepsNull("note", "field made required").removePrefix("BREAKING "),
            keepsNull("note", "type narrowed from [null, string] to [string]").removePrefix("BREAKING "),
        )

        record(generated(BodyState::class.java).snapshots(revision = 2))
        record(generated(BodyNonNullNoteState::class.java).snapshots(revision = 3))
        warnings.assert().isEmpty()
    }
}
