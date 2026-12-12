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
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.aggregate.Scope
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
import me.ahoo.wow.viewstore.domain.ViewFixtures.preferencesAccess
import me.ahoo.wow.viewstore.domain.ViewFixtures.user
import me.ahoo.wow.viewstore.domain.ViewFixtures.wordingAccess
import me.ahoo.wow.viewstore.domain.preferences.viewPreferencesModel
import me.ahoo.wow.viewstore.domain.wording.datasetWordingModel
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.reflect.KClass

/**
 * The rule of the ids the view store derives ([ScopedIds]): the preferences and the wording are kept under the id
 * derived from what they are for, which only the service's own port derives. A command sent under another id, as the
 * command topic sends one (a new random id for a creating command, #7806), is refused naming the derived id, whether or
 * not an aggregate was written under that other id before; a command under the derived id is taken as before.
 */
class DerivedIdsTest {
    /**
     * A row: [given] events of [model]'s aggregate [id], in [scope], then [command] from [caller]: refused as
     * [ViewStoreRejections.INVALID] naming [id] and [derived], the id the command is for, when [committed] is null, else
     * committing [committed].
     */
    class Row<S : Any>(
        private val name: String,
        val model: AggregateModel<S>,
        val policy: AccessPolicy<S>,
        val id: String,
        val given: List<Any>,
        val command: Any,
        val caller: Caller,
        val committed: KClass<*>?,
        val derived: String,
        val scope: Scope = Scope.NONE,
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a command lands only on the id the view store derives`(row: Row<*>) {
        verify(row)
    }

    /**
     * The parts are joined by NUL, so a definition or a dataset holding one derives, for a caller with no space, the id
     * of a spaced caller's; sent on the command topic under that id, it is refused rather than taking it (#8976).
     */
    @Test
    fun `a definition or dataset holding a control character should be refused, not take a spaced id`() {
        val definition = "orders\u0000$SPACE_A"
        ScopedIds.preferences(TENANT, ALICE, APP, definition).assert().isEqualTo(ALICES_IN_A)
        aggregateSpec(viewPreferencesModel(), id = ALICES_IN_A, caller = user(ALICE), policy = preferencesAccess) {
            whenCommand(SetViewPreferences(definition)) {
                expectRejected(ViewStoreRejections.INVALID) { message.assert().contains("control character") }
            }
        }
        ScopedIds.wording(TENANT, APP, definition).assert().isEqualTo(ORDERS_IN_A)
        aggregateSpec(datasetWordingModel(), id = ORDERS_IN_A, caller = nobody(), policy = wordingAccess) {
            whenCommand(SetDatasetWording(definition, title = "Orders")) {
                expectRejected(ViewStoreRejections.INVALID) { message.assert().contains("control character") }
            }
        }
        listOf("orders\u0001", "orders\u007f").forEach {
            val id = ScopedIds.preferences(TENANT, ALICE, APP, it)
            aggregateSpec(viewPreferencesModel(), id = id, caller = user(ALICE), policy = preferencesAccess) {
                whenCommand(SetViewPreferences(it)) { expectRejected(ViewStoreRejections.INVALID) }
            }
        }
    }

    private fun <S : Any> verify(row: Row<S>) {
        aggregateSpec(row.model, id = row.id, caller = row.caller, policy = row.policy) {
            if (row.given.isNotEmpty()) given(*row.given.toTypedArray(), scope = row.scope)
            whenCommand(row.command) {
                val committed = row.committed
                if (committed == null) {
                    expectRejected(ViewStoreRejections.INVALID) {
                        message.assert().contains(row.id, row.derived, "own port")
                    }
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
        private const val SPACE_A = "space-a"
        private val ALICES_IN_A = ScopedIds.preferences(TENANT, ALICE, APP, "orders", SPACE_A)
        private val ORDERS_IN_A = ScopedIds.wording(TENANT, APP, "orders", SPACE_A)

        /**
         * A row of the preferences, Alice's `orders` in [APP] unless [command] and [caller] say otherwise; any [given]
         * history is Alice's.
         */
        private fun preferences(
            name: String,
            id: String,
            committed: KClass<*>? = null,
            caller: Caller = user(ALICE),
            command: Any = SetViewPreferences("orders"),
            given: List<Any> = emptyList(),
            derived: String = ALICES,
        ) = Row(
            name,
            viewPreferencesModel(),
            preferencesAccess,
            id,
            given,
            command,
            caller,
            committed,
            derived,
            Scope(ownerId = ALICE),
        )

        /** A row of the tenant's wording, the one over `orders` in [APP] unless [command] says otherwise. */
        private fun wording(
            name: String,
            id: String,
            command: Any,
            given: List<Any> = emptyList(),
            committed: KClass<*>? = null,
            derived: String = ORDERS,
            space: String? = null,
        ) = Row(
            name,
            datasetWordingModel(),
            wordingAccess,
            id,
            given,
            command,
            nobody(Scope(spaceId = space)),
            committed,
            derived,
            Scope(spaceId = space),
        )

        @JvmStatic
        fun rows(): List<Row<*>> {
            val set = SetDatasetWording("orders", title = "Orders")
            val written = listOf(ORDERS_SET)
            return listOf(
                preferences("#7806 preferences under the id the command topic gives", RANDOM),
                wording("#7806 a wording under the id the command topic gives", RANDOM, set),
                preferences("Alice's preferences under Bob's id", ScopedIds.preferences(TENANT, BOB, APP, "orders")),
                preferences(
                    "preferences under another application's id",
                    ScopedIds.preferences(TENANT, ALICE, OTHER_APP, "orders"),
                ),
                preferences(
                    "preferences of one definition under another one's id",
                    ScopedIds.preferences(TENANT, ALICE, APP, "items"),
                ),
                wording(
                    "a wording of one dataset under another one's id",
                    ScopedIds.wording(TENANT, APP, "items"),
                    set,
                ),
                wording(
                    "a clear of another dataset's wording",
                    ORDERS,
                    ClearDatasetWording("items"),
                    written,
                    derived = ScopedIds.wording(TENANT, APP, "items"),
                ),
                preferences(
                    "preferences written before under the id the command topic gave",
                    RANDOM,
                    given = listOf(ViewPreferencesSet("orders", APP, emptyList(), null, null, null)),
                ),
                wording("a wording written before under the id the command topic gave", RANDOM, set, written),
                wording(
                    "a clear of the wording under the id the command topic gives",
                    RANDOM,
                    ClearDatasetWording("orders"),
                    written,
                ),
                preferences("Alice's preferences under their derived id", ALICES, ViewPreferencesSet::class),
                preferences(
                    "a tenant-level caller's preferences under their derived id",
                    ScopedIds.preferences(TENANT, null, APP, "orders"),
                    ViewPreferencesSet::class,
                    nobody(),
                ),
                wording("a wording under its derived id", ORDERS, set, committed = DatasetWordingSet::class),
                wording(
                    "a clear of the wording under its derived id",
                    ORDERS,
                    ClearDatasetWording("orders"),
                    written,
                    DatasetWordingCleared::class,
                ),
            ) + spaceRows(set, written)
        }

        /** A caller in a space derives the ids of its space, and only those (#8976). */
        private fun spaceRows(set: SetDatasetWording, written: List<Any>): List<Row<*>> = listOf(
            preferences(
                "#8976 preferences in a space under the id of none",
                ALICES,
                caller = user(ALICE, space = SPACE_A),
                derived = ALICES_IN_A,
            ),
            preferences(
                "#8976 preferences in a space under their derived id",
                ALICES_IN_A,
                ViewPreferencesSet::class,
                user(ALICE, space = SPACE_A),
                derived = ALICES_IN_A,
            ),
            wording(
                "#8976 a wording in a space under the id of none",
                ORDERS,
                set,
                derived = ORDERS_IN_A,
                space = SPACE_A,
            ),
            wording(
                "#8976 a wording in a space under its derived id",
                ORDERS_IN_A,
                set,
                committed = DatasetWordingSet::class,
                derived = ORDERS_IN_A,
                space = SPACE_A,
            ),
            wording(
                "#8976 a clear in a space of the wording under the id of none",
                ORDERS,
                ClearDatasetWording("orders"),
                written,
                derived = ORDERS_IN_A,
                space = SPACE_A,
            ),
            wording(
                "#8976 a clear in a space of the wording under its derived id",
                ORDERS_IN_A,
                ClearDatasetWording("orders"),
                written,
                DatasetWordingCleared::class,
                ORDERS_IN_A,
                SPACE_A,
            ),
        )
    }
}
