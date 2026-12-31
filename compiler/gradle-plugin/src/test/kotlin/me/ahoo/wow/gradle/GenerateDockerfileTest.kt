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

package me.ahoo.wow.gradle

import me.ahoo.test.asserts.assert
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.plugins.ApplicationPlugin
import org.gradle.api.plugins.JavaApplication
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * [GenerateDockerfile]'s action and validation in process, and its wiring into `assemble` ([DockerRole]).
 */
class GenerateDockerfileTest {
    @TempDir
    lateinit var directory: File

    private fun project(withApplication: Boolean = false): Project {
        val project = wowProject(File(directory, "shop-server"), kotlin = true, id = WowPlugin.SERVICE_ID)
        if (withApplication) {
            project.pluginManager.apply(ApplicationPlugin::class.java)
        }
        return project
    }

    private fun task(
        project: Project = project(),
        serviceName: String = "shop-service",
    ): GenerateDockerfile {
        val generated = File(directory, "generated-values.yaml").apply {
            writeText("service:\n  name: \"$serviceName\"\n")
        }
        return (project.tasks.getByName(WowPlugin.DOCKERFILE_TASK) as GenerateDockerfile).also {
            it.generatedValues.set(generated)
        }
    }

    @Test
    fun `default generation should write a multi-stage non-root Dockerfile byte for byte without EXPOSE`() {
        val project = project()
        val task = task(project)

        task.generate()

        val output = task.outputFile.get().asFile
        output.canonicalFile.assert().isEqualTo(
            File(directory, "shop-server/build/wow/docker/Dockerfile").canonicalFile,
        )
        output.readText().assert().isEqualTo(EXPECTED_DEFAULT_DOCKERFILE)
    }

    @Test
    fun `defaultAppJarPatterns should derive deduplicated prefixes from service and application names`() {
        GenerateDockerfile.defaultAppJarPatterns("shop-service", "shop").assert()
            .containsExactly("*-SNAPSHOT*.jar", "shop-*.jar", "\${APP_NAME}-*.jar")
        GenerateDockerfile.defaultAppJarPatterns("catalog-service", "server").assert()
            .containsExactly("*-SNAPSHOT*.jar", "catalog-*.jar", "\${APP_NAME}-*.jar")
        GenerateDockerfile.defaultAppJarPatterns("ordering-service", "custom-shop-server").assert()
            .containsExactly("*-SNAPSHOT*.jar", "ordering-*.jar", "custom-shop-*.jar", "\${APP_NAME}-*.jar")
        GenerateDockerfile.defaultAppJarPatterns("-service", "app").assert()
            .containsExactly("*-SNAPSHOT*.jar", "\${APP_NAME}-*.jar")
    }

    @Test
    fun `custom appJarPatterns should replace derived defaults and deduplicate entries`() {
        val project = project()
        project.extensions.getByType(WowServiceExtension::class.java).docker {
            it.appJarPatterns.set(listOf("*-SNAPSHOT*.jar", "acme-*.jar", "acme-*.jar", "\${APP_NAME}-*.jar"))
        }
        val task = task(project)

        task.generate()

        task.outputFile.get().asFile.readText().assert()
            .contains("*-SNAPSHOT*.jar|acme-*.jar|\${APP_NAME}-*.jar) ;; \\")
            .doesNotContain("shop-*.jar")
    }

    @Test
    fun `applicationName should follow the application plugin's distribution name when applied`() {
        val project = project(withApplication = true)
        project.extensions.getByType(JavaApplication::class.java).applicationName = "custom-shop-launcher"
        val task = task(project)

        task.generate()

        task.outputFile.get().asFile.readText().assert().contains(
            "ARG APP_NAME=custom-shop-launcher",
            "ENTRYPOINT [\"bin/custom-shop-launcher\"]",
        )
    }

    @Test
    fun `docker extension overrides should customize image, application name, javaOpts, and outputFile`() {
        val project = project()
        val extension = project.extensions.getByType(WowServiceExtension::class.java)
        val task = task(project)

        extension.docker {
            it.baseImage.set("example.com/jdk:25@sha256:abcdef")
            it.applicationName.set("shop-custom")
            it.javaOpts.set("-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError")
            it.outputFile.set(File(directory, "custom/Dockerfile"))
        }
        task.generate()

        val customOutput = File(directory, "custom/Dockerfile")
        customOutput.readText().assert().contains(
            "ARG BASE_IMAGE=example.com/jdk:25@sha256:abcdef",
            "ARG APP_NAME=shop-custom",
            "ENV JAVA_OPTS=\"-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError\"",
            "ENTRYPOINT [\"bin/shop-custom\"]",
        ).doesNotContain("EXPOSE")
    }

