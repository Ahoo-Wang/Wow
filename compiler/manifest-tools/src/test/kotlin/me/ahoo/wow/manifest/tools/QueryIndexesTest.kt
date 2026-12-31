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

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.Access
import me.ahoo.wow.api.query.annotation.QueryIndex
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AccessAttributeManifest.Type.STRING
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.schema.QueryIndexes
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.store.StorageNames
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.random.Random

/** The `x-wow-index` of a state schema ([QueryIndexes]) and the checks behind it. */
class QueryIndexesTest {
    data class Address(val city: String, val zip: String)

    data class Line(val sku: String)

    @QueryIndex(on = "ownerId", with = ["lastEventTime"])
    @QueryIndex(name = "by_city", on = "state.address.city", with = ["state.shipping.zip", "state.lines.sku"])
    data class OrderState(
        @field:QueryIndex(with = ["state.createdAt"])
        @field:QueryIndex(with = ["tenantId", "aggregateId", "version", "spaceId", "deleted", "operator.id"])
        val status: String,
        val createdAt: Long,
        @field:QueryIndex
        @JsonProperty("buyer")
        val buyerName: String,
        val address: Address,
        val shipping: Address?,
        val lines: List<Line>,
        @get:QueryIndex(name = "by_first_event", with = ["firstEventTime"])
        val note: String,
    )

    @Test
    fun `the state schema should carry its indexes`() {
        state(OrderState::class.java)["x-wow-index"].assert().isEqualTo(
            listOf(
                index("ix_order_owner_id_last_event_time", "ownerId", "lastEventTime"),
                index("by_city", "state.address.city", "state.shipping.zip", "state.lines.sku"),
                index("ix_order_state_buyer", "state.buyer"),
                index("by_first_event", "state.note", "firstEventTime"),
                index("ix_order_state_status_state_created_at", "state.status", "state.createdAt"),
                index(
                    "ix_order_state_status_tenant_id_aggregate_id_version__0d3b76171",
                    "state.status",
                    "tenantId",
                    "aggregateId",
                    "version",
                    "spaceId",
                    "deleted",
                    "operator.id",
                ),
            ),
        )
    }

    data class Unindexed(val status: String)

    @Test
    fun `a state without indexes should have no index keyword`() {
        state(Unindexed::class.java).containsKey("x-wow-index").assert().isFalse()
    }

    @Test
    fun `a derived name should be deterministic and fit a PostgreSQL identifier`() {
        val keys = listOf("state.aVeryLongPropertyName", "state.anotherVeryLongPropertyName", "lastEventTime")
        val name = QueryIndexes.defaultName("purchaseOrder", keys)
        name.assert().isEqualTo(QueryIndexes.defaultName("purchaseOrder", keys)).hasSize(StorageNames.MAX_LENGTH)
        name.assert().startsWith("ix_purchase_order_state_a_very_long_property_name_")
        QueryIndexes.defaultName("purchaseOrder", keys.reversed()).assert().isNotEqualTo(name)
        QueryIndexes.defaultName("cart", listOf("state.items")).assert().isEqualTo("ix_cart_state_items")
    }

    @Test
    fun `a shortened derived query index name must never collide with an unshortened derived name`() {
        val longKeys = listOf(
            "state.status",
            "tenantId",
            "aggregateId",
            "version",
            "spaceId",
            "deleted",
            "operator.id",
        )
        val shortened = QueryIndexes.defaultName("order", longKeys)
        // The field whose index once took the shortened name, when the hash was joined by a single `_`.
        val lookalike = "status_tenant_id_aggregate_id_version_s_d3b76171"
        QueryIndexes.defaultName("order", listOf("state.$lookalike")).assert()
            .isEqualTo("ix_order_state_$lookalike").isNotEqualTo(shortened)
        assertNoWholeName(shortened)
    }

    @Test
    fun `property - a derived name is whole or shortened, and no shortened one is a whole one`() {
        val random = Random(20261231L)
        var shortenedNames = 0
        repeat(2_000) {
            val keys = List(random.nextInt(1, 6)) { "state." + randomWords(random).joinToString(".") }
            val whole = "ix_order_" + keys.joinToString("_") { it.replace('.', '_') }
            val name = QueryIndexes.defaultName("order", keys)
            if (whole.length <= StorageNames.MAX_LENGTH) {
                name.assert().isEqualTo(whole)
                WHOLE_NAME.matches(name).assert().describedAs(name).isTrue()
            } else {
                shortenedNames++
                name.length.assert().describedAs(name).isLessThanOrEqualTo(StorageNames.MAX_LENGTH)
                assertNoWholeName(name)
            }
        }
        // Both kinds were seen, or the property says nothing.
        shortenedNames.assert().isBetween(200, 1_800)
    }

