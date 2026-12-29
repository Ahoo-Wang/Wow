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
        val tooManyOrder = (1..1001).map { "v-$it" }

        whenCommand(SetViewPreferences(" ")) {
            expectRejected(ViewStoreRejections.INVALID) { message.assert().contains("blank") }
        }
        whenCommand(SetViewPreferences(long)) {
            expectRejected(ViewStoreRejections.INVALID) { message.assert().contains("definitionId") }
        }
        whenCommand(SetViewPreferences("orders", order = tooManyOrder)) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("order").contains("1000")
            }
        }
        whenCommand(SetViewPreferences("orders", order = listOf("a", " "))) {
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
    fun `preferences should bound lastTabs and admit values at the limit`() = spec {
        val long = "x".repeat(ViewConfigs.MAX_ID_LENGTH + 1)
        val maxId = "x".repeat(ViewConfigs.MAX_ID_LENGTH)
        val maxOrder = (1..999).map { "v-$it" } + maxId
        val tooManyTabs = (1..1001).associate { "b-$it" to "t-1" }
        val maxTabs = (1..999).associate { "b-$it" to "t-1" } + (maxId to maxId)

        whenCommand(SetViewPreferences("orders", lastTabs = tooManyTabs)) {
            expectRejected(ViewStoreRejections.INVALID) {
                message.assert().contains("lastTabs").contains("1000")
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
        // Exactly at the limit is admitted.
        whenCommand(
            SetViewPreferences("orders", order = maxOrder, defaultInstanceId = maxId, lastTabs = maxTabs),
            expectedVersion = 0,
        ) {
            expectEventTypes(ViewPreferencesSet::class)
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

    companion object {
        /** The id the service derives for Alice's preferences of `orders` in [APP]. */
        val ID = ScopedIds.preferences(TENANT, ALICE, APP, "orders")
    }
}
