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

package me.ahoo.wow.cosec

import me.ahoo.cosec.document.route.RouteMap
import me.ahoo.cosec.document.route.RouteMapCodec
import me.ahoo.cosec.document.route.RouteResolution
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test

/** [CoSecActions]: one action name for a command's HTTP route and for the command in the process (D367). */
class CoSecActionsTest {
    private val manifest = Manifest(
        service = cartManifest().service,
        contexts = cartManifest().contexts.map { context ->
            ContextManifest(
                name = context.name,
                aggregates = context.aggregates,
                commands = context.commands,
                routes = listOf(ServiceRouteManifest("summary", RouteManifest("GET", "/shop/summaries/{day}"))),
            )
        },
    )
    private val routes = RouteMap.of(
        CoSecActions.routes(manifest).routes.map { RouteMap.Located(it, "cosec-routes.json") }
    )

    private fun resolve(method: String, path: String): String {
        val mapped = routes.resolve(method, path) as RouteResolution.Mapped
        val resource = mapped.resource.let { if (it.id.isEmpty()) it.type else "${it.type}/${it.id}" }
        return "${mapped.action.namespace}:${mapped.action.verb} $resource"
    }

    @Test
    fun `a command route is the command's action on its aggregate`() {
        resolve("POST", "/shop/cart/c-1/add-item").assert().isEqualTo("shop:AddItem cart/c-1")
        resolve("POST", "/shop/cart/c-1/open-cart").assert().isEqualTo("shop:OpenCart cart/c-1")
    }

    @Test
    fun `a route that names no aggregate is on the aggregate type alone`() {
        resolve("POST", "/shop/cart/open-cart").assert().isEqualTo("shop:OpenCart cart")
    }

    @Test
    fun `the system commands' routes are their actions on the aggregates they run on`() {
        resolve("DELETE", "/shop/cart/c-1").assert().isEqualTo("shop:wow.lifecycle.DeleteAggregate cart/c-1")
        resolve(
            "POST",
            "/shop/cart/wow.snapshot.rebuild-snapshot"
        ).assert().isEqualTo("shop:wow.snapshot.RebuildSnapshot snapshot/cart")
        resolve(
            "POST",
            "/shop/schedule/report/wow.schedule.enable-job"
        ).assert().isEqualTo("shop:wow.schedule.EnableJob schedule/report")
    }

    @Test
    fun `a service route is its action on the route`() {
        resolve("GET", "/shop/summaries/mon").assert().isEqualTo("shop:summary route/summary")
    }

