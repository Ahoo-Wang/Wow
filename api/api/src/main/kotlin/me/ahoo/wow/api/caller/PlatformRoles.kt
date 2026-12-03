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

package me.ahoo.wow.api.caller

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The roles by whose name a service grants platform-wide power: what every tenant reads, or what lives in the platform's
 * own tenant ([Caller.PLATFORM_TENANT]). A platform role counts only for a caller of that tenant (#7346): the edge
 * refuses a caller of any other tenant that holds one with 403 `wow.auth.forbidden`, naming the rule, before any route
 * reads its request, and the command intake refuses a caller's request another service relayed through the command
 * topic alike, by the serving node's own platform roles, whatever the relaying node's are (#7786). An identity service
 * may let a tenant's administrator give a role of any name, so a name alone proves nothing.
 *
 * A service declares its own in code, as a bean (Spring) the host unites with every other ([plus]); no configuration
 * key names them, since a role that grants such power is the service's decision. An integration may contribute the
 * roles it is configured to grant power by, such as CoSec's cross-scope roles: a name it adds only adds a refusal.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@ExperimentalWowApi
class PlatformRoles @InternalWowApi constructor(val names: Set<String>) {
    init {
        require(names.none { it.isBlank() }) { "A platform role is named: $names" }
    }

    /** The platform roles among [caller]'s roles. */
    fun heldBy(caller: Caller): List<String> = caller.roles.filter { it in names }

    /**
     * Why [caller] may not make a request where these are the platform roles, or null when it may: a caller of another
     * tenant than [Caller.PLATFORM_TENANT] that holds one of them, the first it holds named. The one decision of the
     * rule (#7346), which the edge (`Authenticator`) asks of every route's caller and the command intake
     * (`ServiceCommandAdmission.callerRefusalOf`) of a caller's request another service relayed (#7786), each with its
     * own node's platform roles.
     */
    @InternalWowApi
    fun refusalOf(caller: Caller): String? {
        if (caller.tenantId == Caller.PLATFORM_TENANT) {
            return null
        }
        val role = heldBy(caller).firstOrNull() ?: return null
        return "The caller of tenant ${caller.tenantId} holds $role, a platform role, which counts only for a caller " +
            "of tenant ${Caller.PLATFORM_TENANT}."
    }

    /** These and [other]'s. */
    operator fun plus(other: PlatformRoles): PlatformRoles = PlatformRoles(names + other.names)

    override fun equals(other: Any?): Boolean = this === other || other is PlatformRoles && names == other.names

    override fun hashCode(): Int = names.hashCode()

    override fun toString(): String = "PlatformRoles(names=$names)"

    companion object {
        /** No platform role. */
        @JvmField
        val NONE: PlatformRoles = PlatformRoles(emptySet())

        /** The platform roles [names]. */
        @JvmStatic
        fun of(names: Collection<String>): PlatformRoles = PlatformRoles(names.toSet())

        /** The platform roles [names]. */
        @JvmStatic
        fun of(vararg names: String): PlatformRoles = PlatformRoles(names.toSet())
    }
}
