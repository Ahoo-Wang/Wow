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

import me.ahoo.wow.gradle.WowPlugin.Companion.DOCKERFILE_TASK
import org.gradle.api.Project
import org.gradle.api.distribution.DistributionContainer
import org.gradle.api.plugins.ApplicationPlugin
import org.gradle.api.plugins.BasePlugin
import org.gradle.api.tasks.TaskProvider

/**
 * The service's container Dockerfile: `generateWowDockerfile` ([GenerateDockerfile]) writes a multi-stage non-root
 * JVM Dockerfile into `build/wow/docker/Dockerfile` from the service name [helmValues] writes, the Gradle distribution
 * name, the `ports` of `wow { kubernetes { values } }`, and any overrides in [WowDockerExtension]. It is part of
 * `assemble`.
 */
internal object DockerRole {
    fun docker(project: Project, extension: WowServiceExtension, helmValues: TaskProvider<GenerateHelmValues>) {
        val docker = extension.docker
        docker.baseImage.convention(GenerateDockerfile.DEFAULT_BASE_IMAGE)
        docker.applicationName.convention(project.name)
        docker.javaOpts.convention(GenerateDockerfile.DEFAULT_JAVA_OPTS)
        docker.appJarPatterns.convention(emptyList())
        docker.outputFile.convention(project.layout.buildDirectory.file("wow/docker/Dockerfile"))
        project.pluginManager.withPlugin(ApplicationPlugin.APPLICATION_PLUGIN_NAME) {
            val distributions = project.extensions.getByType(DistributionContainer::class.java)
            docker.applicationName.convention(
                distributions.named(MAIN_DISTRIBUTION).flatMap { it.distributionBaseName },
            )
        }
        val dockerfile = project.tasks.register(DOCKERFILE_TASK, GenerateDockerfile::class.java) { task ->
            task.group = GROUP_NAME
            task.description = "Writes the service's multi-stage non-root Dockerfile from its build and chart " +
                "metadata into build/wow/docker/Dockerfile."
            task.generatedValues.set(helmValues.flatMap { it.outputFile })
            task.kubernetesValues.from(extension.kubernetes.values)
            task.applicationName.set(docker.applicationName)
            task.baseImage.set(docker.baseImage)
            task.httpPort.set(docker.httpPort)
            task.internalPort.set(docker.internalPort)
            task.javaOpts.set(docker.javaOpts)
            task.appJarPatterns.set(docker.appJarPatterns)
            task.outputFile.set(docker.outputFile)
        }
        project.tasks.named(BasePlugin.ASSEMBLE_TASK_NAME) { it.dependsOn(dockerfile) }
    }

    private const val GROUP_NAME = "wow"
    private const val MAIN_DISTRIBUTION = "main"
}
