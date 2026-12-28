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

        val tasksByPath = parsed.tasks.associateBy { it.taskPath }

        // Control check: verify test/architecture/build.gradle.kts captured the build's key Test tasks,
        // including real systemProperties, jvmArgs, and afterEvaluate-copied testOnSpringdocJackson properties.
        tasksByPath.keys.assert()
            .describedAs("Test tasks captured by test/architecture/build.gradle.kts")
            .containsAll(CONTROL_TASKS)
        tasksByPath.getValue(":spi:test").systemProperties["wow-test.repository.root"]
            ?.replace('\\', '/').assert()
            .describedAs(":spi:test captured wow-test.repository.root")
            .isEqualTo("../..")
        tasksByPath.getValue(":spi:testOnSpringdocJackson").systemProperties["wow-test.repository.root"]
            ?.replace('\\', '/').assert()
            .describedAs(":spi:testOnSpringdocJackson captured afterEvaluate-copied wow-test.repository.root")
            .isEqualTo("../..")
        tasksByPath.getValue(":runtime:test").systemProperties["logback.configurationFile"]
            ?.replace('\\', '/').assert()
            .describedAs(":runtime:test captured logback.configurationFile")
            .isEqualTo("../../config/logback.xml")
        tasksByPath.getValue(":compiler:test").jvmArgs.assert()
            .describedAs(":compiler:test captured jvmArgs")
            .contains("--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED")

        // Unit and audit tests skip Reactor Netty's shutdown quiet period; the integration tests keep its default.
        CONTROL_TASKS.filter { path -> UNIT_AND_AUDIT_TASKS.any { path.endsWith(it) } }.forEach { path ->
            tasksByPath.getValue(path).systemProperties[QUIET_PERIOD].assert()
                .describedAs("$path captured $QUIET_PERIOD")
                .isEqualTo("0")
        }
        CONTROL_TASKS.filter { it.endsWith(":integrationTest") }.forEach { path ->
            tasksByPath.getValue(path).systemProperties[QUIET_PERIOD].assert()
                .describedAs("$path captured $QUIET_PERIOD")
                .isNull()
        }

        // Positive control: verify the real rootDir and gradleUserHomeDir canaries (systemProperties and jvmArg)
        // redacted by build.gradle.kts are caught by PortableTestInputsRules.
        PortableTestInputsRules.findViolations(listOf(parsed.canary)).assert()
            .describedAs("Positive-control canary entries from test/architecture/build.gradle.kts")
            .containsExactlyInAnyOrder(
                "<canary>: systemProperty 'canary.gradleUserHome' contains <gradleUserHome> (<gradleUserHome>)",
                "<canary>: systemProperty 'canary.rootDir' contains <rootDir> (<rootDir>)",
                "<canary>: jvmArg '-Dcanary.logback=<rootDir>/config/logback.xml' " +
                    "contains <rootDir> (-Dcanary.logback=<rootDir>/config/logback.xml)",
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
                "wow-test.unc" to "\\\\server\\share\\wow",
                "wow-test.file-uri" to "file:/opt/x",
                "wow-test.file-uri-triple" to "file:///opt/y",
                "wow-test.classpath" to "build/libs/a.jar:/opt/libs/b.jar",
                "wow-test.windows-classpath" to "build\\libs\\a.jar;C:\\libs\\b.jar",
                "wow-test.tmp-placeholder" to "<tmpDir>/dump",
                "wow-test.relative-file-uri" to "file:build/relative.txt",
            ),
            jvmArgs = listOf(
                "-Dlogback.configurationFile=../../config/logback.xml",
                "-Dlogback.configurationFile=/home/runner/work/Wow/Wow/config/logback.xml",
                "-Da.b=file:/opt/x",
                "-javaagent:/opt/x.jar",
                "-XX:HeapDumpPath=/var/tmp/d",
                "-Xlog:gc*:file=/tmp/gc.log",
                "--module-path=/opt/m",
                "-Xlog:gc*:file=build/gc.log",
                "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
            ),
        )
        PortableTestInputsRules.findViolations(listOf(snapshot), prefixes).assert().containsExactlyInAnyOrder(
            ":runtime:test: systemProperty 'wow-test.classpath' is an absolute path (/opt/libs/b.jar)",
            ":runtime:test: systemProperty 'wow-test.external' is an absolute path (/opt/custom/path)",
            ":runtime:test: systemProperty 'wow-test.file-uri' is an absolute path (file:/opt/x)",
            ":runtime:test: systemProperty 'wow-test.file-uri-triple' is an absolute path (file:///opt/y)",
            ":runtime:test: systemProperty 'wow-test.gradle.userHome' contains <gradleUserHome> (<gradleUserHome>)",
            ":runtime:test: systemProperty 'wow-test.repository.root' contains <rootDir> (<rootDir>)",
            ":runtime:test: systemProperty 'wow-test.tmp-placeholder' contains <tmpDir> (<tmpDir>/dump)",
            ":runtime:test: systemProperty 'wow-test.unc' is an absolute path (\\\\server\\share\\wow)",
            ":runtime:test: systemProperty 'wow-test.windows' is an absolute path (C:\\Users\\runner\\Wow)",
            ":runtime:test: systemProperty 'wow-test.windows-classpath' is an absolute path (C:\\libs\\b.jar)",
            ":runtime:test: jvmArg '-Dlogback.configurationFile=<rootDir>/config/logback.xml' " +
                "contains <rootDir> (-Dlogback.configurationFile=<rootDir>/config/logback.xml)",
            ":runtime:test: jvmArg '-Da.b=file:/opt/x' is an absolute path (file:/opt/x)",
            ":runtime:test: jvmArg '-javaagent:/opt/x.jar' is an absolute path (/opt/x.jar)",
            ":runtime:test: jvmArg '-XX:HeapDumpPath=/var/tmp/d' is an absolute path (/var/tmp/d)",
            ":runtime:test: jvmArg '-Xlog:gc*:file=/tmp/gc.log' is an absolute path (/tmp/gc.log)",
            ":runtime:test: jvmArg '--module-path=/opt/m' is an absolute path (/opt/m)",
        )
    }

    @Test
    fun `portable test input rules should ignore filesystem root prefixes and non-path substrings`() {
        val prefixes = listOf(
            PortableTestInputsRules.MachinePrefix("<userHome>", "/"),
            PortableTestInputsRules.MachinePrefix("<userHome>", "/root"),
            PortableTestInputsRules.MachinePrefix("<rootDir>", "/config"),
            PortableTestInputsRules.MachinePrefix("<rootDir>", "/test"),
        )
        val snapshot = PortableTestInputsRules.TaskSnapshot(
            taskPath = ":example:test",
            systemProperties = mapOf(
                "wow-test.repository.root" to "../..",
                "wow-test.reports" to "build/simulation",
                "wow-test.scale-check" to "../../test/benchmarks/harness/measure/dataset-access.sql",
                "wow-test.mongo.url" to "mongodb://localhost:27017/root",
                "wow-test.web.url" to "https://example.com/?next=/foo",
                "wow-test.flag" to "false",
            ),
            jvmArgs = listOf(
                "-Dlogback.configurationFile=../../config/logback.xml",
                "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
            ),
        )
        PortableTestInputsRules.findViolations(listOf(snapshot), prefixes).assert().isEmpty()

        val fileUriLeak = PortableTestInputsRules.TaskSnapshot(
            taskPath = ":example:test",
            jvmArgs = listOf("-Dlogback.configurationFile=file:///config/logback.xml"),
        )
        PortableTestInputsRules.findViolations(listOf(fileUriLeak), prefixes).assert().containsExactly(
            ":example:test: jvmArg '-Dlogback.configurationFile=file://<rootDir>/logback.xml' " +
                "contains <rootDir> (-Dlogback.configurationFile=file://<rootDir>/logback.xml)",
        )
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
        const val QUIET_PERIOD = "reactor.netty.ioShutdownQuietPeriod"
        val UNIT_AND_AUDIT_TASKS =
            listOf(":test", ":testOnSpringdocJackson", ":auditTest", ":auditTestOnSpringdocJackson")
        val CONTROL_TASKS = listOf(
            ":architecture:test",
            ":architecture:signatureTest",
            ":benchmark-server:test",
            ":clickhouse:test",
            ":compiler:test",
            ":console-relay:integrationTest",
            ":cosec:test",
            ":elasticsearch:integrationTest",
            ":eshop-basket-server:test",
            ":gradle-plugin:test",
            ":http:auditTest",
            ":http:auditTestOnSpringdocJackson",
            ":manifest-tools:test",
            ":query:auditTest",
            ":query:auditTestOnSpringdocJackson",
            ":query-tck:auditTest",
            ":query-tck:test",
            ":runtime:test",
            ":runtime:testOnSpringdocJackson",
            ":simulation:test",
            ":spi:test",
            ":spi:testOnSpringdocJackson",
            ":spring-boot:auditTest",
        )
    }
}
