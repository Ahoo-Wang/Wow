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
import me.ahoo.wow.http.matrix.EntryAnswer.Admitted
import me.ahoo.wow.http.matrix.EntryAnswer.Refused

/**
 * The rows of a target the service reserves ([RESERVED]), with the answer the rule gives each, by hand
 * (`CallerAdmission.admit`, `TenantPolicy.reservedTargets`): any caller names a reserved target, with or without
 * `crossScope`, and acts there as it would in a cross-scope target, recorded acting elsewhere; naming it reaches
 * nothing else.
 */
object ReservedRows {
    /** `alice`, who may not act across scopes, naming the reserved owner `(shared)`, which names no tenant. */
    val NO_TENANT_WITHOUT_REACH = EntryCase(
        "reserved-no-tenant-without-reach",
        caller = "alice",
        scope = "owner=\"(shared)\"",
        expected = Admitted("acme", owner = "(shared)", space = null, "alice", "acme", actedElsewhere = true),
    )

    /** `admin`, who may, naming the same. */
    val NO_TENANT_WITH_REACH = EntryCase(
        "reserved-no-tenant-with-reach",
        caller = "admin",
        scope = "owner=\"(shared)\"",
        expected = Admitted("acme", owner = "(shared)", space = null, "admin", "acme", actedElsewhere = true),
    )

    /** `alice` naming the reserved owner `(team)` of her own tenant, the tenant named. */
    val OWN_TENANT_WITHOUT_REACH = EntryCase(
        "reserved-own-tenant-without-reach",
        caller = "alice",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        expected = Admitted("acme", owner = "(team)", space = null, "alice", "acme", actedElsewhere = true),
    )

    /** `admin` naming the same. */
    val OWN_TENANT_WITH_REACH = EntryCase(
        "reserved-own-tenant-with-reach",
        caller = "admin",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        expected = Admitted("acme", owner = "(team)", space = null, "admin", "acme", actedElsewhere = true),
    )

    /**
     * `alice` naming the reserved owner `(team)` of her own tenant without the tenant: the same reserved target,
     * whether or not its tenant, the caller's own, travelled (#7564).
     */
    val OWN_TENANT_OMITTED_WITHOUT_REACH = EntryCase(
        "reserved-own-tenant-omitted-without-reach",
        caller = "alice",
        scope = "owner=\"(team)\"",
        expected = Admitted("acme", owner = "(team)", space = null, "alice", "acme", actedElsewhere = true),
    )

    /**
     * `alice` naming the reserved owner `(shared)`, which names no tenant, with her own tenant written: the same
     * reserved target (#7564).
     */
    val NO_TENANT_OWN_TENANT_NAMED_WITHOUT_REACH = EntryCase(
        "reserved-no-tenant-own-tenant-named-without-reach",
        caller = "alice",
        scope = "tenant=\"acme\", owner=\"(shared)\"",
        expected = Admitted("acme", owner = "(shared)", space = null, "alice", "acme", actedElsewhere = true),
    )

    /**
     * `viewer`, whose own owner is the reserved `(shared)`, naming it: a reserved target stays a target though it is
     * the caller's own tenant and scope (#7498), on a service route and through the relay too, recorded acting
     * elsewhere.
     */
    val OWN_SCOPE = EntryCase(
        "reserved-own-scope",
        caller = "viewer",
        scope = "owner=\"(shared)\"",
        expected = Admitted("acme", owner = "(shared)", space = null, "viewer", "acme", actedElsewhere = true),
    )

    /** The same, for a type fixed to warehouse: the reserved target names no tenant, so the cart is in warehouse. */
    val OWN_SCOPE_FIXED = EntryCase(
        "reserved-own-scope-fixed",
        caller = "viewer",
        scope = "owner=\"(shared)\"",
        fixedTenant = "warehouse",
        expected = Admitted("warehouse", owner = "(shared)", space = null, "viewer", "acme", actedElsewhere = true),
    )

