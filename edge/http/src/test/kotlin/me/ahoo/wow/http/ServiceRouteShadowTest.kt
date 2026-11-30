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

package me.ahoo.wow.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestConflictException
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestMerger
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What the edge does with a service route whose first segment below its context is a pattern, which the merger
 * refuses (#7523): it mounts the aggregates' routes before the service routes, so a request that fills the pattern
 * with an aggregate's name, for a method and shape an aggregate's route answers, is answered by the aggregate.
 * `DELETE /shop/{kind}/{id}` with `kind = cart` deletes the cart, and the route's handler never sees it.
 */
class ServiceRouteShadowTest {
    private val manifest: Manifest = cartManifest().let { manifest ->
        val context = manifest.contexts.single()
        manifest.copyWith(
            contexts = listOf(
                context.copyWith(
                    routes = listOf(ServiceRouteManifest("remove", RouteManifest("DELETE", "/$CONTEXT/{kind}/{id}"))),
                ),
            ),
        )
    }

    private val removed = CopyOnWriteArrayList<String>()
    private val remove = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "remove"
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any? {
            removed += "${request.path("kind", String::class)}/${request.path("id", String::class)}"
            return null
        }
    }

    @Test
    fun `the edge answers an aggregate's route before a service route whose first segment a request fills with its name`() {
        // A Manifest not merged, as the edge would take one that skipped the merger.
        val node = HttpNode(manifest = manifest, serviceRoutes = ServiceRoutes(listOf(remove)))
        node.post("/$CONTEXT/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)

        node.client.delete().uri("/$CONTEXT/report/r-1").header("X-User", "alice").answer().status.assert()
            .isEqualTo(204)
        node.client.delete().uri("/$CONTEXT/cart/c-1").header("X-User", "alice").answer().status.assert()
            .isEqualTo(200)
        // The cart was deleted, by its lifecycle route; the route's handler saw the report alone.
        removed.assert().containsExactly("report/r-1")
        node.post("/$CONTEXT/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(410)

        // So the merger refuses the route, in the build and when a node assembles its Manifest.
        assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("shop.json", manifest)))
        }.conflicts.assert().anyMatch {
            it.startsWith("service route shop.remove (shop.json) begins, below its context, with the pattern {kind}")
        }
    }
}