    @Test
    fun `blank javaOpts should omit ENV JAVA_OPTS`() {
        val project = project()
        project.extensions.getByType(WowServiceExtension::class.java).docker {
            it.javaOpts.set("   ")
        }
        val task = task(project)

        task.generate()

        task.outputFile.get().asFile.readText().assert()
            .doesNotContain("ENV JAVA_OPTS")
            .doesNotContain("EXPOSE")
            .endsWith(
                listOf(
                    "WORKDIR \${WORK_HOME}",
                    "",
                    "USER 10001",
                    "STOPSIGNAL SIGTERM",
                    "",
                    "ENTRYPOINT [\"bin/shop\"]",
                ).joinToString("\n", postfix = "\n"),
            )
    }

    @Test
    fun `assemble should depend on generateWowDockerfile`() {
        val project = project()
        val assemble = project.tasks.getByName("assemble")
        assemble.taskDependencies.getDependencies(assemble).map { it.name }.assert()
            .contains(WowPlugin.DOCKERFILE_TASK)
    }

    @Test
    fun `invalid inputs should fail with clear messages`() {
        val project = project()
        val extension = project.extensions.getByType(WowServiceExtension::class.java)
        val task = task(project)

        extension.docker { it.applicationName.set("bad name") }
        assertThrows<GradleException> { task.generate() }.message.assert().contains("applicationName")
        extension.docker { it.applicationName.set("shop-server") }

        extension.docker { it.baseImage.set("bad image") }
        assertThrows<GradleException> { task.generate() }.message.assert().contains("baseImage")
        extension.docker { it.baseImage.set(GenerateDockerfile.DEFAULT_BASE_IMAGE) }

        extension.docker { it.javaOpts.set("bad\"opts") }
        assertThrows<GradleException> { task.generate() }.message.assert().contains("javaOpts")
    }

    @Test
    fun `javaOpts should refuse backslashes and dollar signs`() {
        val project = project()
        val extension = project.extensions.getByType(WowServiceExtension::class.java)
        val task = task(project)

        listOf(
            "-Xmx512m\\",
            "-Dpath=C:\\app",
            "-Dhome=\$WORK_HOME",
            "-Dhome=\${WORK_HOME}",
        ).forEach { invalid ->
            extension.docker { it.javaOpts.set(invalid) }
            assertThrows<GradleException> { task.generate() }.message.assert().contains("javaOpts")
        }
    }

    @Test
    fun `baseImage should refuse dockerfile-significant characters and control characters`() {
        val project = project()
        val extension = project.extensions.getByType(WowServiceExtension::class.java)
        val task = task(project)

        listOf(
            "eclipse-temurin:25-jre-noble\\",
            "eclipse-temurin:\$TAG",
            "eclipse-temurin:\${TAG}",
            "\"eclipse-temurin:25\"",
            "'eclipse-temurin:25'",
            "eclipse-temurin:25\u0000",
        ).forEach { invalid ->
            extension.docker { it.baseImage.set(invalid) }
            assertThrows<GradleException> { task.generate() }.message.assert().contains("baseImage")
        }
    }

    @Test
    fun `javaOpts should refuse control characters and say which characters it refuses`() {
        val project = project()
        val extension = project.extensions.getByType(WowServiceExtension::class.java)
        val task = task(project)

        listOf(
            "-Xmx512m\n",
            "-Xmx512m\r-Xms256m",
            "-Xmx512m\u0000",
            "-Xmx512m\u001b[0m",
            "-Xmx512m\u007f",
            "-Xmx512m\u0085",
        ).forEach { invalid ->
            extension.docker { it.javaOpts.set(invalid) }
            assertThrows<GradleException> { task.generate() }.message.assert().isEqualTo(
                "wow { docker { javaOpts } } must not contain newlines, double quotes, backslashes, dollar signs or " +
                    "control characters other than tabs.",
            )
        }
        task.outputFile.get().asFile.exists().assert().isFalse()
    }

    @Test
    fun `javaOpts should keep flags, spaces and tabs as written`() {
        val project = project()
        val extension = project.extensions.getByType(WowServiceExtension::class.java)
        val task = task(project)

        listOf(
            "-Xms256m -Xmx512m",
            "-Xms256m\t-Xmx512m",
            "-Dfile=/opt/app/a_b.txt -Dlist=a,b;c -Dquoted='x' -Dratio=50%",
        ).forEach { valid ->
            extension.docker { it.javaOpts.set(" $valid\t") }
            task.generate()
            task.outputFile.get().asFile.readLines().assert().contains("ENV JAVA_OPTS=\"$valid\"")
        }
    }