    /** [shortened] has not the shape of a whole name, and the field it spells out has an index of another name. */
    private fun assertNoWholeName(shortened: String) {
        WHOLE_NAME.matches(shortened).assert().describedAs(shortened).isFalse()
        val field = shortened.removePrefix("ix_order_state_")
        field.assert().isNotEqualTo(shortened)
        QueryIndexes.defaultName("order", listOf("state.$field")).assert().isNotEqualTo(shortened)
    }

    private fun randomWords(random: Random): List<String> = List(random.nextInt(1, 4)) {
        ('a'..'z').random(random) + String(CharArray(random.nextInt(0, 9)) { HEX_DIGITS.random(random) })
    }

    @QueryIndex(with = ["lastEventTime"])
    data class ClassIndexWithoutOn(val status: String)

    @Test
    fun `a class-level index should name its leading key`() {
        failure(ClassIndexWithoutOn::class.java).assert()
            .isEqualTo(
                "@QueryIndex on the state class ${ClassIndexWithoutOn::class.java.name} must name its leading key in on."
            )
    }

    data class PropertyIndexWithOn(@field:QueryIndex(on = "ownerId") val status: String)

    @Test
    fun `a property index should be led by its property`() {
        failure(PropertyIndexWithOn::class.java).assert().isEqualTo(
            "@QueryIndex on ${PropertyIndexWithOn::class.java.name}.status: the property leads the index, so on " +
                "stays empty; list further keys in with.",
        )
    }

    data class UnknownStateKey(@field:QueryIndex(with = ["state.missing"]) val status: String)

    @QueryIndex(on = "operator")
    data class RemovedSystemField(val status: String)

    @QueryIndex(on = "state.address.street")
    data class UnknownNestedKey(val address: Address)

    @QueryIndex(on = "state.address.")
    data class EmptySegment(val address: Address)

    @Test
    fun `every key should be a known logical path`() {
        val known = "a key is one of tenantId, aggregateId, version, ownerId, spaceId, deleted, firstEventTime, " +
            "lastEventTime, operator.id, operator.tenantId, operator.actedElsewhere, firstOperator.id, " +
            "firstOperator.tenantId, firstOperator.actedElsewhere, an access.<name> its aggregate declares, or a " +
            "state.* path of the state schema."
        failure(UnknownStateKey::class.java).assert().isEqualTo(
            "@QueryIndex(state.status, state.missing) of ${UnknownStateKey::class.java.name} has the unknown key " +
                "[state.missing]: $known",
        )
        failure(RemovedSystemField::class.java).assert().contains("has the unknown key [operator]")
        failure(UnknownNestedKey::class.java).assert().contains("has the unknown key [state.address.street]")
        failure(EmptySegment::class.java).assert().contains("has the unknown key [state.address.]")
    }

    data class TaggedState(@field:QueryIndex(with = ["tags"]) val status: String)

    @QueryIndex(on = "operator.id", with = ["firstOperator.tenantId", "operator.actedElsewhere"])
    data class OperatorKeys(val status: String)

    @QueryIndex(on = "access.region", with = ["lastEventTime"])
    data class RegionKeys(val status: String)

    /** [RegionKeys] whose aggregate declares the attribute: its state carries the `@Access` member the fragment lists. */
    @QueryIndex(on = "access.region", with = ["lastEventTime"])
    data class DeclaredRegionKeys(val status: String) {
        @Access fun region(): String = status
    }

    @Test
    fun `a key is a field of the snapshot query model, and tags, which it has not, is refused`() {
        failure(TaggedState::class.java).assert().contains("has the unknown key [tags]")
        state(OperatorKeys::class.java)["x-wow-index"].assert().isEqualTo(
            listOf(
                index(
                    "ix_order_operator_id_first_operator_tenant_id_operat__05d69b33c",
                    "operator.id",
                    "firstOperator.tenantId",
                    "operator.actedElsewhere",
                ),
            ),
        )
    }

    @Test
    fun `an access attribute is a key where the aggregate declares it`() {
        val declared = QueryKeywordsTest.fragment(DeclaredRegionKeys::class.java).let { fragment ->
            val context = fragment.contexts.single()
            fragment.copyWith(
                contexts = listOf(
                    context.copyWith(
                        aggregates = context.aggregates.map {
                            it.copyWith(access = listOf(AccessAttributeManifest("region", STRING)))
                        },
                    ),
                ),
            )
        }
        SchemaIntrospectorFixtures.defOf(
            introspector.complete(declared),
            DeclaredRegionKeys::class.java
        )["x-wow-index"].assert()
            .isEqualTo(listOf(index("ix_order_access_region_last_event_time", "access.region", "lastEventTime")))
        failure(RegionKeys::class.java).assert().contains("has the unknown key [access.region]")
    }

    data class TwigState(@field:QueryIndex @JsonProperty("first twig") val firstTwig: String)

