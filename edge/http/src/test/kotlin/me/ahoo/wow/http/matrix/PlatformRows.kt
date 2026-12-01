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
 * The rows of the platform tenant, with the answer the rule gives each, by hand (`CallerAdmission.admit`, #7346): a
 * caller's command that lands in `(platform)` while the caller is of another tenant is refused, whatever its roles
 * and `crossScope` say and whether the target is reserved; a caller of the platform tenant sends there.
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

    val ALL: List<EntryCase> = listOf(
        FROM_ANOTHER_TENANT,
        RESERVED_FROM_ANOTHER_TENANT,
        FROM_PLATFORM,
        FIXED_FROM_ANOTHER_TENANT,
        FIXED_FROM_PLATFORM,
    )
}
