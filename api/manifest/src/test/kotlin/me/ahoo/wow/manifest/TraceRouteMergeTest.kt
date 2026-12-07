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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Verifies #7929: the merge refuses a command route ending in `trace` (such as `GET /{context}/{aggregate}/{id}/state/trace`),
 * just as it refuses one ending in `state` or `query`.
 */
class TraceRouteMergeTest {
    @Test
    fun `a command route on the trace path with the trace's method should be refused, as one on the state read is`() {
        val cart = Manifests.cart()
        val trace = CommandManifest(
            name = "TraceOrder",
            schema = Manifest.schemaRef("sample.TraceOrder"),
            creation = Creation.NONE,
            routes = listOf(RouteManifest("GET", CommandRoutes.tracePath("shop", "cart"))),
        )
        val fragment = Manifests.fragment(aggregates = listOf(cart.copyWith(commands = cart.commands + trace)))
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts
        conflicts.assert().containsExactly(
            "route GET /shop/cart/{id}/state/trace of shop.cart.TraceOrder (a.json) ends in a segment the " +
                "framework reserves",
        )
    }
}
