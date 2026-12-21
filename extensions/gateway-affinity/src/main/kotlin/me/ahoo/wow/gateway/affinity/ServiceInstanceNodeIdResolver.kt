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

package me.ahoo.wow.gateway.affinity

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import org.springframework.cloud.client.ServiceInstance

/**
 * Resolves the logical Wow node id (`wow.node.id`) of a discovered [ServiceInstance].
 *
 * Used strictly as a whitelist lookup key against live discovery instances so an owner id carried in
 * `Wow-Route-Hint` is never dialed directly (SSRF defense).
 */
@ExperimentalWowApi
fun interface ServiceInstanceNodeIdResolver {
    /** Returns the logical Wow node id of [instance], or `null` when unknown. */
    fun resolve(instance: ServiceInstance): String?
}

/**
 * Default [ServiceInstanceNodeIdResolver] supporting both Spring Cloud registries (`wow-node` metadata written by
 * `wow-spring-cloud`) and Kubernetes `EndpointSlice` discovery (pod name metadata or [ServiceInstance.getInstanceId]).
 */
@ExperimentalWowApi
class DefaultServiceInstanceNodeIdResolver : ServiceInstanceNodeIdResolver {
    override fun resolve(instance: ServiceInstance): String? {
        val metadata = instance.metadata.orEmpty()
        for (key in METADATA_KEYS) {
            val value = metadata[key]?.trim()
            if (!value.isNullOrEmpty()) {
                return value
            }
        }
        return instance.instanceId?.trim()?.takeIf { it.isNotEmpty() }
    }

    private companion object {
        val METADATA_KEYS: List<String> = listOf(
            "wow-node",
            "k8s-pod-name",
            "pod-name",
            "kubernetes.io/pod-name",
        )
    }
}