    @Test
    fun `an internal command's routes are not mapped, as the public port does not serve them`() {
        val internal = Manifest(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands.map { it.copyWith(internal = it.name == "AddItem") },
                        )
                    },
                )
            },
        )
        val mapped = RouteMap.of(CoSecActions.routes(internal).routes.map { RouteMap.Located(it, "cosec-routes.json") })
        mapped.resolve("POST", "/shop/cart/c-1/add-item").assert().isSameAs(RouteResolution.Unmapped)
        mapped.resolve("POST", "/shop/cart/c-1/open-cart").assert().isNotSameAs(RouteResolution.Unmapped)
    }

    @Test
    fun `a mounted command's routes are its action, as every command route the public port serves`() {
        val mounted = Manifest(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands + CommandManifest(
                                name = "ImportCart",
                                schema = Manifest.schemaRef("ImportCart"),
                                routes = CommandRoutes.of(CONTEXT, "cart", "ImportCart", Creation.NONE, true),
                                mounted = true,
                            ),
                        )
                    },
                )
            },
        )
        val mapped = RouteMap.of(CoSecActions.routes(mounted).routes.map { RouteMap.Located(it, "cosec-routes.json") })
        fun decided(path: String): String {
            val resolved = mapped.resolve("POST", path) as RouteResolution.Mapped
            val resource = resolved.resource.let { if (it.id.isEmpty()) it.type else "${it.type}/${it.id}" }
            return "${resolved.action.namespace}:${resolved.action.verb} $resource"
        }
        decided("/shop/cart/import-cart").assert().isEqualTo("shop:ImportCart cart")
        decided("/shop/cart/c-1/import-cart").assert().isEqualTo("shop:ImportCart cart/c-1")
        decided("/shop/cart/c-1/add-item").assert().isEqualTo("shop:AddItem cart/c-1")
    }

    @Test
    fun `a command both mounted and internal is not mapped, as the public port does not serve it`() {
        val mapped = RouteMap.of(
            CoSecActions.routes(cartManifest(mounted = true, internal = setOf("ImportCart"))).routes
                .map { RouteMap.Located(it, "cosec-routes.json") },
        )
        mapped.resolve("POST", "/shop/cart/import-cart").assert().isSameAs(RouteResolution.Unmapped)
        mapped.resolve("POST", "/shop/cart/c-1/import-cart").assert().isSameAs(RouteResolution.Unmapped)
        mapped.resolve("POST", "/shop/cart/c-1/add-item").assert().isNotSameAs(RouteResolution.Unmapped)
    }

    @Test
    fun `the queries are not mapped, CoSec reads them on their path`() {
        routes.resolve("GET", "/shop/cart/c-1/state").assert().isSameAs(RouteResolution.Unmapped)
    }

    @Test
    fun `the route map is written as CoSec reads it, named after the service`() {
        val document = CoSecActions.routes(manifest)
        document.service.assert().isEqualTo("shop-service")
        val read = RouteMapCodec.decode(RouteMapCodec.encode(document), "cosec-routes.json")
        read.routes.map { "${it.method} ${it.path} ${it.action} ${it.resource}" }.assert()
            .isEqualTo(document.routes.map { "${it.method} ${it.path} ${it.action} ${it.resource}" })
        CoSecActions.routes(Manifest()).service.assert().isEqualTo("wow")
    }

    @Test
    fun `command and job routes whose id variable is not spelled id map to the aggregate resource by that variable`() {
        val renamed = Manifest(
            service = manifest.service,
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands.map { command ->
                                if (command.name != "OpenCart") {
                                    command
                                } else {
                                    command.copyWith(
                                        routes = listOf(
                                            RouteManifest(CommandRoutes.POST, "/shop/cart/{cartId}/open-cart"),
                                            RouteManifest(CommandRoutes.POST, "/shop/cart/open-cart"),
                                        ),
                                    )
                                }
                            },
                        )
                    },
                    commands = context.commands.map { command ->
                        if (command.name != "wow.schedule.EnableJob") {
                            command
                        } else {
                            command.copyWith(
                                routes = listOf(
                                    RouteManifest(CommandRoutes.POST, "/shop/schedule/{jobId}/wow.schedule.enable-job"),
                                    RouteManifest(CommandRoutes.POST, "/shop/schedule/wow.schedule.enable-job"),
                                ),
                            )
                        }
                    },
                )
            },
        )
        val mapped = RouteMap.of(
            CoSecActions.routes(renamed).routes.map { RouteMap.Located(it, "cosec-routes.json") },
        )
        fun decided(path: String): String {
            val resolved = mapped.resolve("POST", path) as RouteResolution.Mapped
            val resource = resolved.resource.let { if (it.id.isEmpty()) it.type else "${it.type}/${it.id}" }
            return "${resolved.action.namespace}:${resolved.action.verb} $resource"
        }
        decided("/shop/cart/c-1/open-cart").assert().isEqualTo("shop:OpenCart cart/c-1")
        decided("/shop/cart/open-cart").assert().isEqualTo("shop:OpenCart cart")
        decided("/shop/schedule/report/wow.schedule.enable-job").assert()
            .isEqualTo("shop:wow.schedule.EnableJob schedule/report")
        decided("/shop/schedule/wow.schedule.enable-job").assert()
            .isEqualTo("shop:wow.schedule.EnableJob schedule")
    }
}
