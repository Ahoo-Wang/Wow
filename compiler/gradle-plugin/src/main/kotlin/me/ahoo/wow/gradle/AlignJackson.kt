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

import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.Dependency
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.ModuleDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.Usage
import org.gradle.api.tasks.SourceSetContainer

/**
 * Keeps Jackson 3 (`tools.jackson.*`) aligned on one version — the version managed by the module's Spring Boot BOM —
 * across every JVM source set's compile and runtime class paths of a module built with `me.ahoo.wow` or
 * `me.ahoo.wow.service`.
 *
 * A Gradle build that imports `org.springframework.boot:spring-boot-dependencies` with `platform(...)` (directly,
 * through a local platform project such as `:dependencies`, or transitively through `wow-spring-boot`) beside a
 * library asking for a later Jackson 3 minor (such as `springdoc 3.2`'s `swagger-core 3`) otherwise lets Gradle's
 * conflict resolution lift Jackson above Spring Boot's version. Enforcing `tools.jackson:jackson-bom` inside a
 * non-published `dependencyScope` configuration ([WowPlugin.JACKSON_PLATFORM_CONFIGURATION]) keeps every build class
 * path on Spring Boot's Jackson while leaving consumable variants (`apiElements`, `runtimeElements`) — and therefore
 * published POMs and Gradle Module Metadata — completely untouched.
 *
 * The alignment resolves lazily (inside `withDependencies`, never during plugin application) and steps aside whenever:
 * - [WowExtension.alignJackson] is `false`;
 * - `io.spring.dependency-management` is applied (it already enforces Boot's BOM versions);
 * - the module explicitly declares `tools.jackson:jackson-bom` (regular or enforced) or a versioned
 *   `tools.jackson.core:jackson-databind`;
 * - the module brings no Spring Boot BOM (directly, via a declared platform, or via `wow-spring-boot` /
 *   `wow-test-spring-boot`).
 */
internal object AlignJackson {
    private const val SPRING_DEPENDENCY_MANAGEMENT = "io.spring.dependency-management"
    private const val JACKSON_BOM_GROUP = "tools.jackson"
    private const val JACKSON_BOM_NAME = "jackson-bom"
    private const val JACKSON_DATABIND_GROUP = "tools.jackson.core"
    private const val JACKSON_DATABIND_NAME = "jackson-databind"
    private val SPRING_BOOT_HOST_ARTIFACTS = setOf("wow-spring-boot", "wow-test-spring-boot")
    private val PLATFORM_CATEGORIES = setOf(Category.REGULAR_PLATFORM, Category.ENFORCED_PLATFORM)
    private val springBootBomParts: List<String> by lazy { WowPlugin.springBootBom.split(':') }
    private val springBootBomGroup: String by lazy { springBootBomParts[0] }
    private val springBootBomName: String by lazy { springBootBomParts[1] }

    /**
     * Registers [WowPlugin.JACKSON_PLATFORM_CONFIGURATION] in [project] and wires every JVM source set's compile and
     * runtime class paths to extend it.
     */
    fun register(project: Project, extension: WowExtension) {
        extension.alignJackson.convention(true)
        val jacksonPlatform = project.configurations.dependencyScope(WowPlugin.JACKSON_PLATFORM_CONFIGURATION) {
            it.description =
                "Enforces the Jackson 3 BOM managed by Spring Boot on this project's class paths; never published."
            it.withDependencies { dependencies ->
                if (!extension.alignJackson.get()) return@withDependencies
                if (project.pluginManager.hasPlugin(SPRING_DEPENDENCY_MANAGEMENT)) return@withDependencies
                val version = resolveBootJackson(project) ?: return@withDependencies
                dependencies.add(
                    project.dependencies.enforcedPlatform("$JACKSON_BOM_GROUP:$JACKSON_BOM_NAME:$version"),
                )
            }
        }
        val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
        sourceSets.configureEach { sourceSet ->
            project.configurations.named(sourceSet.compileClasspathConfigurationName) {
                it.extendsFrom(jacksonPlatform.get())
            }
            project.configurations.named(sourceSet.runtimeClasspathConfigurationName) {
                it.extendsFrom(jacksonPlatform.get())
            }
        }
    }

