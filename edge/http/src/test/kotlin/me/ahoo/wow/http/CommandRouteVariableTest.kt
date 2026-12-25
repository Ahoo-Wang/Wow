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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ManifestConflictException
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestMerger
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test

/**
 * Verifies that command routes address an aggregate via `{id}` alone, while unaddressed routes generate a server-chosen
 * id and non-`{id}` command route variables are refused during Manifest merge.
 */
class CommandRouteVariableTest {
    @Test
    fun `command routes address the aggregate by {id} while non-{id} command route variables are refused at merge`() {
        val node = HttpNode(manifest = cartManifest())
        // Addressed by {id}: acts on c-1.
        node.post("/shop/cart/c-1/open-cart").status.assert().isEqualTo(200)
        node.get("/shop/cart/c-1/state").status.assert().isEqualTo(200)

        // Unaddressed route still generates a server-chosen id.
        val generated = node.post("/shop/cart/open-cart")
        generated.status.assert().isEqualTo(200)
        val generatedId = generated.body!!["ref"]["id"].asString()
        generatedId.assert().isNotBlank().isNotEqualTo("c-1")

        // Lifecycle DELETE addressed by {id}: deletes c-1.
        val deleted = node.client.delete().uri("/shop/cart/c-1").header("X-User", "alice").answer()
        deleted.status.assert().isEqualTo(200)
        deleted.body!!["ref"]["id"].asString().assert().isEqualTo("c-1")
        node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(410)

        // Non-{id} variable on a command route is refused when merging the Manifest.
        val renamed = cartManifest().copyWith(
            contexts = cartManifest().contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands.map { command ->
                                if (command.name == SystemCommands.DELETE_AGGREGATE) {
                                    command.copyWith(
                                        routes = listOf(RouteManifest(CommandRoutes.DELETE, "/shop/cart/{cartId}")),
                                    )
                                } else {
                                    command
                                }
                            },
                        )
                    },
                )
            },
        )
        assertThrownBy<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("cart.json", renamed)))
        }.message().contains("/shop/cart/{cartId}", "{id}")
    }
}
