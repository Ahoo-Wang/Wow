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
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end Gradle TestKit verification of [AlignJackson]:
 * - a multi-module build whose `:dependencies` `java-platform` imports `spring-boot-dependencies` beside `swagger-core`
 *   (asking for Jackson 3.2) aligns every JVM class path to Spring Boot's Jackson 3.1 automatically, passes
 *   `checkWowJackson`, supports Gradle's configuration cache across repeated runs, and leaks no `jackson-bom` or
 *   `enforcedPlatform` into published Maven POMs or Gradle Module Metadata;
 * - opting out via `wow { alignJackson = false }` or declaring `tools.jackson:jackson-bom` explicitly overrides it.
 */
class JacksonAlignFunctionalTest {
    @TempDir
    lateinit var projectDir: File

    private val repository by lazy { File(projectDir, "local-repo") }

    private val toolsClasspath: List<String> =
        requireNotNull(System.getProperty("wow-test.fixture.toolsClasspath")) {
            "System property wow-test.fixture.toolsClasspath is not set."
        }.split(File.pathSeparator)

    private fun write(path: String, content: String) {
        File(projectDir, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent() + "\n")
    }

    private fun pom(group: String, artifact: String, version: String, dependencies: String = "") {
        val path = "${group.replace('.', '/')}/$artifact/$version/$artifact-$version"
        File(repository, "$path.pom").apply { parentFile.mkdirs() }.writeText(
            "<project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId><artifactId>$artifact</artifactId>" +
                "<version>$version</version><dependencies>$dependencies</dependencies></project>",
        )
        ZipOutputStream(File(repository, "$path.jar").outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            zip.write("Manifest-Version: 1.0\n".toByteArray())
            zip.closeEntry()
        }
    }

    private fun bom(group: String, artifact: String, version: String, managed: String) {
        val path = "${group.replace('.', '/')}/$artifact/$version/$artifact-$version"
        File(repository, "$path.pom").apply { parentFile.mkdirs() }.writeText(
            "<project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId><artifactId>$artifact</artifactId>" +
                "<version>$version</version><packaging>pom</packaging>" +
                "<dependencyManagement><dependencies>$managed</dependencies></dependencyManagement></project>",
        )
    }

    private fun dep(group: String, artifact: String, version: String? = null, type: String? = null, scope: String? = null) =
        buildString {
            append("<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId>")
            if (version != null) append("<version>$version</version>")
            if (type != null) append("<type>$type</type>")
            if (scope != null) append("<scope>$scope</scope>")
            append("</dependency>")
        }

    private val bootVersion: String by lazy { WowPlugin.springBootBom.substringAfterLast(':') }

