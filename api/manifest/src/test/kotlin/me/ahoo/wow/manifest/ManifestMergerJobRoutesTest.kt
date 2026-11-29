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
 * A context's job routes are the routes by id of its built-in job aggregate, `schedule`, each ending in its system
 * name, as an aggregate's lifecycle routes do; in a context with jobs that segment is the job aggregate's, as an
 * aggregate's name is its own.
 */
class ManifestMergerJobRoutesTest {
    private fun fragment(jobs: Boolean): ManifestFragment = ManifestFragment(
        "a.json",
        Manifests.fragment().let { fragment ->
            val context = fragment.contexts.single()
            fragment.copyWith(
                contexts = listOf(
                    context.copyWith(
                        commands = if (jobs) SystemCommands.jobs(context.name) else emptyList(),
                        routes = listOf(ServiceRouteManifest("today", RouteManifest("GET", "/shop/schedule/today"))),
                    ),
                ),
            )
        },
    )

    @Test
    fun `a context's job routes should be the job aggregate's routes by id, ending in the system names`() {
        SystemCommands.jobs("shop").map { command -> command.routes.single().let { "${it.method} ${it.path}" } }
            .assert().containsExactly(
                "POST /shop/schedule/{id}/wow.schedule.enable-job",
                "POST /shop/schedule/{id}/wow.schedule.reschedule-job",
                "POST /shop/schedule/{id}/wow.schedule.disable-job",
            )
    }

    @Test
    fun `a service route below the job aggregate's segment should be refused in a context with jobs alone`() {
        assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(fragment(jobs = true)))
        }.conflicts.assert().containsExactly(
            "service route shop.today (a.json) takes a segment an aggregate, the jobs or the framework reserves: " +
                "GET /shop/schedule/today",
        )
        ManifestMerger.merge(listOf(fragment(jobs = false))).contexts.single().routes.map { it.name }
            .assert().containsExactly("today")
    }
}
