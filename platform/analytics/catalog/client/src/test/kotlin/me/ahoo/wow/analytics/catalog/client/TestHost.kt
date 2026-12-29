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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.runtime.node.ServiceNode
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.reactive.context.ReactiveWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** A query node with no aggregates of its own, as one that only serves the catalog's datasets is. */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
class CatalogTestApp

/** The node's dataset backend, which a node that subscribes needs: the in-memory reference storage, with no rows. */
@Configuration(proxyBeanMethods = false)
class MemoryDatasets {
    @Bean
    fun memoryDatasetStorage(): InMemoryDatasetStorage = InMemoryDatasetStorage()
}

/** A node started in this JVM for development, on in-memory stores and ports the system chooses. */
class Host(val context: ConfigurableApplicationContext) : AutoCloseable {
    val node: ServiceNode get() = context.getBean(ServiceNode::class.java)
    val publicPort: Int = (context as ReactiveWebServerApplicationContext).webServer!!.port

    override fun close() {
        context.close()
    }
}

private val HOST_PROPERTIES: Map<String, Any> = mapOf(
    "spring.application.name" to "catalog-client-test",
    "spring.main.banner-mode" to "off",
    "spring.profiles.default" to "dev",
    "server.port" to 0,
    "server.address" to "127.0.0.1",
    "wow.internal.port" to 0,
    "wow.internal.host" to "127.0.0.1",
    "wow.cluster.drain-timeout" to "1s",
)

/** Starts a host of [sources], without a dataset backend by default, with [HOST_PROPERTIES] and [properties] over them. */
fun startHost(
    vararg properties: Pair<String, Any>,
    sources: List<Class<*>> = listOf(CatalogTestApp::class.java),
): Host = Host(
    SpringApplicationBuilder(*sources.toTypedArray())
        .properties(HOST_PROPERTIES + properties.toMap())
        .run(),
)