    private fun seedLocalRepository(): File {
        val version = WowPlugin.version
        bom("me.ahoo.wow", "wow-bom", version, dep("me.ahoo.wow", "wow-kernel", version))
        pom("me.ahoo.wow", "wow-kernel", version)
        pom("me.ahoo.wow", "wow-compiler", version)

        listOf("3.1.8", "3.2.3").forEach { jackson ->
            bom(
                "tools.jackson",
                "jackson-bom",
                jackson,
                dep("tools.jackson.core", "jackson-core", jackson) +
                    dep("tools.jackson.core", "jackson-databind", jackson) +
                    dep("tools.jackson.module", "jackson-module-kotlin", jackson) +
                    dep("tools.jackson.dataformat", "jackson-dataformat-yaml", jackson),
            )
            pom("tools.jackson.core", "jackson-core", jackson)
            pom("tools.jackson.core", "jackson-databind", jackson, dep("tools.jackson.core", "jackson-core", jackson))
            pom(
                "tools.jackson.module",
                "jackson-module-kotlin",
                jackson,
                dep("tools.jackson.core", "jackson-databind", jackson)
            )
            pom(
                "tools.jackson.dataformat",
                "jackson-dataformat-yaml",
                jackson,
                dep("tools.jackson.core", "jackson-databind", jackson)
            )
        }

        bom(
            "org.springframework.boot",
            "spring-boot-dependencies",
            bootVersion,
            dep("tools.jackson", "jackson-bom", "3.1.8", type = "pom", scope = "import"),
        )
        pom(
            "io.swagger.core.v3",
            "swagger-core",
            "3.0.0",
            dep("tools.jackson.core", "jackson-databind", "3.2.3") +
                dep("tools.jackson.dataformat", "jackson-dataformat-yaml", "3.2.3"),
        )

        return File(projectDir, "libs/wow-spi-test.jar").apply {
            parentFile.mkdirs()
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(CheckJackson.RESOURCE))
                zip.write(
                    (
                        "minors=3.1,3.2\n" +
                            "modules=tools.jackson.core:jackson-core,tools.jackson.core:jackson-databind," +
                            "tools.jackson.module:jackson-module-kotlin\n"
                        ).toByteArray(),
                )
                zip.closeEntry()
            }
        }
    }

    private fun runner(vararg tasks: String): GradleRunner = GradleRunner.create()
        .withProjectDir(projectDir)
        .withPluginClasspath()
        .withArguments(*tasks, "--offline", "--stacktrace")
        .forwardOutput()

    private val printJacksonTaskSnippet = """
        tasks.register("printJackson") {
            val versions = configurations.runtimeClasspath.flatMap { config ->
                config.incoming.resolutionResult.rootComponent.map { root ->
                    val seen = linkedSetOf<org.gradle.api.artifacts.result.ResolvedComponentResult>()
                    val queue = ArrayDeque(listOf(root))
                    while (queue.isNotEmpty()) {
                        val current = queue.removeFirst()
                        if (seen.add(current)) {
                            current.dependencies
                                .filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                                .forEach { queue += it.selected }
                        }
                    }
                    seen.mapNotNull { it.moduleVersion }
                        .filter { it.group.startsWith("tools.jackson") && it.name != "jackson-bom" }
                        .sortedBy { it.name }
                        .joinToString(",") { "${'$'}{it.name}=${'$'}{it.version}" }
                }
            }
            inputs.property("versions", versions)
            doLast { println("JACKSON_RESOLVED=" + versions.get()) }
        }
    """.trimIndent()

    private fun writeServiceBuild(extra: String = "") {
        val repoUri = repository.toURI().toString()
        val toolsFiles = toolsClasspath.joinToString(", ") { "\"${it.replace("\\", "/")}\"" }
        write(
            "service/build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("me.ahoo.wow.service")
                `maven-publish`
            }

            group = "sample"
            version = "1.0.0"

            repositories {
                maven { url = uri("$repoUri") }
                ${FixtureRepositories.central}
            }

            dependencies {
                implementation(platform(project(":dependencies")))
                implementation("tools.jackson.module:jackson-module-kotlin")
                implementation("io.swagger.core.v3:swagger-core:3.0.0")
                implementation(files("../libs/wow-spi-test.jar"))
                "wowTools"(files($toolsFiles))
            }

            publishing {
                publications { create<MavenPublication>("maven") { from(components["java"]) } }
            }

            $printJacksonTaskSnippet
            $extra
            """,
        )
    }

    private fun writePlatformProject() {
        write("settings.gradle.kts", """rootProject.name = "shop"; include(":dependencies", ":service")""")
        write("gradle.properties", "org.gradle.jvmargs=-Xmx1g")
        write(
            "dependencies/build.gradle.kts",
            """
            plugins { `java-platform` }
            repositories { maven { url = uri("${repository.toURI()}") } }
            javaPlatform { allowDependencies() }
            dependencies { api(platform("${WowPlugin.springBootBom}")) }
            """,
        )
    }

    @Test
    fun `platform project alignment, configuration cache, clean publication metadata, and opt-out should all work`() {
        seedLocalRepository()
        writePlatformProject()
        writeServiceBuild()

        val publishTasks = arrayOf(
            ":service:printJackson",
            ":service:${WowPlugin.JACKSON_CHECK_TASK}",
            ":service:generatePomFileForMavenPublication",
            ":service:generateMetadataFileForMavenPublication",
            "--configuration-cache",
        )
        val firstRun = runner(*publishTasks).build()
        firstRun.task(":service:${WowPlugin.JACKSON_CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        firstRun.output.assert().contains(ALIGNED_BOOT)

        // Published POM and Gradle Module Metadata carry no jackson-bom or enforced platform (D287).
        File(projectDir, "service/build/publications/maven/pom-default.xml").readText()
            .assert().doesNotContain("jackson-bom")
        File(projectDir, "service/build/publications/maven/module.json").readText()
            .assert().doesNotContain("jackson-bom", "enforced-platform")

        // Second run with the same task list reuses the configuration cache cleanly.
        val cachedRun = runner(*publishTasks).build()
        cachedRun.output.assert().contains("Reusing configuration cache.", ALIGNED_BOOT)

        // Explicit jackson-bom overrides Boot's version even with alignJackson enabled.
        writeServiceBuild(extra = """dependencies { implementation(platform("tools.jackson:jackson-bom:3.2.3")) }""")
        val explicitBomRun = runner(":service:printJackson", ":service:${WowPlugin.JACKSON_CHECK_TASK}").build()
        explicitBomRun.task(":service:${WowPlugin.JACKSON_CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        explicitBomRun.output.assert().contains(ALIGNED_EXPLICIT)

        // Opting out via wow { alignJackson = false } leaves Jackson unaligned.
        writeServiceBuild(extra = "wow { alignJackson = false }")
        runner(":service:printJackson").build().output.assert().contains(UNALIGNED)
    }

    private companion object {
        const val ALIGNED_BOOT =
            "JACKSON_RESOLVED=jackson-core=3.1.8,jackson-databind=3.1.8,jackson-dataformat-yaml=3.1.8,jackson-module-kotlin=3.1.8"
        const val ALIGNED_EXPLICIT =
            "JACKSON_RESOLVED=jackson-core=3.2.3,jackson-databind=3.2.3,jackson-dataformat-yaml=3.2.3,jackson-module-kotlin=3.2.3"
        const val UNALIGNED =
            "JACKSON_RESOLVED=jackson-core=3.2.3,jackson-databind=3.2.3,jackson-dataformat-yaml=3.2.3,jackson-module-kotlin=3.1.8"
    }
}
