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

package me.ahoo.wow.architecture

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AdmissionDecouplingRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `admission main sources should not reference ScheduleJobs, ShardedJobs, or ScheduleJobModel`() {
        AdmissionDecouplingRules.violations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `source rule should catch inlined ScheduleJobs const vals while ignoring KDoc comments`(@TempDir root: File) {
        val dir = File(root, "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/admission").apply { mkdirs() }
        File(dir, "Sample.kt").writeText(
            """
            package me.ahoo.wow.runtime.admission
            import me.ahoo.wow.api.schedule.ScheduleJobs
            /** KDoc mentioning [ScheduleJobs.RUN_JOB] is allowed. */
            fun bad(name: String): Boolean = name == ScheduleJobs.AGGREGATE || name == ScheduleJobs.TICK_JOB
            """.trimIndent(),
        )
        AdmissionDecouplingRules.violations(root).assert().containsExactly(
            "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/admission/Sample.kt:2",
            "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/admission/Sample.kt:4",
        )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
