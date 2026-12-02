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

package me.ahoo.wow.ops.server

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles

/**
 * The ops service's roles, which a caller lists in its [Caller.roles]: from the identity the CoSec
 * gateway verified and forwarded (the `cosec` profile, its operators' roles listed in `wow.cosec.tenant-level.roles`),
 * or, in development, from the `Wow-Roles` header (the host's development callers). The entries of every service and
 * every tenant are in the platform's tenant, `(platform)`, so both are platform roles ([PLATFORM]), which count only
 * for a caller of that tenant (#7346, #7510). An entry is a resource of that tenant, so no caller's owner restricts
 * its reads: these roles do ([ReaderRole]), and a caller with neither reads nothing.
 */
object OpsRoles {
    /** The role that acts on the entries: the ledger's system commands, `wow.ledger.*` ([OperatorRole]). */
    const val OPERATOR: String = "ops.operator"

    /** The role that reads the entries and may not act on them. */
    const val VIEWER: String = "ops.viewer"

    /** The roles that read the entries ([ReaderRole]): an operator reads what it acts on. */
    @JvmField
    val READERS: Set<String> = setOf(VIEWER, OPERATOR)

    /** The service's platform roles, both of its roles: the node's edge refuses them outside `(platform)`. */
    @OptIn(ExperimentalWowApi::class)
    @JvmField
    val PLATFORM: PlatformRoles = PlatformRoles.of(READERS)
}
