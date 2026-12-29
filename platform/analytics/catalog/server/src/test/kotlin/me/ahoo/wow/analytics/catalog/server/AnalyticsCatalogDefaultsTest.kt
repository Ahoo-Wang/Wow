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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.cosec.CoSecCallerResolver
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.Test

/** The analytics catalog as it starts without a warehouse: in development, and behind the gateway. */
class AnalyticsCatalogDefaultsTest {
    @Test
    fun `in development a request without a user should be answered 401, the probes and the console's assets not`() {
        startCatalog("wow.analytics.catalog.watch.enabled" to false).use { node ->
            // No ClickHouse client: the catalog has no table.
            node.context.getBean(WarehouseCatalog::class.java).assert().isSameAs(WarehouseCatalog.NONE)
            val nobody = Who(emptyMap())
            // A command, a query and a route of the service's own.
            node.post("/analytics-catalog/source/s-1/draft-source", "{}", nobody)
                .assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
            node.sources(nobody).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
            node.get("/analytics-catalog/datasets/shop.orders/reference-actions", nobody)
                .assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
            node.sources(Who.ADMIN).assertOk()
            node.get("/actuator/health/liveness", nobody).status.assert().isEqualTo(OK)
            node.get("/actuator/health/readiness", nobody).status.assert().isNotEqualTo(UNAUTHORIZED)
            node.get("/index.html", nobody).status.assert().isNotEqualTo(UNAUTHORIZED)
        }
    }

    @Test
    fun `a console should read the settings it offers by, the connection, the approvals required and who decides`() {
        startCatalog(
            "wow.analytics.catalog.watch.enabled" to false,
            "wow.analytics.catalog.require-source-approval" to true,
        ).use { node ->
            val settings = node.get("/analytics-catalog/settings", Who.ADMIN).assertOk().json
            settings["connection"].asString().assert().isEqualTo(WarehouseCatalog.NONE.connection)
            settings["requireSourceApproval"].asBoolean().assert().isTrue()
            settings["requirePublicationApproval"].asBoolean().assert().isFalse()
            // Without CoSec deciding, the catalog's roles do: a console can tell a caller what its roles rule out.
            settings["rolesDecide"].asBoolean().assert().isTrue()
        }
    }

    @Test
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    fun `behind the gateway no request should be served on its headers' word`() {
        startCatalog("wow.analytics.catalog.watch.enabled" to false, profiles = listOf("cosec")).use { node ->
            node.context.getBean(CallerResolver::class.java).assert().isInstanceOf(CoSecCallerResolver::class.java)
            node.sources(Who.ADMIN).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        }
    }

    @Test
    @OptIn(InternalWowApi::class, WowSpi::class)
    fun `the catalog should share no DISPLAY value with peers by default`() {
        startCatalog("wow.analytics.catalog.watch.enabled" to false).use { node ->
            node.context.getBean(HttpQueries::class.java).displayShared.assert().isFalse()
            val call = CallWires.encode(
                CallWire(
                    commandId = "req-1",
                    tenantId = "t1",
                    causation = Causation("req-1", "req-1"),
                    operator = Operator("service:shop-service", "t1"),
                ),
            )
            val answer = node.server.internal.post(
                "/analytics-catalog/source/snapshot/query",
                """{"kind":"count"}""",
                mapOf(
                    WowHeaders.SERVICE to "shop-service",
                    WowHeaders.CALL to call,
                    WowHeaders.REVEAL to WowHeaders.REVEAL_DISPLAY,
                ),
            )
            answer.assertProblem(FORBIDDEN, FrameworkCodes.AUTH_FORBIDDEN)
            answer.text.assert().contains("wow.query.sensitivity.display-shared")
        }
    }

    private companion object {
        const val OK = 200
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
    }
}
