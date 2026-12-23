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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The one assembly of a service's Manifest from its modules' fragments, the build's (`mergeManifest`) and the node's at
 * startup alike, so the Manifest a service serves is the one its build wrote. In each fragment a subscription of
 * another context's events by type is given the aggregates the peer contracts list them under ([PeerSources]), and
 * each command referred to by its class is named by its wire name, as the service's contexts and the peer contracts
 * decide it ([CommandReferences]); then the fragments are merged ([ManifestMerger]), naming the service. In that order,
 * what only those references held has left each fragment before two of them are compared: another context's class
 * takes no name from the service's own.
 */
@InternalWowApi
object ManifestAssembly {
    /**
     * The Manifest of [service], assembled from [fragments] with the peer [contracts]; [locate] finds a class on the
     * class path, which an event no contract lists is named with ([PeerSources.resolve]). A command a saga refers to
     * by its class is named by the command it is ([CommandReferences.resolve]), a system command by [systemCommands],
     * the system names of the commands a saga sends by their classes' binary names: every caller gives the same
     * set, or the node would serve another Manifest than its build wrote.
     *
     * @throws ContractException with the problems of every fragment's subscriptions, before the fragments are merged.
     */
    fun assemble(
        fragments: List<ManifestFragment>,
        service: ServiceInfo,
        contracts: List<Manifest>,
        systemCommands: Map<String, String>,
        locate: (String) -> String?,
    ): Manifest {
        val commands = CommandReferences(fragments.map { it.manifest } + contracts, systemCommands)
        val problems = mutableListOf<String>()
        val resolved = fragments.mapNotNull { fragment ->
            try {
                val read = PeerSources.resolve(fragment.manifest, contracts, locate)
                ManifestFragment(fragment.source, commands.resolve(read))
            } catch (failure: ContractException) {
                problems += failure.problems
                null
            }
        }
        if (problems.isNotEmpty()) {
            throw ContractException(problems)
        }
        return ManifestMerger.merge(resolved, service)
    }
}
