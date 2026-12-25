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

package me.ahoo.wow.ops.testing

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.ops.server.OpsConfiguration
import me.ahoo.wow.ops.server.topology.TopologyReader
import me.ahoo.wow.ops.server.topology.TopologyReads
import me.ahoo.wow.ops.server.topology.TopologyReadsRoute
import me.ahoo.wow.runtime.manifest.ManifestLoader
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.node.WowModels
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.core.env.Environment
import java.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * Lives outside `me.ahoo.wow.ops.server` so `OpsServer`'s component scan never picks it up automatically; only tests
 * that explicitly pass it in `sources` shorten [TopologyReader]'s polling intervals.
 */
@Configuration(proxyBeanMethods = false)
class FastTopologyPolling {
    @Bean
    @Primary
    @OptIn(InternalWowApi::class)
    fun fastOpsTopologyReader(
        manifest: ObjectProvider<Manifest>,
        client: ObjectProvider<WowClient>,
        commands: ObjectProvider<CommandClient>,
        node: ObjectProvider<ServiceNode>,
        clock: ObjectProvider<Clock>,
        environment: Environment,
    ): TopologyReader = OpsConfiguration.newTopologyReader(
        manifest = manifest,
        client = client,
        commands = commands,
        launch = { loop, round -> node.getObject().launchWorker(loop, round) },
        standby = { node.ifAvailable?.standby == true },
        clock = clock,
        environment = environment,
        interval = 50.milliseconds,
        retryInterval = 50.milliseconds,
    )
}

/**
 * Minimal real Wow Spring Boot peer server exposing an `eshop-ordering` context in its Manifest on its real internal
 * port (with Wow's real internal-port service-identity check), living outside `me.ahoo.wow.ops.server` so `OpsServer`
 * never scans it.
 */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
class OrderingPeerServer {
    @Bean
    fun peerTopologyReadsRoute(): TopologyReadsRoute = TopologyReadsRoute { TopologyReads(emptyList()) }

    @Bean
    @Primary
    @OptIn(InternalWowApi::class)
    fun orderingPeerManifest(
        loader: ManifestLoader,
        models: WowModels,
        identity: NodeIdentity,
    ): Manifest {
        val base = loader.load(ServiceInfo(identity.service), models.providers)
        return Manifest(
            format = base.format,
            service = ServiceInfo(identity.service, "1.0.0"),
            contexts = base.contexts + ContextManifest(
                name = "eshop-ordering",
                description = "The eShop ordering context",
            ),
            errors = base.errors,
            defs = base.defs,
            requires = base.requires,
        )
    }
}
