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

package me.ahoo.wow.viewstore.domain.preferences

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import me.ahoo.wow.viewstore.api.preferences.SetViewPreferences
import me.ahoo.wow.viewstore.api.preferences.ViewPreferencesSet
import me.ahoo.wow.viewstore.domain.ScopedIds
import me.ahoo.wow.viewstore.domain.ViewFixtures.ALICE
import me.ahoo.wow.viewstore.domain.ViewFixtures.APP
import me.ahoo.wow.viewstore.domain.ViewFixtures.BOB
import me.ahoo.wow.viewstore.domain.ViewFixtures.OTHER_APP
import me.ahoo.wow.viewstore.domain.ViewFixtures.TENANT
import me.ahoo.wow.viewstore.domain.ViewFixtures.owner
import me.ahoo.wow.viewstore.domain.ViewFixtures.preferencesAccess
import me.ahoo.wow.viewstore.domain.ViewFixtures.user
import me.ahoo.wow.viewstore.domain.ViewStoreRejections
import me.ahoo.wow.viewstore.domain.view.ViewConfigs
import org.junit.jupiter.api.Test

class ViewPreferencesSpec {
    private val model = viewPreferencesModel()

    /** Alice's preferences, written by her from the application by default. */
    private fun spec(block: AggregateSpec<ViewPreferencesState>.() -> Unit) =
        aggregateSpec(model, id = ID, caller = user(ALICE), policy = preferencesAccess, block = block)

    @Test
    fun `preferences should be created on the first write and replaced on the next`() = spec {
        val first = SetViewPreferences(
            "orders",
            listOf("v2", "v1"),
            "v2",
            autoRun = true,
            lastTabs = mapOf("v2" to "t")
        )
        whenCommand(first, expectedVersion = 0) {
            expectEvents(ViewPreferencesSet("orders", APP, listOf("v2", "v1"), "v2", true, mapOf("v2" to "t")))
            expectState {
                definitionId.assert().isEqualTo("orders")
                appId.assert().isEqualTo(APP)
                order.assert().containsExactly("v2", "v1")
                defaultInstanceId.assert().isEqualTo("v2")
                autoRun.assert().isTrue()
                lastTabs.assert().containsEntry("v2", "t")
            }
        }
        whenCommand(first) { expectUnchanged() }
        // "Never written" against written preferences is a stale version.
        whenCommand(first.copy(order = listOf("v1")), expectedVersion = 0) {
            expectRejected(FrameworkCodes.AGGREGATE_VERSION_MISMATCH)
        }
        whenCommand(SetViewPreferences("orders"), expectedVersion = 1) {
            expectEvents(ViewPreferencesSet("orders", APP, emptyList(), null, null, null))
        }
        whenCommand(SetViewPreferences("orders"), caller = user(BOB)) {
            expectRejected(FrameworkCodes.AGGREGATE_FORBIDDEN)
        }
    }

    @Test
    fun `preferences should keep their application and definition`() = spec {
        whenCommand(
            SetViewPreferences("orders"),
            caller = user(ALICE, app = null)
        ) { expectRejected(ViewStoreRejections.APP_REQUIRED) }
        whenCommand(SetViewPreferences("orders")) {
            expectEventTypes(ViewPreferencesSet::class)
        }
        whenCommand(SetViewPreferences("orders"), caller = user(ALICE, app = OTHER_APP)) {
            expectRejected(ViewStoreRejections.NOT_FOUND)
        }
        whenCommand(SetViewPreferences("items")) {
            expectRejected(ViewStoreRejections.INVALID) { message.assert().contains("[orders]") }
        }
    }

