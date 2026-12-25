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

package me.ahoo.wow.runtime.node

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.spi.call.RouteCommandNames

/**
 * Resolves stable command names for service-route derived request ids (#11094) from a node's local [registry]
 * (both decided and mounted commands, with their aliases) and its [contracts] (local Manifest and peer contracts).
 *
 * When a request leaves its [AggregateType] out (`type == null`), candidates come from the same set the gateway and
 * routed command client use (`CommandGateway.aggregatesOf`): local models first, then peer contracts outside local
 * contexts; only a command taken by a single aggregate resolves.
 */
@InternalWowApi
class NodeRouteCommandNames(
    private val registry: ModelRegistry,
    private val contracts: ContractDirectory,
) : RouteCommandNames {
    override fun nameOf(type: AggregateType?, command: Class<*>): String? {
        val target = type ?: aggregatesOf(command).singleOrNull() ?: return null
        registry.find(target)?.let { model ->
            val found = model.findCommandType(command)
                ?: model.mountedCommandTypes.firstOrNull { it.type == command }
            return found?.let { it.aliases.firstOrNull() ?: it.name }
        }
        if (contracts.isLocal(target.context)) return null
        return contracts.commands.derivedNameOf(target.toString(), command)
    }

    private fun aggregatesOf(command: Class<*>): List<AggregateType> {
        val local = registry.models.filter { model ->
            model.findCommandType(command) != null || model.mountedCommandTypes.any { it.type == command }
        }.map { it.type }
        val peers = contracts.aggregatesOfClass(command.name).filterNot { contracts.isLocal(it.context) }
        return (local + peers).distinct()
    }
}
