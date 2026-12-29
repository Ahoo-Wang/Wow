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

    private fun Manifest.fingerprint(value: String?): Manifest =
        cart { it.copyWith(state = it.state.copyWith(fingerprint = value)) }

    private fun keepShape(revision: Int = 2): String =
        "the state's JSON shape changed at state revision ${revision - 1}: stored snapshots keep the earlier shape " +
            "until their aggregates commit again or are loaded past the cache, and snapshot queries answer " +
            "Wow-Freshness: behind while any is left; leave it if that will do, or " +
            "write @AggregateRoot(stateRevision = $revision) to have them written again"

    private fun keepShapeLine(revision: Int = 2): String =
        "ADDITIVE $CART.snapshot.stateRevision: ${keepShape(revision)}"

    @TestFactory
    @Suppress("LongMethod") // Full state-fingerprint warning matrix.
    fun `a moved state fingerprint warns unless another state change already names a state revision or snapshots stay off`():
        List<DynamicTest> {
        val before = service()
        val withNullable = service("note" to nullable).fingerprint("b")
        val withUrgent = service("urgent" to urgent).fingerprint("b")
        val removed = BASELINE.def("shop.CartState", schema()).fingerprint("b")
        val readers =
            "the state read's clients and the snapshot query's clients and the subscribers of its published stream"
        return listOf(
            Triple(
                "nullable field added with moved fingerprint at revision 1",
                before to withNullable,
                listOf(plain("note"), keepShapeLine(2)),
            ),
            Triple(
                "nullable field added with moved fingerprint at revision 4",
                before.snapshots(revision = 4) to withNullable.snapshots(revision = 4),
                listOf(plain("note"), keepShapeLine(5)),
            ),
            Triple(
                "never-null field added with moved fingerprint keeps only its existing rewrite notice",
                before to withUrgent,
                listOf(stays("urgent")),
            ),
            Triple(
                "field removed with moved fingerprint reports the break and the shape notice",
                BASELINE to removed,
                listOf(
                    "BREAKING $CART.state.items: field removed: $readers read the state, which a new state revision " +
                        "does not change",
                    keepShapeLine(2),
                ),
            ),
            Triple(
                "state revision raised suppresses the shape notice",
                before to withNullable.snapshots(revision = 2),
                listOf(
                    "ADDITIVE $CART.snapshot.stateRevision: state revision raised from 1 to 2",
                    plain("note"),
                ),
            ),
            Triple(
                "state revision lowered suppresses the shape notice",
                before.snapshots(revision = 2) to withNullable,
                listOf(
                    "BREAKING $CART.snapshot.stateRevision: state revision lowered from 2 to 1",
                    plain("note"),
                ),
            ),
            Triple(
                "snapshots disabled on both sides suppresses the shape notice",
                before.snapshots(enabled = false) to withNullable.snapshots(enabled = false),
                listOf(plain("note")),
            ),
            Triple(
                "snapshots disabled now suppresses the shape notice",
                before to withNullable.snapshots(enabled = false),
                listOf("BREAKING $CART.snapshot: snapshots disabled", plain("note")),
            ),
            Triple(
                "snapshots enabled now suppresses the shape notice",
                before.snapshots(enabled = false) to withNullable,
                listOf("ADDITIVE $CART.snapshot: snapshots enabled", plain("note")),
            ),
            Triple(
                "null baseline fingerprint suppresses the shape notice",
                before.fingerprint(null) to withNullable,
                listOf(plain("note")),
            ),
            Triple(
                "null current fingerprint suppresses the shape notice",
                before to withNullable.fingerprint(null),
                listOf(plain("note")),
            ),
            Triple(
                "null fingerprints on both sides suppress the shape notice",
                before.fingerprint(null) to withNullable.fingerprint(null),
                listOf(plain("note")),
            ),
        ).map { (name, sides, expected) ->
            dynamicTest(name) {
                ManifestCompatibility.compare(sides.first, sides.second).changes.map { it.toString() }
                    .assert().containsExactlyInAnyOrderElementsOf(expected)
            }
        }
    }

    class NotelessState {
        var count: Int = 0
    }

    class NotedState {
        var count: Int = 0
        var note: String? = null
    }

    enum class StatusV1 { OPEN }

    enum class StatusV2 { OPEN, CLOSED }

    class StatusV1State {
        var status: StatusV1 = StatusV1.OPEN
    }

    class StatusV2State {
        var status: StatusV2 = StatusV2.OPEN
    }

    class NullableToNonNullBefore {
        var note: String? = null
    }

    class NullableToNonNullAfter {
        var note: String = ""
    }

    class ReorderedA {
        var first: String = ""
        var second: Int = 0
    }

    class ReorderedB {
        var second: Int = 0
        var first: String = ""
    }

    private fun introspected(type: Class<*>): Manifest =
        SchemaIntrospector(javaClass.classLoader).complete(SchemaIntrospectorFixtures.stateFragment(type))

    private fun Manifest.planFingerprint(): String? = contexts.single().aggregates.single().state.fingerprint

    @Test
    fun `real state classes through SchemaIntrospector emit the shape notice only when their fingerprint moves`() {
        val planRevision = "contexts[shop].aggregates[plan].snapshot.stateRevision"
        val planNotice = "ADDITIVE $planRevision: ${keepShape(2)}"

        // Nullable field added -> fingerprint moves, no field-level rewrite notice -> emits shape notice.
        ManifestCompatibility.compare(
            introspected(NotelessState::class.java),
            introspected(NotedState::class.java),
        ).changes.map { it.toString() }.assert().contains(planNotice)

        // Enum constant added -> fingerprint moves, breaking for readers -> emits shape notice too.
        ManifestCompatibility.compare(
            introspected(StatusV1State::class.java),
            introspected(StatusV2State::class.java),
        ).changes.map { it.toString() }.assert().contains(planNotice)

        // Polymorphic subtype added -> fingerprint moves -> emits shape notice.
        ManifestCompatibility.compare(
            introspected(GrowPropertyOneHolder::class.java),
            introspected(GrowPropertyTwoHolder::class.java),
        ).changes.map { it.toString() }.assert().contains(planNotice)

        // Reference nullability narrowed (String? -> String): fingerprint stays the same and snapshotsKeepNull names it.
        val nullableNote = introspected(NullableToNonNullBefore::class.java)
        val nonNullNote = introspected(NullableToNonNullAfter::class.java)
        nullableNote.planFingerprint().assert().isNotNull()
        nonNullNote.planFingerprint().assert().isEqualTo(nullableNote.planFingerprint())
        ManifestCompatibility.compare(nullableNote, nonNullNote).changes.map { it.toString() }.assert()
            .anyMatch { "aggregates[plan].state.note: " in it && "write @AggregateRoot(stateRevision = 2)" in it }
            .noneMatch { it.startsWith("ADDITIVE $planRevision:") }

        // Properties reordered: fingerprint stays the same, no changes at all.
        ManifestCompatibility.compare(
            introspected(ReorderedA::class.java),
            introspected(ReorderedB::class.java),
        ).changes.assert().isEmpty()
    }

    @Test
    fun `recording a nullable field added to a state's class warns that snapshots keep the earlier shape`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val warnings = mutableListOf<String>()
        listOf(NotelessState::class.java, NotedState::class.java).forEach { type ->
            ManifestJson.write(introspected(type), current)
            ManifestTools.recordBaseline(
                current,
                baseline,
                false,
                File(directory, "build/baseline.txt"),
                "shop-server",
                warn = { warnings += it },
            )
        }
        warnings.assert().containsExactly("contexts[shop].aggregates[plan].snapshot.stateRevision: ${keepShape(2)}")
    }
}
