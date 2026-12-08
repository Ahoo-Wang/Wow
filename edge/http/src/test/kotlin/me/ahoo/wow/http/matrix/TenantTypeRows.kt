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

import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.matrix.EntryAnswer.Admitted
import me.ahoo.wow.http.matrix.EntryAnswer.Refused

/**
 * The rows of a reserved target on a cart that belongs to its tenant ([Ownership.TENANT]), with the answer the rule
 * gives each, by hand (#8059, #8454): a reserved target that names another tenant than the caller's does not open a
 * type of its tenant, which checks no owner, so the owner the target names would restrict nothing; a caller that may
 * act across scopes, a target of the caller's own tenant, and one that names no tenant still open it, and the same
 * target opens a cart that belongs to its owner, which the owner it names restricts, and one an access policy governs
 * only when the policy holds the caller to that owner (#8499).
 */
object TenantTypeRows {
    /** `gina` of globex naming acme's reserved owner `(team)` on a cart of its tenant: refused. */
    val OTHER_TENANT = EntryCase(
        "reserved-other-tenant-tenant-type",
        caller = "gina",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        ownership = Ownership.TENANT,
        expected = Refused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not act in another scope."),
    )

    /**
     * `alice` of acme naming the platform's reserved owner `(system)` on a cart of its tenant, as the view store's
     * system target on its dataset wording (#8059): refused, before the platform tenant's own backstop.
     */
    val PLATFORM = EntryCase(
        "reserved-platform-tenant-type",
        caller = "alice",
        scope = "tenant=\"(platform)\", owner=\"(system)\"",
        ownership = Ownership.TENANT,
        expected = Refused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not act in another scope."),
    )

    /** `gina` naming acme's reserved owner `(team)` on a cart of its owner: the owner it names restricts it. */
    val OTHER_TENANT_OWNER_TYPE = EntryCase(
        "reserved-other-tenant-owner-type",
        caller = "gina",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        expected = Admitted("acme", owner = "(team)", space = null, "gina", "globex", actedElsewhere = true),
    )

    /** `gadmin` of globex, who may act across scopes, naming the same on a cart of its tenant. */
    val OTHER_TENANT_WITH_REACH = EntryCase(
        "reserved-other-tenant-tenant-type-with-reach",
        caller = "gadmin",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        ownership = Ownership.TENANT,
        expected = Admitted("acme", owner = null, space = null, "gadmin", "globex", actedElsewhere = true),
    )

    /** `alice` naming her own tenant's reserved owner `(team)` on a cart of its tenant: no other tenant is named. */
    val OWN_TENANT = EntryCase(
        "reserved-own-tenant-tenant-type",
        caller = "alice",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        ownership = Ownership.TENANT,
        expected = Admitted("acme", owner = null, space = null, "alice", "acme", actedElsewhere = true),
    )

    /** `alice` naming the reserved owner `(shared)`, which names no tenant, on a cart of its tenant. */
    val NO_TENANT = EntryCase(
        "reserved-no-tenant-tenant-type",
        caller = "alice",
        scope = "owner=\"(shared)\"",
        ownership = Ownership.TENANT,
        expected = Admitted("acme", owner = null, space = null, "alice", "acme", actedElsewhere = true),
    )

    /** The refusal of a governed cart whose policy does not hold a caller of another tenant to acme's `(team)`. */
    const val NOT_RESTRICTED =
        "The reserved target of tenant acme and owner (team) opens no shop.cart to a caller of another tenant: the " +
            "access policy of shop.cart does not hold the caller to that owner. Add ownerAndSpace(caller) to the " +
            "policy, or do not reserve the target."

    /**
     * `gina` naming acme's reserved owner `(team)` on a cart of its owner whose access policy lets every caller of the
     * tenant read and change it, as one on claims alone does: the owner the target names restricts nothing there, so
     * the target opens nothing, and the refusal says what to write (#8499).
     */
    val OTHER_TENANT_UNRESTRICTED = EntryCase(
        "reserved-other-tenant-policy-unrestricted",
        caller = "gina",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        access = UNRESTRICTED_ACCESS,
        expected = Refused(FrameworkCodes.AUTH_FORBIDDEN, NOT_RESTRICTED),
    )

    /** `gadmin`, who may act across scopes, naming the same under the same policy. */
    val OTHER_TENANT_UNRESTRICTED_WITH_REACH = EntryCase(
        "reserved-other-tenant-policy-unrestricted-with-reach",
        caller = "gadmin",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        access = UNRESTRICTED_ACCESS,
        expected = Admitted("acme", owner = "(team)", space = null, "gadmin", "globex", actedElsewhere = true),
    )

    /** `alice` naming her own tenant's reserved owner `(team)` under the same policy: no other tenant is named. */
    val OWN_TENANT_UNRESTRICTED = EntryCase(
        "reserved-own-tenant-policy-unrestricted",
        caller = "alice",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        access = UNRESTRICTED_ACCESS,
        expected = Admitted("acme", owner = "(team)", space = null, "alice", "acme", actedElsewhere = true),
    )

    /**
     * `gina` naming the same under a policy that holds every read and change to the caller's owner and space, nested
     * in another conjunction: the owner the target names restricts it, so the target opens it, as the view store's own
     * policies are opened by its system target (#7333, #8499).
     */
    val OTHER_TENANT_OWNER_POLICY = EntryCase(
        "reserved-other-tenant-policy-owner",
        caller = "gina",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        access = OWNER_ACCESS,
        expected = Admitted("acme", owner = "(team)", space = null, "gina", "globex", actedElsewhere = true),
    )

    /**
     * `gina` naming the same under a policy that holds a read to the owner and lets every caller change a cart: its
     * reads are opened, its commands refused.
     */
    val OTHER_TENANT_READ_OWNER_POLICY = EntryCase(
        "reserved-other-tenant-policy-read-owner",
        caller = "gina",
        scope = "tenant=\"acme\", owner=\"(team)\"",
        access = READ_OWNER_ACCESS,
        expected = Refused(FrameworkCodes.AUTH_FORBIDDEN, NOT_RESTRICTED),
    )

    val ALL: List<EntryCase> = listOf(
        OTHER_TENANT,
        PLATFORM,
        OTHER_TENANT_OWNER_TYPE,
        OTHER_TENANT_WITH_REACH,
        OWN_TENANT,
        NO_TENANT,
        OTHER_TENANT_UNRESTRICTED,
        OTHER_TENANT_UNRESTRICTED_WITH_REACH,
        OWN_TENANT_UNRESTRICTED,
        OTHER_TENANT_OWNER_POLICY,
        OTHER_TENANT_READ_OWNER_POLICY,
    )
}
