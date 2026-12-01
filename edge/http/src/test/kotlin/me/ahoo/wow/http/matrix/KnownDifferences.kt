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
import me.ahoo.wow.runtime.matrix.KnownDifference

/** The cells of the entry matrix that answer otherwise on `main`, by the issue that holds each (#7610). */
object KnownDifferences {
    /** #7630: a service route admits its call by the read side's target rule, whose refusal says "read". */
    private val READ_REFUSAL =
        Refused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not read in another scope.")

    /** The cross-scope refusal of admission. */
    private val ACT_REFUSAL = Refused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not act in another scope.")

    /** `viewer`'s own scope, `(shared)`, as the caller's own request: not recorded acting elsewhere. */
    private val OWN_SHARED =
        Admitted(TENANT, owner = "(shared)", space = null, operator = "viewer", TENANT, actedElsewhere = false)

    private fun listed(row: EntryCase, column: EntryColumn, issue: Int, answer: EntryAnswer) =
        KnownDifference(row.key, column.key, issue, answer)

    val ALL: List<KnownDifference<EntryAnswer>> = listOf(
        listed(TargetRows.ELSEWHERE_WITHOUT_REACH, EntryColumn.SERVICE_ROUTE, 7630, READ_REFUSAL),
        listed(TargetRows.ELSEWHERE_WITHOUT_REACH, EntryColumn.SERVICE_ROUTE_OF_CALLER, 7630, READ_REFUSAL),
        // #7564: the Kotlin clients drop a target tenant that is the caller's own before admission compares it, so a
        // reserved target naming the caller's own tenant is no longer the one reserved.
        listed(ReservedRows.OWN_TENANT_WITHOUT_REACH, EntryColumn.SERVICE_ROUTE, 7564, ACT_REFUSAL),
        listed(ReservedRows.OWN_TENANT_WITHOUT_REACH, EntryColumn.SERVICE_ROUTE_OF_CALLER, 7564, ACT_REFUSAL),
        listed(ReservedRows.OWN_TENANT_WITHOUT_REACH, EntryColumn.NODE_CLIENT, 7564, ACT_REFUSAL),
        listed(ReservedRows.OWN_TENANT_WITHOUT_REACH, EntryColumn.KOTLIN_CLIENT_USER, 7564, ACT_REFUSAL),
        listed(ReservedRows.OWN_TENANT_WITHOUT_REACH, EntryColumn.KOTLIN_CLIENT_SERVICE, 7564, ACT_REFUSAL),
        // #7692: a call made for a caller's request runs as the service's own derived command, so the kernel asks the
        // caller nothing of the aggregate its command changes: not its owner and space, its access policy or the
        // authorizer. Where the command lands is admitted as the caller's (#7509).
        listed(
            IdentityRows.OTHER_OWNER,
            EntryColumn.KOTLIN_CLIENT_SERVICE,
            7692,
            Admitted(TENANT, owner = "alice", space = null, "alice", TENANT, actedElsewhere = false),
        ),
        // #7632: the test DSL's routeCall and aggregate specification always name a tenant in their target, and the
        // aggregate specification takes no reserved targets, so neither names a target the service reserves.
        listed(ReservedRows.NO_TENANT_WITHOUT_REACH, EntryColumn.TEST_DSL_ROUTE_CALL, 7632, ACT_REFUSAL),
        listed(ReservedRows.NO_TENANT_WITHOUT_REACH, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, ACT_REFUSAL),
        listed(ReservedRows.OWN_TENANT_WITHOUT_REACH, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, ACT_REFUSAL),
        listed(PlatformRows.RESERVED_FROM_ANOTHER_TENANT, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, ACT_REFUSAL),
        // #7632 too: neither keeps a reserved target that is the caller's own tenant and scope, so neither records it.
        listed(ReservedRows.OWN_SCOPE, EntryColumn.TEST_DSL_ROUTE_CALL, 7632, OWN_SHARED),
        listed(ReservedRows.OWN_SCOPE, EntryColumn.TEST_DSL_AGGREGATE_SPEC, 7632, OWN_SHARED),
    )
}
