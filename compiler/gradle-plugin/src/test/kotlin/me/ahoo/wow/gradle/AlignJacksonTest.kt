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
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ModuleDependency
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.Usage
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.api.plugins.JavaPlatformExtension
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class StubSpringDependencyManagementPlugin : Plugin<Project> {
    override fun apply(target: Project) = Unit
}

/**
 * [AlignJackson] in-process: keeps Jackson 3 aligned to the module's Spring Boot BOM on every JVM source set's compile
 * and runtime class paths, leaves consumable/published variants untouched, and steps aside on opt-out or explicit
 * Jackson declarations.
 */
class AlignJacksonTest {
    @TempDir
    lateinit var directory: File

    private val repository by lazy { File(directory, "maven") }

    private fun pom(group: String, artifact: String, version: String, dependencies: String = "") {
        val path = "${group.replace('.', '/')}/$artifact/$version/$artifact-$version"
        File(repository, "$path.pom").apply { parentFile.mkdirs() }.writeText(
            "<project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId><artifactId>$artifact</artifactId>" +
                "<version>$version</version><dependencies>$dependencies</dependencies></project>",
        )
        File(repository, "$path.jar").writeText("")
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

    private fun seedRepository() {
        val version = WowPlugin.version
        bom(
            "me.ahoo.wow",
            "wow-bom",
            version,
            dep("me.ahoo.wow", "wow-kernel", version) + dep("me.ahoo.wow", "wow-spring-boot", version)
        )
        pom("me.ahoo.wow", "wow-kernel", version)
        pom("me.ahoo.wow", "wow-spring-boot", version)

        listOf("3.0.3", "3.1.8", "3.1.9", "3.2.3").forEach { jackson ->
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

        // Spring Boot 4.2.0 (Wow's built-in bootVersion) manages Jackson 3.1.8; a newer Boot manages 3.1.9.
        bom(
            "org.springframework.boot",
            "spring-boot-dependencies",
            bootVersion,
            dep("tools.jackson", "jackson-bom", "3.1.8", type = "pom", scope = "import"),
        )
        bom(
            "org.springframework.boot",
            "spring-boot-dependencies",
            "99.0.0",
            dep("tools.jackson", "jackson-bom", "3.1.9", type = "pom", scope = "import"),
        )
        // A Boot 3.x BOM that does not manage Jackson 3 at all.
        bom("org.springframework.boot", "spring-boot-dependencies", "3.5.0", "")
        // An unrelated external BOM and non-BOM tools.jackson library.
        bom("com.example", "other-bom", "1.0.0", dep("com.example", "other-lib", "1.0.0"))
        pom("com.example", "other-lib", "1.0.0")
        pom("tools.jackson", "jackson-extra", "1.0.0")

        // swagger-core 3.0.0 pulls jackson-databind and jackson-dataformat-yaml at 3.2.3.
        pom(
            "io.swagger.core.v3",
            "swagger-core",
            "3.0.0",
            dep("tools.jackson.core", "jackson-databind", "3.2.3") +
                dep("tools.jackson.dataformat", "jackson-dataformat-yaml", "3.2.3"),
        )
    }

    private fun buildProject(
        pluginId: String = WowPlugin.SERVICE_ID,
        configure: Project.(WowExtension) -> Unit,
    ): Project {
        seedRepository()
        val project = ProjectBuilder.builder().withProjectDir(
            File(directory, "shop-${System.nanoTime()}")
        ).withName("shop").build()
        project.extensions.extraProperties.set("kotlin.stdlib.default.dependency", "false")
        project.pluginManager.apply(pluginId)
        project.pluginManager.apply("org.jetbrains.kotlin.jvm")
        project.repositories.maven { it.url = repository.toURI() }
        val extension = project.extensions.getByType(WowExtension::class.java)
        project.configure(extension)
        (project as ProjectInternal).evaluate()
        return project
    }

    private fun jacksonVersions(project: Project, configuration: String): Map<String, String> =
        project.configurations.getByName(configuration).incoming.resolutionResult.allComponents
            .mapNotNull { it.moduleVersion }
            .filter { it.group.startsWith(JacksonVersions.GROUP) && it.name != "jackson-bom" }
            .associate { it.name to it.version }

    @Test
    fun `a service with Spring Boot BOM and swagger-core should align all Jackson modules to Boot's version`() {
        val project = buildProject {
            dependencies.add("implementation", dependencies.platform(WowPlugin.springBootBom))
            dependencies.add("implementation", "tools.jackson.module:jackson-module-kotlin")
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        val expected = mapOf(
            "jackson-core" to "3.1.8",
            "jackson-databind" to "3.1.8",
            "jackson-module-kotlin" to "3.1.8",
            "jackson-dataformat-yaml" to "3.1.8",
        )
        jacksonVersions(project, "compileClasspath").assert().isEqualTo(expected)
        jacksonVersions(project, "runtimeClasspath").assert().isEqualTo(expected)
        jacksonVersions(project, "testCompileClasspath").assert().isEqualTo(expected)
        jacksonVersions(project, "testRuntimeClasspath").assert().isEqualTo(expected)
    }

    @Test
    fun `a service with wow-spring-boot alone should align Jackson to Wow's Spring Boot BOM version`() {
        val project = buildProject {
            dependencies.add("implementation", "me.ahoo.wow:wow-spring-boot")
            dependencies.add("implementation", "tools.jackson.module:jackson-module-kotlin:3.1.8")
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath").assert().isEqualTo(
            mapOf(
                "jackson-core" to "3.1.8",
                "jackson-databind" to "3.1.8",
                "jackson-module-kotlin" to "3.1.8",
                "jackson-dataformat-yaml" to "3.1.8",
            ),
        )
    }

    @Test
    fun `a newer Spring Boot BOM declared by the project should win over Wow's default Boot version`() {
        val project = buildProject {
            dependencies.add(
                "implementation",
                dependencies.platform("org.springframework.boot:spring-boot-dependencies:99.0.0")
            )
            dependencies.add("implementation", "me.ahoo.wow:wow-spring-boot")
            dependencies.add("implementation", "tools.jackson.module:jackson-module-kotlin")
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath").assert().isEqualTo(
            mapOf(
                "jackson-core" to "3.1.9",
                "jackson-databind" to "3.1.9",
                "jackson-module-kotlin" to "3.1.9",
                "jackson-dataformat-yaml" to "3.1.9",
            ),
        )
    }

    @Test
    fun `setting alignJackson to false should leave Jackson resolution untouched`() {
        val project = buildProject { extension ->
            extension.alignJackson.set(false)
            dependencies.add("implementation", dependencies.platform(WowPlugin.springBootBom))
            dependencies.add("implementation", "tools.jackson.module:jackson-module-kotlin")
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath").assert().isEqualTo(
            mapOf(
                "jackson-core" to "3.2.3",
                "jackson-databind" to "3.2.3",
                "jackson-module-kotlin" to "3.1.8",
                "jackson-dataformat-yaml" to "3.2.3",
            ),
        )
    }

    @Test
    fun `an explicit jackson-bom declaration should step aside and win over Spring Boot's Jackson`() {
        val project = buildProject {
            dependencies.add("implementation", dependencies.platform(WowPlugin.springBootBom))
            dependencies.add("implementation", dependencies.platform("tools.jackson:jackson-bom:3.2.3"))
            dependencies.add("implementation", "tools.jackson.module:jackson-module-kotlin")
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath").assert().isEqualTo(
            mapOf(
                "jackson-core" to "3.2.3",
                "jackson-databind" to "3.2.3",
                "jackson-module-kotlin" to "3.2.3",
                "jackson-dataformat-yaml" to "3.2.3",
            ),
        )
    }

    @Test
    fun `an explicit versioned jackson-databind declaration should step aside`() {
        val project = buildProject {
            dependencies.add("implementation", dependencies.platform(WowPlugin.springBootBom))
            dependencies.add("implementation", "tools.jackson.core:jackson-databind:3.2.3")
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath")["jackson-databind"].assert().isEqualTo("3.2.3")
    }

    @Test
    fun `a module with no Spring Boot BOM should leave Jackson resolution untouched`() {
        val project = buildProject(pluginId = WowPlugin.ID) {
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath")["jackson-databind"].assert().isEqualTo("3.2.3")
        project.configurations.getByName(
            WowPlugin.JACKSON_PLATFORM_CONFIGURATION
        ).dependencies.isEmpty().assert().isTrue()
    }

    @Test
    fun `consumable variants and non-source-set configurations must never extend wowJacksonPlatform`() {
        val project = buildProject {
            pluginManager.apply("java-library")
            configurations.create("customToolClasspath") {
                it.isCanBeConsumed = false
                it.isCanBeResolved = true
            }
        }

        val platform = project.configurations.getByName(WowPlugin.JACKSON_PLATFORM_CONFIGURATION)
        platform.isCanBeConsumed.assert().isFalse()
        platform.isCanBeResolved.assert().isFalse()
        project.configurations.getByName("apiElements").extendsFrom.contains(platform).assert().isFalse()
        project.configurations.getByName("runtimeElements").extendsFrom.contains(platform).assert().isFalse()
        project.configurations.getByName("customToolClasspath").extendsFrom.contains(platform).assert().isFalse()
        project.configurations.getByName("compileClasspath").extendsFrom.contains(platform).assert().isTrue()
        project.configurations.getByName("runtimeClasspath").extendsFrom.contains(platform).assert().isTrue()
    }

    @Test
    fun `when io_spring_dependency_management is applied alignment should step aside`() {
        val project = buildProject {
            pluginManager.apply("io.spring.dependency-management")
            dependencies.add("implementation", dependencies.platform(WowPlugin.springBootBom))
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath")["jackson-databind"].assert().isEqualTo("3.2.3")
        project.configurations.getByName(
            WowPlugin.JACKSON_PLATFORM_CONFIGURATION
        ).dependencies.isEmpty().assert().isTrue()
    }

    @Test
    fun `a local java-platform project importing Spring Boot BOM should align Jackson to Boot's version`() {
        seedRepository()
        val rootDir = File(directory, "multi-${System.nanoTime()}")
        val root = ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
        val deps = ProjectBuilder.builder()
            .withParent(root)
            .withProjectDir(File(rootDir, "dependencies"))
            .withName("dependencies")
            .build()
        deps.pluginManager.apply("java-platform")
        deps.extensions.getByType(JavaPlatformExtension::class.java).allowDependencies()
        deps.repositories.maven { it.url = repository.toURI() }
        deps.dependencies.add("api", deps.dependencies.platform(WowPlugin.springBootBom))

        val shop = ProjectBuilder.builder()
            .withParent(root)
            .withProjectDir(File(rootDir, "shop"))
            .withName("shop")
            .build()
        shop.extensions.extraProperties.set("kotlin.stdlib.default.dependency", "false")
        shop.pluginManager.apply(WowPlugin.SERVICE_ID)
        shop.pluginManager.apply("org.jetbrains.kotlin.jvm")
        shop.repositories.maven { it.url = repository.toURI() }
        shop.dependencies.add("implementation", shop.dependencies.platform(deps))
        shop.dependencies.add("implementation", "tools.jackson.module:jackson-module-kotlin")
        shop.dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")

        (deps as ProjectInternal).evaluate()
        (shop as ProjectInternal).evaluate()

        jacksonVersions(shop, "runtimeClasspath").assert().isEqualTo(
            mapOf(
                "jackson-core" to "3.1.8",
                "jackson-databind" to "3.1.8",
                "jackson-module-kotlin" to "3.1.8",
                "jackson-dataformat-yaml" to "3.1.8",
            ),
        )
    }

    @Test
    fun `a non-Spring-Boot external platform alone should leave Jackson untouched`() {
        val project = buildProject {
            dependencies.add("implementation", dependencies.platform("com.example:other-bom:1.0.0"))
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath")["jackson-databind"].assert().isEqualTo("3.2.3")
        project.configurations.getByName(
            WowPlugin.JACKSON_PLATFORM_CONFIGURATION
        ).dependencies.isEmpty().assert().isTrue()
    }

    @Test
    fun `a non-Spring-Boot external platform alongside wow-spring-boot should fall back to Wow's Boot BOM`() {
        val project = buildProject {
            dependencies.add("implementation", dependencies.platform("com.example:other-bom:1.0.0"))
            dependencies.add("implementation", "me.ahoo.wow:wow-spring-boot")
            dependencies.add("implementation", "tools.jackson.module:jackson-module-kotlin:3.1.8")
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath").assert().isEqualTo(
            mapOf(
                "jackson-core" to "3.1.8",
                "jackson-databind" to "3.1.8",
                "jackson-module-kotlin" to "3.1.8",
                "jackson-dataformat-yaml" to "3.1.8",
            ),
        )
    }

    @Test
    fun `unversioned jackson-databind and other tools_jackson dependencies should still align to Boot's version`() {
        val project = buildProject {
            dependencies.add("implementation", dependencies.platform(WowPlugin.springBootBom))
            dependencies.add("implementation", "tools.jackson.core:jackson-databind")
            dependencies.add("implementation", "tools.jackson.core:jackson-core")
            dependencies.add("implementation", "tools.jackson:jackson-extra:1.0.0")
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath").assert().isEqualTo(
            mapOf(
                "jackson-core" to "3.1.8",
                "jackson-databind" to "3.1.8",
                "jackson-dataformat-yaml" to "3.1.8",
                "jackson-extra" to "1.0.0",
            ),
        )
    }

    @Test
    fun `a Spring Boot BOM that does not manage Jackson 3 should leave resolution untouched`() {
        val project = buildProject {
            dependencies.add(
                "implementation",
                dependencies.platform("org.springframework.boot:spring-boot-dependencies:3.5.0")
            )
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath")["jackson-databind"].assert().isEqualTo("3.2.3")
        project.configurations.getByName(
            WowPlugin.JACKSON_PLATFORM_CONFIGURATION
        ).dependencies.isEmpty().assert().isTrue()
    }

    @Test
    fun `non-platform attributed dependencies and file dependencies should not interfere with alignment`() {
        val localJar = File(directory, "local-lib.jar").apply { writeText("") }
        val project = buildProject {
            dependencies.add("implementation", dependencies.platform(WowPlugin.springBootBom))
            dependencies.add("implementation", files(localJar))
            val attributed = dependencies.create("com.example:other-lib:1.0.0") as ModuleDependency
            attributed.attributes { attrs ->
                attrs.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
                attrs.attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
            }
            dependencies.add("implementation", attributed)
            dependencies.add("implementation", "io.swagger.core.v3:swagger-core:3.0.0")
        }

        jacksonVersions(project, "runtimeClasspath")["jackson-databind"].assert().isEqualTo("3.1.8")
    }
}
