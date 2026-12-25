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

import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.ops.api.OpsContext
import me.ahoo.wow.ops.api.parked.ApplyRetrySpec
import me.ahoo.wow.ops.api.parked.MarkRecoverable
import me.ahoo.wow.ops.api.parked.Retry
import me.ahoo.wow.ops.api.parked.Skip
import me.ahoo.wow.ops.api.topology.RemoveTopology
import me.ahoo.wow.ops.api.topology.SyncTopology
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization

/**
 * The commands no caller of the ops context's gateway may send, whoever it is: the parked records
 * (`ops.parked.RecordParked`, `RecordResolved` and `RecordActionRefused`), which only the owning services' ledgers
 * publish through `wow.ops.commands` or the ops saga derives.
 *
 * `ops.topology.SyncTopology` is accepted only from a service's own identity ([Caller.service]) — normally ops's own
 * Manifest reader in process, and kept open on the internal port during rolling upgrades from older services (never
 * exposed on the public port, being `@InternalCommand`, and refused for any non-service caller).
 *
 * Every operator action (`ops.parked.Retry`, `Skip`, `MarkRecoverable`, `ApplyRetrySpec`, `ops.topology.RemoveTopology`)
 * and the framework's own system commands (`wow.*`) are decided by who the operators are: CoSec's policies where CoSec
 * decides, else [OperatorRole].
 */
class OpsAuthorizer : CommandAuthorizer {
    override suspend fun authorize(caller: Caller, action: CommandAction): Authorization = when {
        action.isSystem || ACTIONS.any(action::commandIs) -> Authorization.Allowed
        action.commandIs(SyncTopology::class.java) -> if (caller.service) {
            Authorization.Allowed
        } else {
            Authorization.Denied.of(
                "${action.type.name} is accepted only from a service identity over ${OpsContext.NAME}'s internal port.",
            )
        }

        else -> Authorization.Denied.of(
            "${action.type.name} is published by the owning service's ledger through ${OpsContext.NAME}'s " +
                "command topic alone.",
        )
    }

    companion object {
        /** An operator's actions on parked entries and topology contexts, by their command's class. */
        @JvmField
        val ACTIONS: List<Class<*>> = listOf(
            Retry::class.java,
            Skip::class.java,
            MarkRecoverable::class.java,
            ApplyRetrySpec::class.java,
            RemoveTopology::class.java,
        )
    }
}

/**
 * Who the operators are: it steps aside when CoSec decides (its policies of the actions); otherwise the
 * operator role decides: a caller with the role [OpsRoles.OPERATOR] may act on entries, remove topology contexts and
 * send the framework's system commands, a service's own identity ([Caller.service]) may record topology snapshots
 * ([SyncTopology], used by ops's Manifest reader and kept during rolling upgrades from older services), and no other
 * caller may.
 */
class OperatorRole : CommandAuthorizer {
    /** It decides Wow's operational commands too: an operator sends them, as any other action. */
    override val decidesOperational: Boolean get() = true

    override suspend fun authorize(caller: Caller, action: CommandAction): Authorization = when {
        caller.service && action.commandIs(SyncTopology::class.java) -> Authorization.Allowed
        caller.hasRole(OpsRoles.OPERATOR) -> Authorization.Allowed
        else -> Authorization.Denied.of(
            "${caller.subject ?: "An anonymous caller"} may not ${action.type.name}: it needs ${OpsRoles.OPERATOR}."
        )
    }
}
