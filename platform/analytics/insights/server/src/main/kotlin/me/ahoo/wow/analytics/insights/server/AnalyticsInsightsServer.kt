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

package me.ahoo.wow.analytics.insights.server

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * Wow Insights portal server: a thin, database-free WebFlux host composing the Federated Dataset BFF
 * (`wow.bff.datasets.*`), the optional `/view-store/...` relay (`wow.console.view-store.*`), and static hosting for
 * the Insights SPA (`ui/`).
 */
@SpringBootApplication(
    proxyBeanMethods = false,
    excludeName = [
        "me.ahoo.wow.spring.boot.WowAutoConfiguration",
        "me.ahoo.wow.spring.boot.query.QueryAutoConfiguration",
        "me.ahoo.wow.spring.boot.transport.InMemoryTopicsAutoConfiguration",
        "me.ahoo.wow.spring.boot.transport.TransportAutoConfiguration",
        "me.ahoo.wow.spring.boot.transport.SinkAutoConfiguration",
        "me.ahoo.wow.spring.boot.observability.HealthAutoConfiguration",
        "me.ahoo.wow.spring.boot.observability.ObservabilityAutoConfiguration",
        "me.ahoo.wow.spring.boot.observability.NodeSamplerAutoConfiguration",
        "me.ahoo.wow.spring.boot.openapi.SpringdocAutoConfiguration",
        "me.ahoo.wow.spring.boot.security.CoSecRouteMapAutoConfiguration",
        "me.ahoo.wow.spring.boot.security.CoSecAuthorizersAutoConfiguration",
        "me.ahoo.wow.spring.boot.store.DataSourceAutoConfiguration",
        "me.ahoo.wow.spring.boot.store.MongoPoolAutoConfiguration",
        "me.ahoo.wow.spring.boot.store.MongoClientAutoConfiguration",
        "me.ahoo.wow.spring.boot.store.ClickHouseClientAutoConfiguration",
    ],
)
class AnalyticsInsightsServer

fun main(args: Array<String>) {
    runApplication<AnalyticsInsightsServer>(*args)
}
