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

package me.ahoo.wow.runtime.cluster

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.caller.Caller

/**
 * Who sent a command, in its wire form ([CommandWire.caller]): the fields of a [Caller], `{tenantId, scope, subject,
 * crossScope, attributes, service, tenantLevel, rolesKnown}`, and nothing else: no credential, token or request header.
 * Its [toString] leaves the [attributes] out, the caller's claims. A writer that does not say [tenantLevel] says false:
 * its caller, without an owner, reaches only what records none. A writer that does not say [rolesKnown] says true, as
 * older writers that carried resolved roles did.
 */
@InternalWowApi
@Poko
class CallerWire(
    val tenantId: String = Caller.DEFAULT_TENANT,
    val scope: Scope = Scope.NONE,
    val subject: String? = null,
    val crossScope: Boolean = false,
    val attributes: Map<String, List<String>> = emptyMap(),
    val service: Boolean = false,
    val tenantLevel: Boolean = false,
    val rolesKnown: Boolean = true,
) {
    /** The caller this wire form holds. */
    fun caller(): Caller = Caller.of(
        tenantId,
        scope,
        subject,
        crossScope,
        attributes,
        service,
        tenantLevel = tenantLevel,
        rolesKnown = rolesKnown,
    )

    override fun toString(): String =
        "CallerWire(tenantId=$tenantId, scope=$scope, subject=$subject, crossScope=$crossScope, service=$service, " +
            "tenantLevel=$tenantLevel, rolesKnown=$rolesKnown)"

    @InternalWowApi
    companion object {
        /** [caller] in its wire form. */
        @JvmStatic
        fun of(caller: Caller): CallerWire = CallerWire(
            caller.tenantId,
            caller.scope,
            caller.subject,
            caller.crossScope,
            caller.attributes,
            caller.service,
            caller.tenantLevel,
            caller.rolesKnown,
        )
    }
}
