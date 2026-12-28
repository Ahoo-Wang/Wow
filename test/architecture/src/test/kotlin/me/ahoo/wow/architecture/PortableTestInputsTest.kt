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
 * Guards Gradle build cache portability across runners and worktrees (`:architecture:test`, fed by the snapshot
 * captured in `test/architecture/build.gradle.kts` during `gradle.projectsEvaluated`): no `Test` task in the build
 * may embed an absolute or machine-specific path in its configured `systemProperties` or `jvmArgs`.
 */
class PortableTestInputsTest {
    @Test
    fun `no Test task should pass absolute or machine-specific paths in systemProperties or jvmArgs`() {
        val snapshotFile = File(
            requireNotNull(System.getProperty(SNAPSHOT_PROPERTY)) {
                "System property $SNAPSHOT_PROPERTY is not set."
            },
        )
        val parsed = PortableTestInputsRules.parseSnapshot(snapshotFile.readText())

        // Control check: verify test/architecture/build.gradle.kts captured the build's key Test tasks.
        parsed.tasks.map { it.taskPath }.toSet().assert()
            .describedAs("Test tasks captured by test/architecture/build.gradle.kts")
            .containsAll(CONTROL_TASKS)

        // Positive control: verify the real rootDir and gradleUserHomeDir canaries redacted by build.gradle.kts
        // are caught by PortableTestInputsRules.
        PortableTestInputsRules.findViolations(listOf(parsed.canary)).assert()
            .describedAs("Positive-control canary entries from test/architecture/build.gradle.kts")
            .containsExactlyInAnyOrder(
                "<canary>: systemProperty 'canary.gradleUserHome' contains <gradleUserHome> (<gradleUserHome>)",
                "<canary>: systemProperty 'canary.rootDir' contains <rootDir> (<rootDir>)",
            )

        val violations = PortableTestInputsRules.findViolations(parsed.tasks)
        violations.assert()
            .describedAs(
                "Test task systemProperties and jvmArgs must stay portable across checkouts and runners. " +
                    "Relativize repository paths with `projectDir.toPath().relativize(...).toString()` " +
                    "or pass host-specific paths via `CommandLineArgumentProvider`:\n${violations.joinToString("\n")}",
            )
            .isEmpty()
    }

    @Test
    fun `portable test input rules should reject absolute paths and accept relative paths`() {
        val prefixes = listOf(
            PortableTestInputsRules.MachinePrefix("<rootDir>", "/home/runner/work/Wow/Wow"),
            PortableTestInputsRules.MachinePrefix("<gradleUserHome>", "/home/runner/.gradle"),
            PortableTestInputsRules.MachinePrefix("<userHome>", "/home/runner"),
        )
        val snapshot = PortableTestInputsRules.TaskSnapshot(
            taskPath = ":runtime:test",
            systemProperties = mapOf(
                "wow-test.repository.root" to "/home/runner/work/Wow/Wow",
                "wow-test.gradle.userHome" to "/home/runner/.gradle",
                "wow-test.relative" to "../..",
                "wow-test.timeout" to "5 m",
                "wow-test.external" to "/opt/custom/path",
                "wow-test.windows" to "C:\\Users\\runner\\Wow",
            ),
            jvmArgs = listOf(
                "-Dlogback.configurationFile=../../config/logback.xml",
                "-Dlogback.configurationFile=/home/runner/work/Wow/Wow/config/logback.xml",
                "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
            ),
        )
        PortableTestInputsRules.findViolations(listOf(snapshot), prefixes).assert().containsExactlyInAnyOrder(
            ":runtime:test: systemProperty 'wow-test.external' is an absolute path (/opt/custom/path)",
            ":runtime:test: systemProperty 'wow-test.gradle.userHome' contains <gradleUserHome> (<gradleUserHome>)",
            ":runtime:test: systemProperty 'wow-test.repository.root' contains <rootDir> (<rootDir>)",
            ":runtime:test: systemProperty 'wow-test.windows' is an absolute path (C:\\Users\\runner\\Wow)",
            ":runtime:test: jvmArg '-Dlogback.configurationFile=<rootDir>/config/logback.xml' " +
                "contains <rootDir> (-Dlogback.configurationFile=<rootDir>/config/logback.xml)",
        )
    }

    @Test
    fun `portable test input rules should ignore filesystem root prefixes and non-path substrings`() {
        val prefixes = listOf(
            PortableTestInputsRules.MachinePrefix("<userHome>", "/"),
            PortableTestInputsRules.MachinePrefix("<userHome>", "/root"),
        )
        val snapshot = PortableTestInputsRules.TaskSnapshot(
            taskPath = ":example:test",
            systemProperties = mapOf(
                "wow-test.repository.root" to "../..",
                "wow-test.reports" to "build/simulation",
                "wow-test.mongo.url" to "mongodb://localhost:27017/root",
                "wow-test.flag" to "false",
            ),
            jvmArgs = listOf("-Dlogback.configurationFile=../../config/logback.xml"),
        )
        PortableTestInputsRules.findViolations(listOf(snapshot), prefixes).assert().isEmpty()
    }

    @Test
    fun `snapshot parser should round-trip escaped tabs, newlines, and backslashes`() {
        val content = listOf(
            "<canary>\tsystemProperty\tcanary.rootDir\t<rootDir>",
            ":demo:test\ttask\t\t",
            ":demo:test\tsystemProperty\tkey\tline1\\nline2\\tcol\\\\end",
            ":demo:test\tjvmArg\t0\t-Dlogback.configurationFile=../../config/logback.xml",
        ).joinToString("\n")
        val parsed = PortableTestInputsRules.parseSnapshot(content)
        parsed.canary.systemProperties.assert().isEqualTo(mapOf("canary.rootDir" to "<rootDir>"))
        parsed.tasks.assert().containsExactly(
            PortableTestInputsRules.TaskSnapshot(
                taskPath = ":demo:test",
                systemProperties = mapOf("key" to "line1\nline2\tcol\\end"),
                jvmArgs = listOf("-Dlogback.configurationFile=../../config/logback.xml"),
            ),
        )
    }

    private companion object {
        const val SNAPSHOT_PROPERTY = "wow-test.portable-inputs.snapshot"
        val CONTROL_TASKS = listOf(
            ":architecture:test",
            ":architecture:signatureTest",
            ":benchmark-server:test",
            ":clickhouse:test",
            ":console-relay:integrationTest",
            ":cosec:test",
            ":elasticsearch:integrationTest",
            ":eshop-basket-server:test",
            ":gradle-plugin:test",
            ":manifest-tools:test",
            ":query-tck:test",
            ":runtime:test",
            ":runtime:testOnSpringdocJackson",
            ":simulation:test",
            ":spi:test",
        )
    }
}
