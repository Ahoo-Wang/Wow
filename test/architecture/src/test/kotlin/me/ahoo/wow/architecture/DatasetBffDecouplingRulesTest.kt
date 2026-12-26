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

/** The framework's independence of the Wow Insights dataset BFF ([DatasetBffDecouplingRules]). */
class DatasetBffDecouplingRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `no framework module should name the dataset BFF`() {
        DatasetBffDecouplingRules.violations(repositoryRoot, ArchitectureRules.MODULES).assert()
            .describedAs("The dataset BFF belongs to :analytics-insights-server, not to framework modules.")
            .isEmpty()
    }

    /** Control: the Wow Insights portal itself matches, as do config keys, `.bff` packages, and `DatasetBff` files. */
    @Test
    fun `the rule should catch portal BFF keys, packages, identifiers, and file paths`(@TempDir tempRoot: File) {
        listOf(
            "wow.bff.datasets.prefix",
            "WOW_BFF_DATASETS_TIMEOUT",
            "wow_bff",
            "package me.ahoo.wow.http.bff",
            "fun federatedDatasetBffRoutes()",
        ).forEach { sample ->
            DatasetBffDecouplingRules.PATTERN.containsMatchIn(sample).assert()
                .describedAs(sample)
                .isTrue()
        }
        DatasetBffDecouplingRules.violations(repositoryRoot, listOf(ArchitectureRules.ANALYTICS_INSIGHTS_SERVER))
            .assert().isNotEmpty()

        // Restoring FederatedDatasetBff.kt without mentioning wow.bff is still caught by path, package, and identifier.
        val restored = File(tempRoot, "edge/http/src/main/kotlin/me/ahoo/wow/http/bff/FederatedDatasetBff.kt")
        restored.parentFile.mkdirs()
        restored.writeText(
            """
            package me.ahoo.wow.http.bff
            fun federatedDatasetBffRoutes() = Unit
            """.trimIndent(),
        )
        val rel = "edge/http/src/main/kotlin/me/ahoo/wow/http/bff/FederatedDatasetBff.kt"
        DatasetBffDecouplingRules.violations(tempRoot, listOf(ArchitectureRules.HTTP)).assert()
            .contains(rel, "$rel:1", "$rel:2")
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
