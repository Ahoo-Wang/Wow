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

package me.ahoo.wow.analytics.catalog.testing

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spring.boot.node.WowModels
import me.ahoo.wow.test.server.WowServer
import me.ahoo.wow.test.server.wowServer
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.annotation.Bean

/**
 * A query node that only serves the datasets an analytics catalog publishes: another service than the catalog, with
 * `wow-analytics-catalog-client` and no aggregate of its own. It is on the catalog's class path in these tests, so it
 * states that it serves none of the contexts there; and it lives outside `me.ahoo.wow.analytics.catalog.server`, whose
 * component scan would take it for a configuration of the catalog's.
 */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
class DatasetSubscriberApp {
    @Bean
    @OptIn(InternalWowApi::class)
    fun subscriberModels(): WowModels = WowModels(providers = emptyList(), models = emptyList())
}

/**
 * Starts [DatasetSubscriberApp] in development with [properties], under a configuration name of its own, so it reads
 * nothing of the catalog's `application.yaml` on the class path.
 */
fun startSubscriber(vararg properties: Pair<String, Any>): WowServer = wowServer(
    DatasetSubscriberApp::class.java,
    listOf("dev"),
    mapOf(
        "spring.config.name" to "dataset-subscriber",
        "spring.application.name" to "dataset-subscriber",
        "wow.cosec.mode" to "disabled",
        "management.endpoint.health.show-details" to "always",
    ) + properties,
)
