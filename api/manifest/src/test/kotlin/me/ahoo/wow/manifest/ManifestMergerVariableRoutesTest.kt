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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A service route whose first segment below its context is a variable (#7523): a request may fill it with an
 * aggregate's name, or with `schedule` in a context with jobs, and the edge answers those routes first, so
 * `DELETE /shop/{kind}/{id}` with `kind = cart` deletes the cart. The merger refuses it, as it refuses a first segment
 * that names an aggregate.
 */
class ManifestMergerVariableRoutesTest {
    private fun fragment(
        route: RouteManifest,
        aggregates: Boolean = true,
        jobs: Boolean = false,
    ): ManifestFragment = ManifestFragment(
        "a.json",
        Manifests.fragment().let { fragment ->
            val context = fragment.contexts.single()
            fragment.copyWith(
                contexts = listOf(
                    context.copyWith(
                        aggregates = if (aggregates) context.aggregates else emptyList(),
                        subscriptions = if (aggregates) context.subscriptions else emptyList(),
                        published = if (aggregates) context.published else emptyList(),
                        commands = if (jobs) SystemCommands.jobs(context.name) else emptyList(),
                        routes = listOf(ServiceRouteManifest("remove", route)),
                    ),
                ),
            )
        },
    )

    private fun conflicts(fragment: ManifestFragment): List<String> =
        assertThrows<ManifestConflictException> { ManifestMerger.merge(listOf(fragment)) }.conflicts

    @Test
    fun `a service route beginning with a variable should be refused, naming what the variable may take`() {
        conflicts(fragment(RouteManifest("DELETE", "/shop/{kind}/{id}"))).assert().containsExactly(
            "service route shop.remove (a.json) begins with a variable, which a request may fill with cart, whose " +
                "routes are answered first: DELETE /shop/{kind}/{id}",
        )
        // With jobs, the job aggregate's segment too; of any method and length.
        conflicts(fragment(RouteManifest("GET", "/shop/{kind}"), jobs = true)).assert().containsExactly(
            "service route shop.remove (a.json) begins with a variable, which a request may fill with cart or " +
                "schedule, whose routes are answered first: GET /shop/{kind}",
        )
        conflicts(fragment(RouteManifest("POST", "/shop/{kind}/x"), aggregates = false, jobs = true)).assert()
            .containsExactly(
                "service route shop.remove (a.json) begins with a variable, which a request may fill with " +
                    "schedule, whose routes are answered first: POST /shop/{kind}/x",
            )
    }

    @Test
    fun `a variable after the first segment, or in a context with no aggregate and no job, should merge`() {
        ManifestMerger.merge(listOf(fragment(RouteManifest("DELETE", "/shop/reports/{id}")))).contexts.single()
            .routes.map { it.route.path }.assert().containsExactly("/shop/reports/{id}")
        // Nothing of the context answers below it first: no aggregate, no job.
        ManifestMerger.merge(listOf(fragment(RouteManifest("DELETE", "/shop/{kind}/{id}"), aggregates = false)))
            .contexts.single().routes.map { it.route.path }.assert().containsExactly("/shop/{kind}/{id}")
    }
}
