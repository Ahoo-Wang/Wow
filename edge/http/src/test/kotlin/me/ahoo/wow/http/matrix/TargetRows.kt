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
 * The rows of the caller's own scope and of the `Wow-Scope` targets, with the answer the rule gives each, by hand:
 *
 * - Concepts › Identity: the caller stays itself where it acts; a command records it as the operator in its own
 *   tenant, acting elsewhere when the request names a `Wow-Scope`.
 * - `CallerAdmission.admit`: a target is the caller's to name only when it acts across scopes, else
 *   `wow.auth.forbidden`; the tenant is the target's, else the caller's; the scope is the target's as a whole (a
 *   header always names one: an owner or a space it leaves out is none), else the caller's.
 */
object TargetRows {
    /** `alice` of acme, in her own tenant and scope. */
    val OWN = EntryCase(
        "own",
        caller = "alice",
        scope = null,
        expected = Admitted("acme", owner = "alice", space = null, "alice", "acme", actedElsewhere = false),
    )

    /** `admin`, who acts across scopes, naming the owner `bob` of the tenant `other`. */
    val OTHER_TENANT_AND_OWNER = EntryCase(
        "other-tenant-and-owner",
        caller = "admin",
        scope = "tenant=\"other\", owner=\"bob\"",
        expected = Admitted("other", owner = "bob", space = null, "admin", "acme", actedElsewhere = true),
    )

    /** `admin` naming only the owner `bob`: its own tenant, that owner, no space. */
    val OWNER_ONLY = EntryCase(
        "owner-only",
        caller = "admin",
        scope = "owner=\"bob\"",
        expected = Admitted("acme", owner = "bob", space = null, "admin", "acme", actedElsewhere = true),
    )

    /** `admin` naming only the space `s1`: its own tenant, no owner, that space. */
    val SPACE_ONLY = EntryCase(
        "space-only",
        caller = "admin",
        scope = "space=\"s1\"",
        expected = Admitted("acme", owner = null, space = "s1", "admin", "acme", actedElsewhere = true),
    )

    /** `admin` naming only its own tenant: a scope of no owner and no space, acting elsewhere all the same. */
    val OWN_TENANT_ONLY = EntryCase(
        "own-tenant-only",
        caller = "admin",
        scope = "tenant=\"acme\"",
        expected = Admitted("acme", owner = null, space = null, "admin", "acme", actedElsewhere = true),
    )

    /** `alice`, who may not act across scopes, naming the owner `bob` of the tenant `other`. */
    val ELSEWHERE_WITHOUT_REACH = EntryCase(
        "elsewhere-without-reach",
        caller = "alice",
        scope = "tenant=\"other\", owner=\"bob\"",
        expected = Refused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not act in another scope."),
    )

    val ALL: List<EntryCase> =
        listOf(OWN, OTHER_TENANT_AND_OWNER, OWNER_ONLY, SPACE_ONLY, OWN_TENANT_ONLY, ELSEWHERE_WITHOUT_REACH)
}
