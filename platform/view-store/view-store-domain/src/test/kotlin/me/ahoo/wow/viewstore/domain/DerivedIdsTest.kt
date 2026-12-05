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


package me.ahoo.wow.viewstore.domain

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.test.aggregateSpec
import me.ahoo.wow.viewstore.api.preferences.SetViewPreferences
import me.ahoo.wow.viewstore.api.preferences.ViewPreferencesSet
import me.ahoo.wow.viewstore.api.wording.ClearDatasetWording
import me.ahoo.wow.viewstore.api.wording.DatasetWordingCleared
import me.ahoo.wow.viewstore.api.wording.DatasetWordingSet
import me.ahoo.wow.viewstore.api.wording.SetDatasetWording
import me.ahoo.wow.viewstore.domain.ViewFixtures.ALICE
import me.ahoo.wow.viewstore.domain.ViewFixtures.APP
import me.ahoo.wow.viewstore.domain.ViewFixtures.BOB
import me.ahoo.wow.viewstore.domain.ViewFixtures.OTHER_APP
import me.ahoo.wow.viewstore.domain.ViewFixtures.TENANT
import me.ahoo.wow.viewstore.domain.ViewFixtures.nobody
import me.ahoo.wow.viewstore.domain.ViewFixtures.user
import me.ahoo.wow.viewstore.domain.preferences.viewPreferencesModel
import me.ahoo.wow.viewstore.domain.wording.datasetWordingModel
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.reflect.KClass

/**
 * The rule of the ids the view store derives ([ScopedIds]): the preferences and the wording are kept under the id
 * derived from what they are for, which only the service's own port derives. A command sent under another id, as the
 * command topic sends one (a new random id for a creating command, #7806), is refused, saying to send it over HTTP; a
 * command under the derived id is taken as before.
 */
class DerivedIdsTest {
    /**
     * A row: [given] events of [model]'s aggregate [id], then [command] from [caller]: refused as
     * [ViewStoreRejections.INVALID] naming the derived id when [committed] is null, else committing [committed].
     */
    class Row(
        private val name: String,
        val model: AggregateModel<*>,
        val id: String,
        val given: List<Any>,
        val command: Any,
        val caller: Caller,
        val committed: KClass<*>?,
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a command lands only on the id the view store derives`(row: Row) {
        aggregateSpec(row.model, id = row.id, caller = row.caller) {
            if (row.given.isNotEmpty()) given(*row.given.toTypedArray())
            whenCommand(row.command) {
                val committed = row.committed
                if (committed == null) {
                    expectRejected(ViewStoreRejections.INVALID) { message.assert().contains(row.id, "over HTTP") }
                } else {
                    expectEventTypes(committed)
                }
            }
        }
    }

    companion object {
        /** The id the command topic gives a creating command that names none. */
        private const val RANDOM = "0195f3a1-random-id"
        private val ALICES = ScopedIds.preferences(TENANT, ALICE, APP, "orders")
        private val ORDERS = ScopedIds.wording(TENANT, APP, "orders")
        private val ORDERS_SET = DatasetWordingSet("orders", APP, "Orders", null, null)

        @JvmStatic
        fun rows(): List<Row> {
            val preferences = viewPreferencesModel()
            val wording = datasetWordingModel()
            return listOf(
                Row(
                    "#7806 preferences under the id the command topic gives",
                    preferences,
                    RANDOM,
                    emptyList(),
                    SetViewPreferences("orders"),
                    user(ALICE),
                    null,
                ),
                Row(
                    "#7806 a wording under the id the command topic gives",
                    wording,
                    RANDOM,
                    emptyList(),
                    SetDatasetWording("orders", title = "Orders"),
                    nobody(),
                    null,
                ),
                Row(
                    "Alice's preferences under Bob's id",
                    preferences,
                    ScopedIds.preferences(TENANT, BOB, APP, "orders"),
                    emptyList(),
                    SetViewPreferences("orders"),
                    user(ALICE),
                    null,
                ),
                Row(
                    "preferences under another application's id",
                    preferences,
                    ScopedIds.preferences(TENANT, ALICE, OTHER_APP, "orders"),
                    emptyList(),
                    SetViewPreferences("orders"),
                    user(ALICE),
                    null,
                ),
                Row(
                    "preferences of one definition under another one's id",
                    preferences,
                    ScopedIds.preferences(TENANT, ALICE, APP, "items"),
                    emptyList(),
                    SetViewPreferences("orders"),
                    user(ALICE),
                    null,
                ),
                Row(
                    "a wording of one dataset under another one's id",
                    wording,
                    ScopedIds.wording(TENANT, APP, "items"),
                    emptyList(),
                    SetDatasetWording("orders", title = "Orders"),
                    nobody(),
                    null,
                ),
                Row(
                    "a clear of another dataset's wording",
                    wording,
                    ORDERS,
                    listOf(ORDERS_SET),
                    ClearDatasetWording("items"),
                    nobody(),
                    null,
                ),
                Row(
                    "a clear of the wording under the id the command topic gives",
                    wording,
                    RANDOM,
                    listOf(ORDERS_SET),
                    ClearDatasetWording("orders"),
                    nobody(),
                    null,
                ),
                Row(
                    "Alice's preferences under their derived id",
                    preferences,
                    ALICES,
                    emptyList(),
                    SetViewPreferences("orders"),
                    user(ALICE),
                    ViewPreferencesSet::class,
                ),
                Row(
                    "a tenant-level caller's preferences under their derived id",
                    preferences,
                    ScopedIds.preferences(TENANT, null, APP, "orders"),
                    emptyList(),
                    SetViewPreferences("orders"),
                    nobody(),
                    ViewPreferencesSet::class,
                ),
                Row(
                    "a wording under its derived id",
                    wording,
                    ORDERS,
                    emptyList(),
                    SetDatasetWording("orders", title = "Orders"),
                    user(ALICE),
                    DatasetWordingSet::class,
                ),
                Row(
                    "a clear of the wording under its derived id",
                    wording,
                    ORDERS,
                    listOf(ORDERS_SET),
                    ClearDatasetWording("orders"),
                    nobody(),
                    DatasetWordingCleared::class,
                ),
            )
        }
    }
}
