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

package me.ahoo.wow.http.matrix

import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.matrix.EntryAnswer.Admitted
import me.ahoo.wow.http.matrix.EntryAnswer.Refused
import me.ahoo.wow.test.matrix.KnownDifference

/** The cells of the entry matrix that answer otherwise on `main`, by the issue that holds each (#7610). */
object KnownDifferences {
    /** The cross-scope refusal of admission. */
    private val ACT_REFUSAL = Refused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not act in another scope.")

    /** `viewer`'s own scope, `(shared)`, as the caller's own request: not recorded acting elsewhere. */
    private val OWN_SHARED =
        Admitted(TENANT, owner = "(shared)", space = null, operator = "viewer", TENANT, actedElsewhere = false)

    /** The same in a type fixed to warehouse. */
    private val OWN_SHARED_IN_WAREHOUSE =
        Admitted("warehouse", owner = "(shared)", space = null, operator = "viewer", TENANT, actedElsewhere = false)

    /** `teamer`'s own scope, the reserved `(team)` of acme, as the caller's own request. */
    private val OWN_TEAM =
        Admitted(TENANT, owner = "(team)", space = null, operator = "teamer", TENANT, actedElsewhere = false)

    /** The same in a type fixed to warehouse. */
    private val OWN_TEAM_IN_WAREHOUSE =
        Admitted("warehouse", owner = "(team)", space = null, operator = "teamer", TENANT, actedElsewhere = false)

    /** The refusal of a type fixed to warehouse to a target naming acme. */
    private val FIXED_NAMES_ACME = Refused(
        FrameworkCodes.COMMAND_MALFORMED,
        "The tenant of shop.cart is fixed to warehouse; the request names acme.",
    )

    /** `admin` as owner `(team)` in warehouse, a plain owner there, recorded acting elsewhere. */
    private val TEAM_IN_WAREHOUSE =
        Admitted("warehouse", owner = "(team)", space = null, "admin", TENANT, actedElsewhere = true)

    private fun listed(row: EntryCase, column: EntryColumn, issue: Int, answer: EntryAnswer) =
        KnownDifference(row.key, column.key, issue, answer)

    val ALL: List<KnownDifference<EntryAnswer>> = listOf(
        // #7632: the test DSL's aggregate specification always names a tenant in its target and takes no reserved
        // targets, so it names no target the service reserves.
        listed(ReservedRows.NO_TENANT_WITHOUT_REACH, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, ACT_REFUSAL),
        listed(ReservedRows.OWN_TENANT_OMITTED_WITHOUT_REACH, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, ACT_REFUSAL),
        listed(
            ReservedRows.NO_TENANT_OWN_TENANT_NAMED_WITHOUT_REACH,
            EntryColumn.TEST_DSL_AGGREGATE_SPEC,
            7632,
            ACT_REFUSAL,
        ),
        listed(ReservedRows.OWN_TENANT_WITHOUT_REACH, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, ACT_REFUSAL),
        listed(PlatformRows.RESERVED_FROM_ANOTHER_TENANT, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, ACT_REFUSAL),
        // #7632 too: the routeCall names the caller's own tenant in its target, so a type fixed to another tenant
        // refuses a target that names a scope alone.
        listed(IdentityRows.FIXED_OWNER_ONLY, EntryColumn.TEST_DSL_ROUTE_CALL, 7632, FIXED_NAMES_ACME),
        listed(IdentityRows.FIXED_SHARED, EntryColumn.TEST_DSL_ROUTE_CALL, 7632, FIXED_NAMES_ACME),
        // #7632 too: for a type fixed to warehouse the aggregate specification writes the fixed tenant beside the owner,
        // so it refuses `(shared)` of warehouse to a caller without reach, and takes `(team)` of warehouse as a plain
        // owner there, not the reserved one of acme.
        listed(IdentityRows.FIXED_SHARED, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, ACT_REFUSAL),
        listed(
            IdentityRows.FIXED_RESERVED_TENANT_OMITTED,
            EntryColumn.TEST_DSL_AGGREGATE_SPEC,
            7632,
            TEAM_IN_WAREHOUSE,
        ),
        // #7632 too: the routeCall and the aggregate specification keep no reserved target that is the caller's own
        // tenant and scope, so neither records it.
        listed(ReservedRows.OWN_SCOPE, EntryColumn.TEST_DSL_ROUTE_CALL, 7632, OWN_SHARED),
        listed(ReservedRows.OWN_SCOPE, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, OWN_SHARED),
        listed(ReservedRows.OWN_SCOPE_FIXED, EntryColumn.TEST_DSL_ROUTE_CALL, 7632, OWN_SHARED_IN_WAREHOUSE),
        // #7632 too: for a type fixed to warehouse the aggregate specification writes the fixed tenant beside `(shared)`,
        // a scope of warehouse, not the caller's own place, which a caller without reach may not name, as for
        // FIXED_SHARED.
        listed(ReservedRows.OWN_SCOPE_FIXED, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, ACT_REFUSAL),
        // #7632 too, for `teamer`'s own `(team)` of acme, a reserved target that names its tenant: neither records the
        // exact form as a target, so the routeCall acts in warehouse where the fixed type refuses it; and for the owner
        // alone in a type fixed to warehouse the aggregate specification writes the fixed tenant beside `(team)`, a
        // scope of warehouse, not the caller's own place, which a caller without reach may not name.
        listed(ReservedRows.OWN_TEAM_EXACT, EntryColumn.TEST_DSL_ROUTE_CALL, 7632, OWN_TEAM),
        listed(ReservedRows.OWN_TEAM_EXACT, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, OWN_TEAM),
        listed(ReservedRows.OWN_TEAM_EXACT_FIXED, EntryColumn.TEST_DSL_ROUTE_CALL, 7632, OWN_TEAM_IN_WAREHOUSE),
        listed(ReservedRows.OWN_TEAM_ALONE_FIXED, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, ACT_REFUSAL),
        // #7740: both ends decide a relayed caller's request (#7676), and the relaying service, which does not reserve
        // the cart's targets, refuses one to a caller without reach before the cart's service is asked.
        listed(ReservedRows.NO_TENANT_WITHOUT_REACH, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
        listed(ReservedRows.OWN_TENANT_WITHOUT_REACH, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
        listed(PlatformRows.RESERVED_FROM_ANOTHER_TENANT, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
        listed(ReservedRows.OWN_TENANT_OMITTED_WITHOUT_REACH, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
        listed(
            ReservedRows.NO_TENANT_OWN_TENANT_NAMED_WITHOUT_REACH,
            EntryColumn.COMMAND_TOPIC_RELAY,
            7740,
            ACT_REFUSAL,
        ),
        listed(IdentityRows.FIXED_SHARED_OWN_TENANT, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
        listed(IdentityRows.FIXED_SHARED, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
    )
}