    @Test
    fun `baseImage should refuse blanks and whitespace and say which characters it refuses`() {
        val project = project()
        val extension = project.extensions.getByType(WowServiceExtension::class.java)
        val task = task(project)

        listOf(
            "",
            "   ",
            "eclipse-temurin:25\n",
            "eclipse-temurin:25\tAS",
            "eclipse-temurin:25\u00a0",
            "eclipse-temurin:25\u0085",
        ).forEach { invalid ->
            extension.docker { it.baseImage.set(invalid) }
            assertThrows<GradleException> { task.generate() }.message.assert().isEqualTo(
                "wow { docker { baseImage } } must be a non-blank image reference without whitespace, control " +
                    "characters, backslashes, dollar signs or quotes, was \"$invalid\".",
            )
        }
        task.outputFile.get().asFile.exists().assert().isFalse()
    }

    @Test
    fun `baseImage should accept references with a registry, a port, a tag and a digest`() {
        val project = project()
        val extension = project.extensions.getByType(WowServiceExtension::class.java)
        val task = task(project)

        listOf(
            "eclipse-temurin",
            "eclipse-temurin:25-jre-noble",
            "registry.example.com:5000/org/app:1.0",
            "example.com/jdk:25@sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "[::1]:5000/jdk:25",
        ).forEach { valid ->
            extension.docker { it.baseImage.set(valid) }
            task.generate()
            task.outputFile.get().asFile.readLines().assert().contains("ARG BASE_IMAGE=$valid")
        }
    }

    @Test
    fun `invalid appJarPatterns should fail with clear messages`() {
        val project = project()
        val extension = project.extensions.getByType(WowServiceExtension::class.java)
        val task = task(project)

        listOf("", "bad name.jar", "foo;rm.jar", "a|b.jar", "\$(id).jar", "dir/app.jar").forEach { invalid ->
            extension.docker { it.appJarPatterns.set(listOf(invalid)) }
            assertThrows<GradleException> { task.generate() }.message.assert()
                .contains("appJarPatterns")
                .contains(invalid)
        }
    }

    private companion object {
        val EXPECTED_DEFAULT_DOCKERFILE: String = listOf(
            "# Generated by the Wow Gradle plugin (generateWowDockerfile) for shop-service.",
            "# Build from the service module directory after `./gradlew installDist`:",
            "#   docker build -f build/wow/docker/Dockerfile -t shop-service:local .",
            "# JDK 25, as Wow recommends to run on; pin by digest in production (e.g. " +
                "eclipse-temurin:25-jre-noble@sha256:...) via `--build-arg BASE_IMAGE=...` or " +
                "`wow { docker { baseImage = \"...\" } }`.",
            "ARG BASE_IMAGE=eclipse-temurin:25-jre-noble",
            "ARG APP_NAME=shop",
            "ARG WORK_HOME=/opt/\${APP_NAME}",
            "",
            "FROM \${BASE_IMAGE} AS base",
            "",
            "FROM base AS build",
            "ARG APP_NAME",
            "",
            "# Split immutable third-party JARs (normalized mode and mtime for reproducible layer digests " +
                "across runners)",
            "# from project and SNAPSHOT JARs so application commits do not re-push or re-pull unchanged " +
                "dependencies.",
            "COPY build/install/\${APP_NAME} /stage/app",
            "RUN mkdir -p /stage/deps/lib && \\",
            "    for f in /stage/app/lib/*.jar; do \\",
            "      [ -f \"\$f\" ] || continue; \\",
            "      case \"\$(basename \"\$f\")\" in \\",
            "        *-SNAPSHOT*.jar|shop-*.jar|\${APP_NAME}-*.jar) ;; \\",
            "        *) mv \"\$f\" /stage/deps/lib/ ;; \\",
            "      esac; \\",
            "    done && \\",
            "    find /stage/deps/lib -type f -exec chmod 0644 {} + && \\",
            "    chmod -R a+rX /stage/deps /stage/app && \\",
            "    find /stage/deps -exec touch -d '@0' {} +",
            "",
            "FROM base AS run",
            "ARG WORK_HOME",
            "",
            "# A numeric user, so the pod's runAsNonRoot can verify it.",
            "RUN groupadd -r -g 10001 appgroup && useradd -r -u 10001 -g appgroup appuser",
            "",
            "COPY --from=build --chown=0:0 /stage/deps \${WORK_HOME}",
            "COPY --from=build --chown=0:0 /stage/app \${WORK_HOME}",
            "",
            "WORKDIR \${WORK_HOME}",
            "",
            "# An OutOfMemoryError ends the process, so its orchestrator starts it again and the other nodes " +
                "take its partitions",
            "# over; a JAVA_OPTS of your own replaces this (the wow-service chart's javaOpts keeps it).",
            "ENV JAVA_OPTS=\"-XX:+ExitOnOutOfMemoryError\"",
            "",
            "USER 10001",
            "STOPSIGNAL SIGTERM",
            "",
            "ENTRYPOINT [\"bin/shop\"]",
        ).joinToString("\n", postfix = "\n")
    }
}