    @Test
    fun `preferences should hold ids a store can index`() = spec {
        val long = "x".repeat(ViewConfigs.MAX_ID_LENGTH + 1)
        val tooManyOrder = (1..6001).map { "v-$it" }

        whenCommand(SetViewPreferences(" ")) {
            expectRejected(ViewStoreRejections.INVALID) { message.assert().contains("blank") }
        }
        whenCommand(SetViewPreferences(long)) {
            expectRejected(ViewStoreRejections.INVALID) { message.assert().contains("definitionId") }
        }
        whenCommand(SetViewPreferences("orders", order = tooManyOrder)) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("order").contains("6000")
            }
        }
        whenCommand(SetViewPreferences("orders", order = listOf("a", " "))) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("order").contains("blank")
            }
        }
        whenCommand(SetViewPreferences("orders", order = listOf("\u001F"))) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("order").contains("blank")
            }
        }
        // A no-break space is blank to Kotlin, which the TypeScript stores mirror (`isKotlinBlank`).
        whenCommand(SetViewPreferences("orders", order = listOf("\u00A0"))) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("order").contains("blank")
            }
        }
        whenCommand(SetViewPreferences("orders", order = listOf("a", "b", "a"))) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("order").contains("duplicate")
            }
        }
        whenCommand(SetViewPreferences("orders", order = listOf(long))) {
            expectRejected(ViewStoreRejections.INVALID) { message.assert().contains("order") }
        }
        whenCommand(SetViewPreferences("orders", defaultInstanceId = " ")) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("defaultInstanceId").contains("blank")
            }
        }
        whenCommand(SetViewPreferences("orders", defaultInstanceId = long)) {
            expectRejected(ViewStoreRejections.INVALID) { message.assert().contains("defaultInstanceId") }
        }
    }

    @Test
    fun `preferences should bound lastTabs and serialized bytes`() = spec {
        val long = "x".repeat(ViewConfigs.MAX_ID_LENGTH + 1)
        val maxId = "x".repeat(ViewConfigs.MAX_ID_LENGTH)
        val tooManyTabs = (1..6001).associate { "b-$it" to "t-1" }
        val oversizedOrder = (1..1200).map { "v-$it-" + "x".repeat(220) }
        val maxOrder = (1..5999).map { "v-$it" } + maxId

        whenCommand(SetViewPreferences("orders", lastTabs = tooManyTabs)) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("lastTabs").contains("6000")
            }
        }
        whenCommand(SetViewPreferences("orders", lastTabs = mapOf(" " to "t-1"))) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("lastTabs").contains("blank")
            }
        }
        whenCommand(SetViewPreferences("orders", lastTabs = mapOf(long to "t-1"))) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("lastTabs").contains("${ViewConfigs.MAX_ID_LENGTH}")
            }
        }
        whenCommand(SetViewPreferences("orders", lastTabs = mapOf("b-1" to " "))) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("lastTabs").contains("blank")
            }
        }
        whenCommand(SetViewPreferences("orders", lastTabs = mapOf("b-1" to long))) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("lastTabs").contains("${ViewConfigs.MAX_ID_LENGTH}")
            }
        }
        whenCommand(SetViewPreferences("orders", order = oversizedOrder)) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("${ViewConfigs.MAX_CONFIG_BYTES}")
            }
        }
        // Exactly at the entry limit (within byte budget) and U+FEFF (non-blank in Kotlin) are admitted.
        whenCommand(
            SetViewPreferences(
                "orders",
                order = maxOrder,
                defaultInstanceId = "\uFEFF",
                lastTabs = mapOf(maxId to maxId)
            ),
            expectedVersion = 0,
        ) {
            expectEventTypes(ViewPreferencesSet::class)
        }
    }

    @Test
    fun `preferences should be held to the byte of their JSON and only to what a write changes`() = spec {
        val limit = ViewPreferences.MAX_PREFERENCES_BYTES
        whenCommand(SetViewPreferences("orders", order = orderMeasuring(limit + 1))) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().isEqualTo("The preferences are ${limit + 1} bytes; the limit is $limit.")
            }
        }
        val full = SetViewPreferences("orders", order = orderMeasuring(limit))
        whenCommand(full, expectedVersion = 0) {
            expectEventTypes(ViewPreferencesSet::class)
        }
        // The order is as stored, so another member may still take the whole over the limit.
        whenCommand(full.copy(defaultInstanceId = "订单")) {
            expectEventTypes(ViewPreferencesSet::class)
        }
    }

    @Test
    fun `preferences with legacy invalid fields should not block unrelated updates`() = spec {
        val legacyOrder = listOf("v1", "v1", " ")
        val legacyTabs = mapOf(" " to "t1")
        given(
            ViewPreferencesSet("orders", APP, legacyOrder, " ", null, legacyTabs),
            scope = owner(ALICE),
        )
        // Updating autoRun leaves legacy order, defaultInstanceId, and lastTabs unchanged: must succeed.
        whenCommand(
            SetViewPreferences(
                "orders",
                order = legacyOrder,
                defaultInstanceId = " ",
                autoRun = false,
                lastTabs = legacyTabs
            ),
        ) {
            expectEvents(
                ViewPreferencesSet("orders", APP, legacyOrder, " ", false, legacyTabs),
            )
        }
        // Updating defaultInstanceId to a valid id still succeeds while legacy order and lastTabs stay unchanged.
        whenCommand(
            SetViewPreferences(
                "orders",
                order = legacyOrder,
                defaultInstanceId = "v1",
                autoRun = false,
                lastTabs = legacyTabs
            ),
        ) {
            expectEvents(
                ViewPreferencesSet("orders", APP, legacyOrder, "v1", false, legacyTabs),
            )
        }
        // Changing order to another invalid value is still rejected.
        whenCommand(
            SetViewPreferences(
                "orders",
                order = listOf("v2", "v2"),
                defaultInstanceId = "v1",
                autoRun = false,
                lastTabs = legacyTabs,
            ),
        ) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("order").contains("duplicate")
            }
        }
    }

    @Test
    fun `preferences should allow pruning lastTabs to a pure subset even when remaining legacy entries exceed limits`() =
        spec {
            val long = "x".repeat(ViewConfigs.MAX_ID_LENGTH + 1)
            val storedTabs = mapOf("live" to long, "dead" to "t1")
            given(
                ViewPreferencesSet("orders", APP, listOf("live"), null, null, storedTabs),
                scope = owner(ALICE),
            )
            val prunedTabs = mapOf("live" to long)
            // Removing "dead" leaves a pure subset of stored lastTabs: autoRun, default, and order updates all pass.
            whenCommand(
                SetViewPreferences("orders", order = listOf("live"), autoRun = false, lastTabs = prunedTabs),
            ) {
                expectEvents(
                    ViewPreferencesSet("orders", APP, listOf("live"), null, false, prunedTabs),
                )
            }
            whenCommand(
                SetViewPreferences(
                    "orders",
                    order = listOf("live"),
                    defaultInstanceId = "live",
                    autoRun = false,
                    lastTabs = prunedTabs,
                ),
            ) {
                expectEvents(
                    ViewPreferencesSet("orders", APP, listOf("live"), "live", false, prunedTabs),
                )
            }
            // Adding a new invalid entry is still rejected.
            whenCommand(
                SetViewPreferences(
                    "orders",
                    order = listOf("live"),
                    defaultInstanceId = "live",
                    autoRun = false,
                    lastTabs = mapOf("live" to long, "other" to long),
                ),
            ) {
                expectRejected(ViewStoreRejections.INVALID) {
                    message.assert().contains("lastTabs").contains("${ViewConfigs.MAX_ID_LENGTH}")
                }
            }
        }

    @Test
    fun `preferences should refuse a null in order and in lastTabs`() = spec {
        // Wow's JSON refuses nulls in both lists and maps on decode, but JVM type erasure still lets an in-process
        // caller pass them; the aggregate refuses them as INVALID rather than crashing or bypassing subset checks.
        whenCommand(SetViewPreferences("orders", order = NULL_ORDER), expectedVersion = 0) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("order").contains("blank id")
            }
        }
        whenCommand(SetViewPreferences("orders", lastTabs = erasedTabs("b-1" to null)), expectedVersion = 0) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("lastTabs").contains("blank value")
            }
        }
        whenCommand(SetViewPreferences("orders", lastTabs = erasedTabs(null to "t-1")), expectedVersion = 0) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("lastTabs").contains("blank key")
            }
        }

        // On existing preferences, a key that is not stored and holds null is no part of what is stored.
        given(
            ViewPreferencesSet("orders", APP, listOf("a"), null, null, mapOf("b-1" to "t-1")),
            scope = owner(ALICE),
        )
        val longKey = "x".repeat(5000)
        whenCommand(
            SetViewPreferences(
                "orders",
                order = listOf("a"),
                lastTabs = erasedTabs("b-1" to "t-1", " " to null, longKey to null),
            ),
        ) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("lastTabs").contains("blank key")
            }
        }
        whenCommand(
            SetViewPreferences(
                "orders",
                order = listOf("a"),
                lastTabs = erasedTabs("b-1" to "t-1", "b-2" to null),
            ),
        ) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("lastTabs").contains("blank value")
            }
        }
    }

    @Test
    fun `preferences should refuse a stored null sent back, and take lastTabs without it`() {
        val storedNullTabs = erasedTabs("b-1" to "t-1", "b-2" to null)
        spec {
            givenState(scope = owner(ALICE)) {
                onSourcing(ViewPreferencesSet("orders", APP, listOf("a"), null, null, storedNullTabs))
            }
            whenCommand(SetViewPreferences("orders", listOf("a"), autoRun = false, lastTabs = storedNullTabs)) {
                expectRejected(ViewStoreRejections.INVALID) {
                    message.assert().contains("lastTabs").contains("blank value")
                }
            }
            val pruned = mapOf("b-1" to "t-1")
            whenCommand(SetViewPreferences("orders", listOf("a"), autoRun = false, lastTabs = pruned)) {
                expectEvents(ViewPreferencesSet("orders", APP, listOf("a"), null, false, pruned))
            }
        }
        spec {
            givenState(scope = owner(ALICE)) {
                onSourcing(ViewPreferencesSet("orders", APP, NULL_ORDER, null, null, null))
            }
            whenCommand(SetViewPreferences("orders", order = NULL_ORDER, autoRun = false)) {
                expectRejected(ViewStoreRejections.INVALID) {
                    message.assert().contains("order").contains("blank id")
                }
            }
        }
    }

    @Test
    fun `preferences should treat emptyMap and null lastTabs as equivalent`() = spec {
        whenCommand(SetViewPreferences("orders", lastTabs = emptyMap()), expectedVersion = 0) {
            expectEvents(ViewPreferencesSet("orders", APP, emptyList(), null, null, null))
            expectState {
                lastTabs.assert().isNull()
            }
        }
        whenCommand(SetViewPreferences("orders", lastTabs = null)) { expectUnchanged() }
        whenCommand(SetViewPreferences("orders", lastTabs = emptyMap())) { expectUnchanged() }
        whenCommand(SetViewPreferences("orders", lastTabs = mapOf("b-1" to "t-1"))) {
            expectEvents(ViewPreferencesSet("orders", APP, emptyList(), null, null, mapOf("b-1" to "t-1")))
        }
        whenCommand(SetViewPreferences("orders", lastTabs = emptyMap())) {
            expectEvents(ViewPreferencesSet("orders", APP, emptyList(), null, null, null))
            expectState {
                lastTabs.assert().isNull()
            }
        }
        whenCommand(SetViewPreferences("orders", lastTabs = null)) { expectUnchanged() }
    }

    @Test
    fun `preferences with historical emptyMap lastTabs should treat null and emptyMap as unchanged`() = spec {
        given(ViewPreferencesSet("orders", APP, listOf("v1"), null, null, emptyMap()), scope = owner(ALICE))
        whenCommand(SetViewPreferences("orders", order = listOf("v1"), lastTabs = null)) {
            expectUnchanged()
        }
        whenCommand(SetViewPreferences("orders", order = listOf("v1"), lastTabs = emptyMap())) {
            expectUnchanged()
        }
    }

    /**
     * An order whose preferences of `orders`, nothing else set, are [bytes] of JSON: 1010 ids of about 240 characters,
     * and one whose characters are three bytes each.
     */
    private fun orderMeasuring(bytes: Int): List<String> {
        val bare =
            """{"definitionId":"orders","order":["订单"],"defaultInstanceId":null,"autoRun":null,"lastTabs":null}"""
        val count = 1010
        // Each id brings its two quotes and a comma.
        val left = bytes - bare.toByteArray().size - count * 3
        return listOf("订单") + List(count) { "v-$it-".padEnd(left / count + if (it < left % count) 1 else 0, 'x') }
    }

    /** A `lastTabs` map holding null keys or values, as JVM erasure lets an in-process caller build one. */
    @Suppress("UNCHECKED_CAST")
    private fun erasedTabs(vararg entries: Pair<String?, String?>): Map<String, String> =
        linkedMapOf(*entries) as Map<String, String>

    companion object {
        /** The id the service derives for Alice's preferences of `orders` in [APP]. */
        val ID = ScopedIds.preferences(TENANT, ALICE, APP, "orders")

        /** An order holding a null, as the JVM lets a caller build one. */
        @Suppress("UNCHECKED_CAST")
        private val NULL_ORDER = listOf<String?>("a", null) as List<String>
    }
}
