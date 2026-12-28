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

/**
 * The repository audits, the tests that hold files of the whole repository (documentation, shipped configurations,
 * other modules' sources) to a module's code, run in the module's `auditTest`, so that a change of those files alone
 * leaves its `test` cached. This holds the root build to the list of them, and each input to the task whose tests read
 * it: declared on the other one, a change of the file would leave a stale result cached, or run the whole suite again.
 */
class AuditTestsTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `the root build should list every repository audit`() {
        val declaration = AUDIT_TESTS.find(File(repositoryRoot, "build.gradle.kts").readText())
        TEST_CLASS.findAll(requireNotNull(declaration) { "build.gradle.kts declares no auditTests." }.value)
            .map { it.groupValues[1] }
            .toList().assert()
            .describedAs("auditTests of build.gradle.kts")
            .containsExactlyInAnyOrder(
                "HttpReferenceTest",
                "DocumentedQueriesTest",
                "BackendHelperGuardrailTest",
                "BackendNumbersReferenceTest",
                "ConfigurationKeysTest",
                "KeyLevelTest",
                "KeyNamingTest",
            )
    }

    @Test
    fun `each input should be declared on the task whose tests read it`() {
        AUDIT_INPUTS.forEach { (script, properties) ->
            val auditTest = taskBody(script, "auditTest")
            val test = taskBody(script, "test")
            properties.forEach { property ->
                auditTest.assert().describedAs("auditTest of $script").contains("\"$property\"")
                test.assert().describedAs("test of $script").doesNotContain("\"$property\"")
            }
        }
        UNIT_INPUTS.forEach { (script, tokens) ->
            taskBody(script, "test").assert().describedAs("test of $script").contains(tokens)
        }
    }

    /** What the build script at [script] configures on its test task [task], without the comments; empty if nothing. */
    private fun taskBody(script: String, task: String): String {
        val block = Regex("""^tasks\.named<Test>\("$task"\) \{\n(.*?)^\}""", BLOCK)
        return block.findAll(File(repositoryRoot, script).readText())
            .flatMap { it.groupValues[1].lines() }
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
        const val HTTP = "edge/http/build.gradle.kts"
        const val QUERY = "query/query/build.gradle.kts"
        const val QUERY_TCK = "query/query-tck/build.gradle.kts"
        const val SPRING_BOOT = "host/spring-boot/build.gradle.kts"

        /** A top-level block of a build script: it spans lines, and ends at the first that starts with its bracket. */
        val BLOCK = setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL)

        /** The declaration of `auditTests`, to the end of its list. */
        val AUDIT_TESTS = Regex("""^val auditTests\b.*?^\)""", BLOCK)

        /** A test class by its path in the source set, its simple name captured. */
        val TEST_CLASS = Regex(""""me/ahoo/wow/(?:\w+/)*(\w+)"""")

        /** The inputs only the audits read, by property name. */
        val AUDIT_INPUTS = mapOf(
            HTTP to listOf("documentedQueries"),
            QUERY to listOf("backendSources"),
            QUERY_TCK to listOf("backendNumbers"),
            SPRING_BOOT to listOf("deployManifests", "shippedConfigs", "moduleMetadata"),
        )

        /** What the unit tests read outside their module, by a text of its declaration. */
        val UNIT_INPUTS = mapOf(
            HTTP to listOf("ordersDescriptor.json", "problem-members.json", "shape-matrix.json"),
            QUERY to listOf(
                "manifestToolsSnapshots",
                "dialectGolden",
                "memory-source-cases.json",
                "dataset-descriptor.json",
                "query-language.md",
            ),
            QUERY_TCK to listOf("query-language.md"),
        )
    }
}
