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
package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CONTEXT
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import org.junit.jupiter.api.Test

/**
 * A context's own commands ([me.ahoo.wow.manifest.ContextManifest.commands]), those of its schedule jobs, are compared
 * as an aggregate's commands are: one removed or changed breaks the clients that send it, one added is additive.
 */
class JobCommandCompatibilityTest {
    private val jobs = SystemCommands.jobs("shop")
    private val enable = jobs.first()
    private val scheduled = jobs.fold(BASELINE.context { it.copyWith(commands = jobs) }) { manifest, job ->
        manifest.def(Manifest.schemaKey(job.schema), schema("jobId" to STRING))
    }

    private fun changes(baseline: Manifest, current: Manifest) =
        ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }

    @Test
    fun `a context's job commands removed should break, added should be additive`() {
        val without = scheduled.context { it.copyWith(commands = emptyList()) }
        changes(scheduled, without).assert()
            .containsExactlyInAnyOrderElementsOf(jobs.map { "BREAKING $CONTEXT.commands[${it.name}]: command removed" })
        changes(without, scheduled).assert()
            .containsExactlyInAnyOrderElementsOf(jobs.map { "ADDITIVE $CONTEXT.commands[${it.name}]: command added" })
        changes(scheduled, scheduled).assert().isEmpty()
    }

    @Test
    fun `a job command's body and routes should be compared as an aggregate's command's`() {
        val key = Manifest.schemaKey(enable.schema)
        val entry = "$CONTEXT.commands[${enable.name}]"
        changes(scheduled, scheduled.def(key, schema("jobId" to STRING, "at" to STRING, required = listOf("at"))))
            .assert().containsExactly("BREAKING $entry.schema.at: ${CommandRolloutCompatibilityTest.REQUIRED}")
        // #7534: a value a newer node writes whenever its client gave none, refused by a node of the release before.
        changes(scheduled, scheduled.def(key, schema("jobId" to STRING, "note" to STRING)))
            .assert().containsExactly("BREAKING $entry.schema.note: ${CommandRolloutCompatibilityTest.DEFAULTED}")
        val nullable = mapOf("type" to listOf("string", "null"))
        changes(scheduled, scheduled.def(key, schema("jobId" to STRING, "note" to nullable)))
            .assert().containsExactly("ADDITIVE $entry.schema.note: optional field added")
        val unrouted = scheduled.context { context ->
            context.copyWith(
                commands = context.commands.map {
                    if (it.name == enable.name) it.copyWith(routes = emptyList()) else it
                },
            )
        }
        val route = enable.routes.single()
        changes(scheduled, unrouted).assert()
            .containsExactly("BREAKING $entry.routes: route ${route.method} ${route.path} removed")
        changes(unrouted, scheduled).assert()
            .containsExactly("ADDITIVE $entry.routes: route ${route.method} ${route.path} added")
    }
}
