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
 *   `wow.auth.forbidden`; one that acts in exactly the caller's own tenant and scope is no target, which any caller
 *   names (#7498); the tenant is the target's, else the caller's; the scope is the target's as a whole, else the
 *   caller's.
 * - Reference › HTTP, `Wow-Scope`: a header that names neither an owner nor a space keeps the caller's own (#7498); one
 *   that names either names the scope, a member it leaves out or `?0` being none; an id no string holds is a Display
 *   String (#7700).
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

    /** `admin` naming only its own tenant: its own tenant and scope, so no target (#7498). */
    val OWN_TENANT_ONLY = EntryCase(
        "own-tenant-only",
        caller = "admin",
        scope = "tenant=\"acme\"",
        expected = Admitted("acme", owner = "admin", space = null, "admin", "acme", actedElsewhere = false),
    )

    /** `alice`, who may not act across scopes, naming only her own tenant: no target, which any caller names. */
    val OWN_TENANT_WITHOUT_REACH = EntryCase(
        "own-tenant-without-reach",
        caller = "alice",
        scope = "tenant=\"acme\"",
        expected = Admitted("acme", owner = "alice", space = null, "alice", "acme", actedElsewhere = false),
    )

    /** `admin` naming only the tenant `other`: there, in its own owner and space (#7498). */
    val OTHER_TENANT_ONLY = EntryCase(
        "other-tenant-only",
        caller = "admin",
        scope = "tenant=\"other\"",
        expected = Admitted("other", owner = "admin", space = null, "admin", "acme", actedElsewhere = true),
    )

    /** `admin` naming the tenant `other` with no owner and no space. */
    val OTHER_TENANT_NO_SCOPE = EntryCase(
        "other-tenant-no-scope",
        caller = "admin",
        scope = "tenant=\"other\", owner=?0, space=?0",
        expected = Admitted("other", owner = null, space = null, "admin", "acme", actedElsewhere = true),
    )

    /** `admin` naming the owner `张三` of its own tenant, an id no string holds, as a Display String (#7700). */
    val OWNER_DISPLAY_STRING = EntryCase(
        "owner-display-string",
        caller = "admin",
        scope = "owner=%\"%e5%bc%a0%e4%b8%89\"",
        expected = Admitted("acme", owner = "张三", space = null, "admin", "acme", actedElsewhere = true),
    )

    /** `alice`, who may not act across scopes, naming the owner `bob` of the tenant `other`. */
    val ELSEWHERE_WITHOUT_REACH = EntryCase(
        "elsewhere-without-reach",
        caller = "alice",
        scope = "tenant=\"other\", owner=\"bob\"",
        expected = Refused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not act in another scope."),
    )

    val ALL: List<EntryCase> = listOf(
        OWN,
        OTHER_TENANT_AND_OWNER,
        OWNER_ONLY,
        SPACE_ONLY,
        OWN_TENANT_ONLY,
        OWN_TENANT_WITHOUT_REACH,
        OTHER_TENANT_ONLY,
        OTHER_TENANT_NO_SCOPE,
        OWNER_DISPLAY_STRING,
        ELSEWHERE_WITHOUT_REACH,
    )
}