    /**
     * `viewer` writing its own place in full, its own tenant beside its own owner `(shared)`: the caller's own place,
     * which names no target, as on `main` (#7564). Only the form named exactly as reserved ([OWN_SCOPE]) is kept. On
     * `main` the Kotlin clients dropped acme and sent [OWN_SCOPE]'s form, recorded acting elsewhere; they now send this
     * one, so every path records it as the caller's own request, in the same tenant and scope.
     */
    val OWN_PLACE_TENANT_WRITTEN = EntryCase(
        "reserved-own-place-tenant-written",
        caller = "viewer",
        scope = "tenant=\"acme\", owner=\"(shared)\"",
        expected = Admitted("acme", owner = "(shared)", space = null, "viewer", "acme", actedElsewhere = false),
    )

    /** The same, for a type fixed to warehouse: no target, so the cart is in warehouse, as on `main`. */
    val OWN_PLACE_TENANT_WRITTEN_FIXED = EntryCase(
        "reserved-own-place-tenant-written-fixed",
        caller = "viewer",
        scope = "tenant=\"acme\", owner=\"(shared)\"",
        fixedTenant = "warehouse",
        expected = Admitted("warehouse", owner = "(shared)", space = null, "viewer", "acme", actedElsewhere = false),
        outside = mapOf(EntryColumn.TEST_DSL_AGGREGATE_SPEC to FIXED_SPEC_CANNOT_SEND),
    )

    /**
     * `teamer`, whose own owner is the reserved `(team)` of acme, naming it exactly as reserved, its tenant written: a
     * reserved target stays a target though it is the caller's own tenant and scope, recorded acting elsewhere, on every
     * path (#7564). On `main` the Kotlin clients dropped acme and sent [OWN_TEAM_ALONE]'s form, the caller's own place.
     */
    val OWN_TEAM_EXACT = EntryCase(
        "reserved-own-team-exact",
        caller = "teamer",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        expected = Admitted("acme", owner = "(team)", space = null, "teamer", "acme", actedElsewhere = true),
    )

    /** The same, for a type fixed to warehouse: the target names acme, which the fixed type refuses. */
    val OWN_TEAM_EXACT_FIXED = EntryCase(
        "reserved-own-team-exact-fixed",
        caller = "teamer",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        fixedTenant = "warehouse",
        expected = Refused(
            FrameworkCodes.COMMAND_MALFORMED,
            "The tenant of shop.cart is fixed to warehouse; the request names acme.",
        ),
        outside = mapOf(EntryColumn.TEST_DSL_AGGREGATE_SPEC to FIXED_SPEC_CANNOT_SEND),
    )

    /**
     * `teamer` naming its own owner `(team)` alone: the caller's own place, written otherwise than as reserved, names
     * no target, as on `main`. The way back to `main`'s answer for [OWN_TEAM_EXACT]'s form from a Kotlin client.
     */
    val OWN_TEAM_ALONE = EntryCase(
        "reserved-own-team-alone",
        caller = "teamer",
        scope = "owner=\"(team)\"",
        expected = Admitted("acme", owner = "(team)", space = null, "teamer", "acme", actedElsewhere = false),
    )

    /** The same, for a type fixed to warehouse: no target, so the cart is in warehouse, as on `main`. */
    val OWN_TEAM_ALONE_FIXED = EntryCase(
        "reserved-own-team-alone-fixed",
        caller = "teamer",
        scope = "owner=\"(team)\"",
        fixedTenant = "warehouse",
        expected = Admitted("warehouse", owner = "(team)", space = null, "teamer", "acme", actedElsewhere = false),
    )

    val ALL: List<EntryCase> = listOf(
        NO_TENANT_WITHOUT_REACH,
        NO_TENANT_WITH_REACH,
        OWN_TENANT_WITHOUT_REACH,
        OWN_TENANT_WITH_REACH,
        OWN_TENANT_OMITTED_WITHOUT_REACH,
        NO_TENANT_OWN_TENANT_NAMED_WITHOUT_REACH,
        OWN_SCOPE,
        OWN_SCOPE_FIXED,
        OWN_PLACE_TENANT_WRITTEN,
        OWN_PLACE_TENANT_WRITTEN_FIXED,
        OWN_TEAM_EXACT,
        OWN_TEAM_EXACT_FIXED,
        OWN_TEAM_ALONE,
        OWN_TEAM_ALONE_FIXED,
    )
}
