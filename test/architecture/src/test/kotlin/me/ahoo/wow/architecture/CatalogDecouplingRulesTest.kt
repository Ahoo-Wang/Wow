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
import java.io.File

/** The framework's independence of the analytics catalog ([CatalogDecouplingRules]). */
class CatalogDecouplingRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `no framework module should name the analytics catalog`() {
        val framework = ArchitectureRules.MODULES - ArchitectureRules.PLATFORM_MODULES.toSet() -
            ArchitectureRules.ANALYTICS_CATALOG_CLIENT

        CatalogDecouplingRules.violations(repositoryRoot, framework).assert()
            .describedAs("Move what knows the catalog to :analytics-catalog-client, which depends on the framework.")
            .isEmpty()
    }

    /** The control: every prohibited category (route, every client key, artifact, package, types) must match. */
    @Test
    fun `the rule should catch every catalog category and every client key`() {
        val keys = CatalogDecouplingRules.clientKeys(repositoryRoot)
        keys.assert().contains("wow.query.dataset.precedence", "wow.query.dataset.catalog.endpoint")
        val pattern = CatalogDecouplingRules.matcher(keys)

        val samples = listOf(
            "route" to "GET /analytics-catalog/publications",
            "artifact" to "me.ahoo.wow:wow-analytics-catalog-client",
            "gradle-project" to """implementation(project(":analytics-catalog-client"))""",
            "package" to "import me.ahoo.wow.analytics.catalog.client.PublicationFeed",
            "type-precedence" to "enum class DatasetPrecedence",
            "type-codec" to "PublicationCodec.decode(pub)",
            "type-feed" to "val feed: PublicationFeed",
            "type-published" to "PublishedDatasetDescriptor",
        ) + keys.flatMap { key ->
            val env = key.uppercase().replace('.', '_').replace('-', '_')
            listOf("key:$key" to key, "env:$env" to env)
        }

        samples.forEach { (category, sample) ->
            pattern.containsMatchIn(sample).assert()
                .describedAs("CatalogDecouplingRules must match $category sample [$sample]")
                .isTrue()
        }
        CatalogDecouplingRules.violations(repositoryRoot, listOf(ArchitectureRules.ANALYTICS_CATALOG_CLIENT))
            .assert().isNotEmpty()
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
