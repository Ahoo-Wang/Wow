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

/** `host/spring-boot` `CoroutineScope` and `RoutesScope` lifecycle guardrails ([HostLifecycleRules]). */
class HostLifecycleRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `every CoroutineScope in spring-boot should be lifecycle-managed and cancelled`() {
        HostLifecycleRules.unmanagedScopes(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `every route factory mounted by spring-boot should receive routes scope`() {
        HostLifecycleRules.unscopedRoutes(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `orphan CoroutineScope and unscoped route factory calls are caught`(@TempDir root: File) {
        val dir = File(root, "${ArchitectureRules.SPRING_BOOT.dir}/src/main/kotlin/me/ahoo/wow/spring/boot/sample")
        dir.mkdirs()
        File(dir, "LeakyHost.kt").writeText(
            """
            package me.ahoo.wow.spring.boot.sample
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.SupervisorJob

            class LeakyHost {
                private val orphan = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                fun routes() = federatedDatasetBffRoutes(options, fetcher)
            }
            """.trimIndent(),
        )
        File(dir, "CleanHost.kt").writeText(
            """
            package me.ahoo.wow.spring.boot.sample
            import kotlinx.coroutines.CoroutineScope
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.SupervisorJob
            import kotlinx.coroutines.cancel
            import org.springframework.context.SmartLifecycle

            class CleanHost : SmartLifecycle {
                private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                fun routes(routes: RoutesScope) = federatedDatasetBffRoutes(options, fetcher, scope = routes.scope)
                override fun start() {}
                override fun stop() = scope.cancel()
                override fun isRunning(): Boolean = true
            }
            """.trimIndent(),
        )
        val leakyPath = "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/sample/LeakyHost.kt"
        HostLifecycleRules.unmanagedScopes(root).assert().containsExactly(leakyPath)
        HostLifecycleRules.unscopedRoutes(root).assert().containsExactly("$leakyPath:8: federatedDatasetBffRoutes")
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
