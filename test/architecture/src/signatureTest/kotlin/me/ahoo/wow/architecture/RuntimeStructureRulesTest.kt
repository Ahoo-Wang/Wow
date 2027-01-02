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

import com.tngtech.archunit.ArchConfiguration
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.library.freeze.FreezingArchRule
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.archfixture.alpha.Alpha
import me.ahoo.wow.runtime.archfixture.beta.Beta
import me.ahoo.wow.runtime.node.archfixture.NodeTarget
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

class RuntimeStructureRulesTest {
    private val runtimeClasses: JavaClasses by lazy {
        val repositoryRoot = File(
            requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." },
        ).canonicalFile
        RuntimeStructureRules.importRuntimeClasses(repositoryRoot)
    }

    @Test
    fun `runtime package cycles should match the frozen ArchUnit store`() {
        runtimeClasses.isEmpty().assert().isFalse()
        FreezingArchRule.freeze(RuntimeStructureRules.packageCyclesRule()).check(runtimeClasses)
    }

    @Test
    fun `runtime node composition root should match the frozen ArchUnit store`() {
        runtimeClasses.isEmpty().assert().isFalse()
        FreezingArchRule.freeze(RuntimeStructureRules.nodeIsCompositionRootRule()).check(runtimeClasses)
    }

    @Test
    fun `runtime admission package should not reference ScheduleJobs`() {
        runtimeClasses.isEmpty().assert().isFalse()
        RuntimeStructureRules.admissionDoesNotReferenceScheduleJobsRule().check(runtimeClasses)
    }

    @Test
    fun `admissionDoesNotReferenceScheduleJobsRule should catch a synthetic ScheduleJobs reference`() {
        val classes = ClassFileImporter().importClasses(
            me.ahoo.wow.runtime.admission.archfixture.ForbiddenScheduleRef::class.java,
        )
        RuntimeStructureRules.admissionDoesNotReferenceScheduleJobsRule()
            .evaluate(classes).failureReport.details
            .assert().isNotEmpty()
    }

    @Test
    fun `packageCyclesRule should catch a synthetic package cycle`() {
        val classes = ClassFileImporter().importClasses(Alpha::class.java, Beta::class.java)
        RuntimeStructureRules.packageCyclesRule("me.ahoo.wow.runtime.archfixture.(*)..")
            .evaluate(classes).failureReport.details
            .assert()
            .containsExactlyInAnyOrder(
                "Slice alpha -> Slice beta participates in a package cycle",
                "Slice beta -> Slice alpha participates in a package cycle",
            )
    }

    @Test
    fun `nodeIsCompositionRootRule should catch a synthetic node dependency and collapse nested classes`() {
        val classes = ClassFileImporter().importClasses(
            Alpha::class.java,
            Alpha(null).anonymous.javaClass,
            NodeTarget::class.java,
        )
        RuntimeStructureRules.nodeIsCompositionRootRule()
            .evaluate(classes).failureReport.details
            .assert()
            .containsExactly(
                "me.ahoo.wow.runtime.archfixture.alpha.Alpha -> " +
                    "me.ahoo.wow.runtime.node.archfixture.NodeTarget depends on me.ahoo.wow.runtime.node..",
            )
    }

    @Test
    fun `frozen store should stay read-only until store updates are enabled`(@TempDir storeDir: File) {
        val rule = RuntimeStructureRules.packageCyclesRule("me.ahoo.wow.runtime.archfixture.(*)..")
        val cyclic = ClassFileImporter().importClasses(Alpha::class.java, Beta::class.java)
        val clean = ClassFileImporter().importClasses(Beta::class.java)

        ArchConfiguration.withThreadLocalScope { config ->
            config.setProperty("freeze.store.default.path", storeDir.absolutePath)
            config.setProperty("freeze.store.default.allowStoreCreation", "true")
            config.setProperty("freeze.store.default.allowStoreUpdate", "true")
            FreezingArchRule.freeze(rule).check(cyclic)

            config.setProperty("freeze.store.default.allowStoreCreation", "false")
            config.setProperty("freeze.store.default.allowStoreUpdate", "false")
            assertThrows<RuntimeException> { FreezingArchRule.freeze(rule).check(clean) }
                .message.assert().contains("allowStoreUpdate=true")

            config.setProperty("freeze.store.default.allowStoreUpdate", "true")
            FreezingArchRule.freeze(rule).check(clean)
            config.setProperty("freeze.store.default.allowStoreUpdate", "false")
            FreezingArchRule.freeze(rule).check(clean)
        }
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