    @QueryIndex(on = "state.status", with = ["state.first twig"])
    data class WrittenTwig(val status: String, @JsonProperty("first twig") val firstTwig: String)

    @Test
    fun `a key whose segment no query path reads is refused, from a property's name or written`() {
        // A path reads `first twig` as no segment: the start would refuse the key, so the build does.
        failure(TwigState::class.java).assert()
            .contains("has the key [state.first twig], whose segment [first twig] no query path reads")
        failure(WrittenTwig::class.java).assert()
            .contains("has the key [state.first twig], whose segment [first twig] no query path reads")
    }

    data class RepeatedKey(@field:QueryIndex(name = "twice", with = ["state.status"]) val status: String)

    @Test
    fun `an index should not repeat a key`() {
        failure(RepeatedKey::class.java).assert()
            .isEqualTo("@QueryIndex(twice) of ${RepeatedKey::class.java.name} repeats the key state.status.")
    }

    @QueryIndex(name = "by_status", on = "state.status")
    data class DuplicateName(@field:QueryIndex(name = "by_status", with = ["ownerId"]) val status: String)

    @QueryIndex(name = "by_status", on = "state.status")
    data class AnotherState(val status: String)

    @Test
    fun `index names should be unique within a context`() {
        failure(DuplicateName::class.java).assert()
            .isEqualTo(
                "The query index name by_status is declared twice in the context shop: by shop.order and shop.order."
            )
        val twoAggregates = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        aggregate("order", AnotherState::class.java),
                        aggregate("cart", DuplicateNameFree::class.java),
                    ),
                ),
                // Another context may use the same name.
                ContextManifest(name = "billing", aggregates = listOf(aggregate("invoice", AnotherState2::class.java))),
            ),
        )
        assertThrows<IllegalStateException> { introspector.complete(twoAggregates) }.message.assert()
            .isEqualTo(
                "The query index name by_status is declared twice in the context shop: by shop.order and shop.cart."
            )
    }

    @QueryIndex(name = "by_status", on = "state.status")
    data class DuplicateNameFree(val status: String)

    @QueryIndex(name = "by_status", on = "state.status")
    data class AnotherState2(val status: String)

    @Test
    fun `the same index name should be allowed in another context`() {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(name = "shop", aggregates = listOf(aggregate("order", AnotherState::class.java))),
                ContextManifest(name = "billing", aggregates = listOf(aggregate("invoice", AnotherState2::class.java))),
            ),
        )
        val completed = introspector.complete(manifest)
        listOf(AnotherState::class.java, AnotherState2::class.java).forEach { state ->
            SchemaIntrospectorFixtures.defOf(completed, state)["x-wow-index"].assert().isEqualTo(
                listOf(index("by_status", "state.status"))
            )
        }
    }

    @Test
    fun `an indexed state should be the state of one aggregate`() {
        val shared = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        aggregate("order", Unindexed::class.java),
                        aggregate("cart", Unindexed::class.java)
                    ),
                ),
                ContextManifest(
                    name = "billing",
                    aggregates = listOf(aggregate("invoice", AnotherState::class.java)),
                ),
                ContextManifest(
                    name = "audit",
                    aggregates = listOf(aggregate("record", AnotherState::class.java)),
                ),
            ),
        )
        assertThrows<IllegalStateException> { introspector.complete(shared) }.message.assert().isEqualTo(
            "The state ${AnotherState::class.java.name} declares query indexes, so it is the state of one aggregate " +
                "only, but billing.invoice and audit.record share it.",
        )
    }

    data class Nested(@field:QueryIndex val city: String)

    data class HoldsNested(val nested: Nested)

    @QueryIndex(on = "state.city")
    data class IndexedValue(val city: String)

    data class HoldsIndexedValue(val value: IndexedValue)

    @Test
    fun `only a state should declare an index`() {
        failure(HoldsNested::class.java).assert().isEqualTo(
            "@QueryIndex on ${Nested::class.java.name}.city: only a property of an aggregate state class leads a " +
                "query index; declare it on the state class instead, with on = \"state.<path>\".",
        )
        failure(HoldsIndexedValue::class.java).assert().isEqualTo(
            "@QueryIndex on ${IndexedValue::class.java.name}: only an aggregate state class declares a query index.",
        )
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"))
    sealed interface Payment

    data class Card(val last4: String) : Payment

    @QueryIndex(on = "state.payment.last4")
    data class PaidState(val payment: Payment)

    @QueryIndex(on = "state.payment.number")
    data class UnknownTupleKey(val payment: Payment)

    @Test
    fun `a key may run through a tuple's positions, as a query reads them as the array's items`() {
        // A type id of include = WRAPPER_ARRAY writes [id, value]: the value stands at a position (prefixItems).
        state(PaidState::class.java)["x-wow-index"].assert()
            .isEqualTo(listOf(index("ix_order_state_payment_last4", "state.payment.last4")))
        failure(UnknownTupleKey::class.java).assert().contains("has the unknown key [state.payment.number]")
    }

    @Test
    fun `a tuple's positions are walked whatever follows them`() {
        val defs = mapOf(
            "tuple" to mapOf(
                "properties" to mapOf(
                    "pair" to mapOf(
                        "type" to "array",
                        "prefixItems" to listOf(mapOf("type" to "string"), mapOf("\$ref" to schemaRef("code"))),
                        "items" to false,
                    ),
                ),
            ),
            "code" to mapOf("properties" to mapOf("code" to mapOf("type" to "string"))),
        )
        QueryIndexes.of("order", TupleState::class.java, emptyList(), defs, emptyList(), "tuple").assert()
            .isEqualTo(listOf(index("ix_order_state_pair_code", "state.pair.code")))
    }

    @QueryIndex(on = "state.pair.code")
    class TupleState

    @QueryIndex(on = "state.status", with = ["state.createdAt desc", "lastEventTime ASC"])
    @QueryIndex(name = "by_mixed", on = "ownerId", with = ["state.createdAt DESC", "version desc"])
    data class DirectedState(
        @field:QueryIndex(with = ["state.createdAt"])
        @field:QueryIndex(with = ["state.createdAt desc"])
        val status: String,
        val createdAt: Long,
    )

    @QueryIndex(on = "state.status desc")
    data class LeadingDesc(val status: String)

    @QueryIndex(on = "state.status ASC")
    data class LeadingAsc(val status: String)

    data class RepeatedDirectedKey(@field:QueryIndex(name = "twice", with = ["state.status desc"]) val status: String)

    @QueryIndex(on = "state.status", with = ["state.createdAt down"])
    data class UnknownDirection(val status: String, val createdAt: Long)

    @Test
    fun `keys after the leading one may declare descending order, written as optional descending in the Manifest (#8864)`() {
        state(DirectedState::class.java)["x-wow-index"].assert().isEqualTo(
            listOf(
                mapOf(
                    "name" to "ix_order_state_status_state_created_at_desc_last_event_time",
                    "keys" to listOf("state.status", "state.createdAt", "lastEventTime"),
                    "descending" to listOf("state.createdAt"),
                ),
                mapOf(
                    "name" to "by_mixed",
                    "keys" to listOf("ownerId", "state.createdAt", "version"),
                    "descending" to listOf("state.createdAt", "version"),
                ),
                index("ix_order_state_status_state_created_at", "state.status", "state.createdAt"),
                mapOf(
                    "name" to "ix_order_state_status_state_created_at_desc",
                    "keys" to listOf("state.status", "state.createdAt"),
                    "descending" to listOf("state.createdAt"),
                ),
            ),
        )
        // Derived names distinguish ascending and descending directions on the same keys.
        QueryIndexes.defaultName("order", listOf("state.status", "state.createdAt"), setOf("state.createdAt"))
            .assert().isEqualTo("ix_order_state_status_state_created_at_desc")
    }

    @Test
    fun `a leading key takes no direction, and a directed key still rejects duplicates and unknown directions (#8864)`() {
        failure(LeadingDesc::class.java).assert().isEqualTo(
            "@QueryIndex on the state class ${LeadingDesc::class.java.name}: the leading key [state.status desc] " +
                "takes no sort direction (the store reads an index in both directions); put a direction on a key in " +
                "with instead.",
        )
        failure(LeadingAsc::class.java).assert().contains("takes no sort direction")
        failure(RepeatedDirectedKey::class.java).assert()
            .isEqualTo("@QueryIndex(twice) of ${RepeatedDirectedKey::class.java.name} repeats the key state.status.")
        failure(UnknownDirection::class.java).assert().contains("has the unknown key [state.createdAt down]")
    }

    private val introspector = SchemaIntrospector(javaClass.classLoader)

    private fun aggregate(name: String, state: Class<*>) =
        AggregateManifest(name = name, state = StateManifest(schemaRef(state.name)))

    private fun state(state: Class<*>): Map<*, *> =
        SchemaIntrospectorFixtures.defOf(introspector.complete(QueryKeywordsTest.fragment(state)), state)

    private fun failure(state: Class<*>): String? =
        assertThrows<IllegalStateException> { introspector.complete(QueryKeywordsTest.fragment(state)) }.message

    private fun index(name: String, vararg keys: String): Map<String, Any> = mapOf(
        "name" to name,
        "keys" to keys.toList()
    )

    private companion object {
        /** A whole derived name: words joined by single `_`. */
        val WHOLE_NAME = Regex("ix(?:_[a-z0-9]+)+")

        /** Words of these can read as a hash. */
        const val HEX_DIGITS = "0123456789abcdef"
    }
}
