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

import io.gitlab.arturbosch.detekt.Detekt
import io.gitlab.arturbosch.detekt.extensions.DetektExtension
import me.ahoo.test.asserts.assert
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** In-process wiring tests for [DetektPurity] (#9279). */
class DetektPurityTest {
    @TempDir
    lateinit var directory: File

    private fun domainProject(name: String = "shop"): Project =
        wowProject(File(directory, name).apply { mkdirs() }, kotlin = true, id = WowPlugin.ID)

    @Test
    fun `a module without detekt should not apply detekt or register purity tasks`() {
        val project = domainProject("no-detekt")
        project.pluginManager.hasPlugin(DetektPurity.DETEKT_PLUGIN_ID).assert().isFalse()
        project.tasks.findByName(DetektPurity.WRITE_CONFIG_TASK).assert().isNull()
        project.extensions.getByType(WowExtension::class.java).detektPurity.get().assert().isTrue()
    }

    @Test
    fun `applying detekt after me ahoo wow should layer purity config before project config on detektMain`() {
        val project = domainProject("detekt-after")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)

        val userConfig = File(project.projectDir, "config/detekt.yml").apply {
            parentFile.mkdirs()
            writeText("style:\n  MaxLineLength:\n    active: false\n")
        }
        project.extensions.getByType(DetektExtension::class.java).config.setFrom(userConfig)

        val writeTask = project.tasks.getByName(DetektPurity.WRITE_CONFIG_TASK) as DetektPurity.WriteDetektPurityConfig
        writeTask.group.assert().isNull()
        writeTask.write()
        val purityFile = writeTask.outputFile.get().asFile
        purityFile.isFile.assert().isTrue()
        purityFile.readText(Charsets.UTF_8).assert().contains(
            "ForbiddenMethodCall:",
            "java.time.Instant.now",
            "java.lang.System.currentTimeMillis",
            "java.util.UUID.randomUUID",
            "ForbiddenImport:",
            "kotlin.random.Random",
        )

        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        val files = detektMain.config.files.toList()
        files.map { it.canonicalFile }.assert().containsExactly(purityFile.canonicalFile, userConfig.canonicalFile)
    }

    @Test
    fun `applying detekt before me ahoo wow should also wire purity config onto detektMain`() {
        val dir = File(directory, "detekt-before").apply { mkdirs() }
        val project = ProjectBuilder.builder().withProjectDir(dir).withName("shop").build()
        project.extensions.extraProperties.set("kotlin.stdlib.default.dependency", "false")
        project.pluginManager.apply("org.jetbrains.kotlin.jvm")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)
        project.pluginManager.apply(WowPlugin.ID)

        val writeTask = project.tasks.getByName(DetektPurity.WRITE_CONFIG_TASK) as DetektPurity.WriteDetektPurityConfig
        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        detektMain.config.files.map { it.canonicalFile }.assert()
            .containsExactly(writeTask.outputFile.get().asFile.canonicalFile)
    }

    @Test
    fun `disabling detektPurity should omit purity config while keeping user detekt config`() {
        val project = domainProject("disabled")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)
        val userConfig = File(project.projectDir, "config/detekt.yml").apply {
            parentFile.mkdirs()
            writeText("style:\n  MaxLineLength:\n    active: false\n")
        }
        project.extensions.getByType(DetektExtension::class.java).config.setFrom(userConfig)
        project.extensions.getByType(WowExtension::class.java).detektPurity.set(false)

        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        detektMain.config.files.map { it.canonicalFile }.assert().containsExactly(userConfig.canonicalFile)
    }

    @Test
    fun `attach and configOf should handle missing extension config and non-detekt targets cleanly`() {
        val project = domainProject("helpers")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)
        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        val plainTask = project.tasks.register("plain").get()
        val extraFile = project.layout.buildDirectory.file("wow/extra.yml")
        val extraFiles = project.files(extraFile)

        DetektPurity.configOf(plainTask).assert().isNull()
        DetektPurity.attach(plainTask, project.provider { extraFiles }, null)
        DetektPurity.attach(detektMain, project.provider { extraFiles }, null)
        detektMain.config.files.map { it.canonicalFile }.assert().contains(extraFile.get().asFile.canonicalFile)
    }
}
