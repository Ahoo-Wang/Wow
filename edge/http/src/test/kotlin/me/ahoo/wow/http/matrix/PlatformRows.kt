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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.matrix.EntryAnswer.Admitted
import me.ahoo.wow.http.matrix.EntryAnswer.Refused

/**
 * The rows of the platform tenant, with the answer the rule gives each, by hand (`CallerAdmission.admit`, #7346): a
 * caller's command that lands in `(platform)` while the caller is of another tenant is refused, whatever its roles
 * and `crossScope` say and whether the target is reserved; a caller of the platform tenant sends there. A caller of
 * another tenant that holds one of the cart service's platform roles is refused wherever it reaches that service
 * (`PlatformRoles.refusalOf`, #7346, #7786).
 */
object PlatformRows {
    private const val BACKSTOP = "A caller of tenant acme may not send a command into tenant (platform), which takes " +
        "commands only from callers of that tenant and from the service's own code."

    /** `admin` of acme, who may act across scopes, naming the platform tenant. */
    val FROM_ANOTHER_TENANT = EntryCase(
        "platform-from-another-tenant",
        caller = "admin",
        scope = "tenant=\"(platform)\"",
        expected = Refused(FrameworkCodes.AUTH_FORBIDDEN, BACKSTOP),
    )

    /** `alice` of acme naming the platform's reserved owner `(system)`, which she may name. */
    val RESERVED_FROM_ANOTHER_TENANT = EntryCase(
        "platform-reserved-from-another-tenant",
        caller = "alice",
        scope = "tenant=\"(platform)\", owner=\"(system)\"",
        expected = Refused(FrameworkCodes.AUTH_FORBIDDEN, BACKSTOP),
    )

    /** `ops` of the platform tenant, in its own tenant. */
    val FROM_PLATFORM = EntryCase(
        "platform-from-platform",
        caller = "ops",
        scope = null,
        expected = Admitted("(platform)", owner = null, space = null, "ops", "(platform)", actedElsewhere = false),
    )

    /**
     * `alice` of acme, naming nothing, to the cart fixed to the platform tenant: it would land there, so it is refused
     * (#7676: a relaying node, which does not know the type's fixed tenant, admitted it, and the peer landed it).
     */
    val FIXED_FROM_ANOTHER_TENANT = EntryCase(
        "platform-fixed-from-another-tenant",
        caller = "alice",
        scope = null,
        fixedTenant = "(platform)",
        expected = Refused(FrameworkCodes.AUTH_FORBIDDEN, BACKSTOP),
    )

    /** `ops` of the platform tenant to the cart fixed to it. */
    val FIXED_FROM_PLATFORM = EntryCase(
        "platform-fixed-from-platform",
        caller = "ops",
        scope = null,
        fixedTenant = "(platform)",
        expected = Admitted("(platform)", owner = null, space = null, "ops", "(platform)", actedElsewhere = false),
    )

    /**
     * `chief` of acme, whose tenant's administrator gave `cart.admin`, which the cart's service declares a platform
     * role and the sending service of a relay does not: its edge refuses the caller, and so does its command intake a
     * request another service relayed (#7786), with the same code and words. The node's own client, the test DSL's
     * aggregate specification and the internal port do not reach the rule: see [OWN_CODE], [NO_ROLES_GIVEN] and [VOUCHED_WITHOUT_ROLES].
     */
    val ROLE_FROM_ANOTHER_TENANT = EntryCase(
        "platform-role-from-another-tenant",
        caller = "chief",
        scope = null,
        platformRoles = PlatformRoles.of("cart.admin"),
        expected = Refused(
            FrameworkCodes.AUTH_FORBIDDEN,
            "The caller of tenant acme holds cart.admin, a platform role, which counts only for a caller of tenant " +
                "(platform).",
        ),
        outside = mapOf(
            EntryColumn.NODE_CLIENT to OWN_CODE,
            EntryColumn.TEST_DSL_AGGREGATE_SPEC to NO_ROLES_GIVEN,
            EntryColumn.KOTLIN_CLIENT_SERVICE to VOUCHED_WITHOUT_ROLES,
        ),
    )

    val ALL: List<EntryCase> = listOf(
        FROM_ANOTHER_TENANT,
        RESERVED_FROM_ANOTHER_TENANT,
        FROM_PLATFORM,
        FIXED_FROM_ANOTHER_TENANT,
        FIXED_FROM_PLATFORM,
        ROLE_FROM_ANOTHER_TENANT,
    )
}

/** `chief`'s command admitted in its own tenant and scope, recorded as its own. */
private val CHIEF_ADMITTED =
    Admitted(TENANT, owner = "chief", space = null, operator = "chief", TENANT, actedElsewhere = false)

/**
 * The node's own client takes the caller the service's own code built, which no resolver gave and no relaying node
 * marked: the rule is the edge's, for a resolver's caller, and the intake's, for a caller another service relayed.
 */
private val OWN_CODE = Outside(
    "the node's own client takes the service's own caller: neither its edge nor its intake stands in front of it",
) { case, column ->
    answer(case, column).assert().isEqualTo(CHIEF_ADMITTED)
}

/** The test DSL's aggregate specification admits by the kernel's rule and is given no platform roles, as the edge's rule stands before it. */
private val NO_ROLES_GIVEN = Outside(
    "the test DSL's aggregate specification is given no platform roles: it admits by the kernel's rule, which the edge's rule stands in front of",
) { case, column ->
    answer(case, column).assert().isEqualTo(CHIEF_ADMITTED)
}

/**
 * On the internal port the calling service vouches for the caller, which it asserts without roles
 * (`CallContext.callerOf`, #7692): there is no role for the rule to refuse.
 */
private val VOUCHED_WITHOUT_ROLES = Outside(
    "the internal port's vouched caller carries no roles (CallContext.callerOf): the rule has nothing to refuse",
) { case, column ->
    answer(case, column).assert().isEqualTo(CHIEF_ADMITTED)
}