    /**
     * Resolves the Jackson 3 version managed by [project]'s Spring Boot BOM, or returns `null` when alignment should
     * not apply (explicit user Jackson declaration, no Spring Boot BOM, or unresolvable).
     */
    internal fun resolveBootJackson(project: Project): String? {
        val declared = declaredDependencies(project)
        if (declared.any(::isExplicitJacksonChoice)) return null

        val candidatePlatforms = declared.mapNotNull(::candidatePlatform)
        if (candidatePlatforms.isNotEmpty()) {
            resolveDatabindVersion(project, candidatePlatforms, requireSpringBootBom = true)?.let { return it }
        }

        if (declared.any(::isWowSpringBootHost)) {
            val bootBom = project.dependencies.platform(WowPlugin.springBootBom)
            return resolveDatabindVersion(project, listOf(bootBom), requireSpringBootBom = true)
        }
        return null
    }

    /**
     * Collects every dependency declared in configurations feeding [project]'s JVM source sets (excluding
     * [WowPlugin.JACKSON_PLATFORM_CONFIGURATION] itself).
     */
    private fun declaredDependencies(project: Project): List<Dependency> {
        val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
        val roots = sourceSets.flatMap { sourceSet ->
            listOfNotNull(
                project.configurations.findByName(sourceSet.compileClasspathConfigurationName),
                project.configurations.findByName(sourceSet.runtimeClasspathConfigurationName),
            )
        }
        val seen = linkedSetOf<Configuration>()
        val pending = ArrayDeque(roots)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (current.name == WowPlugin.JACKSON_PLATFORM_CONFIGURATION || !seen.add(current)) continue
            pending.addAll(current.extendsFrom)
        }
        return seen.flatMap { it.dependencies }
    }

    /**
     * Whether [dependency] is an explicit user Jackson version choice: `tools.jackson:jackson-bom` (regular or
     * enforced), or a versioned `tools.jackson.core:jackson-databind`.
     */
    private fun isExplicitJacksonChoice(dependency: Dependency): Boolean = when {
        dependency.group == JACKSON_BOM_GROUP && dependency.name == JACKSON_BOM_NAME -> true
        dependency.group == JACKSON_DATABIND_GROUP &&
            dependency.name == JACKSON_DATABIND_NAME &&
            !dependency.version.isNullOrBlank() -> true
        else -> false
    }

    /**
     * Returns a copy of [dependency] when it is a platform that could bring `spring-boot-dependencies` (any local
     * platform project or any non-Wow external platform), or `null` otherwise.
     */
    private fun candidatePlatform(dependency: Dependency): Dependency? {
        if (dependency !is ModuleDependency || !isPlatform(dependency)) return null
        return when (dependency) {
            is ProjectDependency -> dependency.copy()
            is ExternalModuleDependency -> dependency.takeIf { it.group != WowArtifacts.GROUP }?.copy()
            else -> null
        }
    }

    private fun isPlatform(dependency: ModuleDependency): Boolean =
        dependency.attributes.keySet().any { key ->
            key.name == Category.CATEGORY_ATTRIBUTE.name &&
                dependency.attributes.getAttribute(key)?.toString() in PLATFORM_CATEGORIES
        }

    private fun isWowSpringBootHost(dependency: Dependency): Boolean =
        dependency.group == WowArtifacts.GROUP && dependency.name in SPRING_BOOT_HOST_ARTIFACTS

    private fun resolveDatabindVersion(
        project: Project,
        platforms: List<Dependency>,
        requireSpringBootBom: Boolean,
    ): String? {
        val detached = project.configurations.detachedConfiguration(
            *platforms.toTypedArray(),
            project.dependencies.create("$JACKSON_DATABIND_GROUP:$JACKSON_DATABIND_NAME"),
        )
        detached.attributes { attributes ->
            attributes.attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
            attributes.attribute(
                Category.CATEGORY_ATTRIBUTE,
                project.objects.named(Category::class.java, Category.LIBRARY),
            )
        }
        val components = detached.incoming.resolutionResult.allComponents.mapNotNull { it.moduleVersion }
        if (requireSpringBootBom &&
            components.none { it.group == springBootBomGroup && it.name == springBootBomName }
        ) {
            return null
        }
        return components.singleOrNull {
            it.group == JACKSON_DATABIND_GROUP && it.name == JACKSON_DATABIND_NAME
        }?.version
    }
}
