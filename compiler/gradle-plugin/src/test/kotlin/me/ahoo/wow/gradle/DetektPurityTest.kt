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
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.tasks.InputFiles
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** In-process wiring tests for [DetektPurity] (#9279, #9545). */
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
            "@ServiceRoute",
            "@Suppress(\"ForbiddenMethodCall\")",
            "@file:Suppress(\"ForbiddenImport\")",
        )

        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        val files = detektMain.config.files.toList()
        files.map { it.canonicalFile }.assert().containsExactly(purityFile.canonicalFile, userConfig.canonicalFile)
        detektMain.excludes.assert().contains(DetektPurity.GENERATED_SOURCES_PATTERN)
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
        detektMain.excludes.assert().contains(DetektPurity.GENERATED_SOURCES_PATTERN)
    }

    @Test
    fun `disabling detektPurity should omit purity config while keeping user detekt config and generated exclusion`() {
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
        detektMain.excludes.assert().contains(DetektPurity.GENERATED_SOURCES_PATTERN)
    }

    @Test
    fun `detektMain should exclude generated sources registered as a source root while keeping hand-written and user excludes`() {
        val project = domainProject("generated-excludes")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)

        val mainRoot = File(project.projectDir, "src/main/kotlin")
        val kspRoot = File(project.projectDir, "build/generated/ksp/main/kotlin")
        val cart = File(mainRoot, "sample/Cart.kt").apply {
            parentFile.mkdirs()
            writeText("package sample\nclass Cart\n")
        }
        val handWrittenGeneratedPackage = File(mainRoot, "sample/generated/NamedModel.kt").apply {
            parentFile.mkdirs()
            writeText("package sample.generated\nclass NamedModel\n")
        }
        val legacy = File(mainRoot, "sample/Legacy.kt").apply {
            parentFile.mkdirs()
            writeText("package sample\nclass Legacy\n")
        }
        val kspGenerated = File(kspRoot, "sample/CartModel.kt").apply {
            parentFile.mkdirs()
            writeText("package sample\nobject CartModel\n")
        }

        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        detektMain.setSource(project.files(mainRoot, kspRoot))
        detektMain.exclude("**/Legacy.kt")

        detektMain.excludes.assert().contains(DetektPurity.GENERATED_SOURCES_PATTERN, "**/Legacy.kt")
        val resolved = detektMain.source.files.map { it.canonicalFile }
        resolved.assert().contains(cart.canonicalFile, handWrittenGeneratedPackage.canonicalFile)
        resolved.assert().doesNotContain(kspGenerated.canonicalFile, legacy.canonicalFile)
    }

    @Test
    fun `detektMain should follow a custom build directory when excluding generated sources`() {
        val project = domainProject("custom-build-dir")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)
        project.layout.buildDirectory.set(project.file("custom-out"))

        val mainRoot = File(project.projectDir, "src/main/kotlin")
        val kspRoot = File(project.projectDir, "custom-out/generated/ksp/main/kotlin")
        val cart = File(mainRoot, "sample/Cart.kt").apply {
            parentFile.mkdirs()
            writeText("package sample\nclass Cart\n")
        }
        val kspGenerated = File(kspRoot, "sample/CartModel.kt").apply {
            parentFile.mkdirs()
            writeText("package sample\nobject CartModel\n")
        }

        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        detektMain.setSource(project.files(mainRoot, kspRoot))

        val resolved = detektMain.source.files.map { it.canonicalFile }
        resolved.assert().contains(cart.canonicalFile)
        resolved.assert().doesNotContain(kspGenerated.canonicalFile)
    }

    @Test
    fun `attach and configOf should handle missing extension config and non-source targets cleanly`() {
        val project = domainProject("helpers")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)
        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        val plainTask = project.tasks.register("plain").get()
        val nonSourceTask = project.tasks.register("nonSourceConfig", ConfigOnlyTask::class.java).get()
        val extraFile = project.layout.buildDirectory.file("wow/extra.yml")
        val extraFiles = project.files(extraFile)
        val generatedDir = project.layout.buildDirectory.dir(DetektPurity.GENERATED_DIRECTORY)

        DetektPurity.configOf(plainTask).assert().isNull()
        DetektPurity.attach(plainTask, project.provider { extraFiles }, null, generatedDir)
        DetektPurity.attach(nonSourceTask, project.provider { extraFiles }, null, generatedDir)
        nonSourceTask.config.files.map { it.canonicalFile }.assert().contains(extraFile.get().asFile.canonicalFile)
        DetektPurity.attach(detektMain, project.provider { extraFiles }, null, generatedDir)
        detektMain.config.files.map { it.canonicalFile }.assert().contains(extraFile.get().asFile.canonicalFile)
    }

    @Test
    fun `disabledPurityRules and warning action should detect deactivated purity rules in user configs (#9833)`() {
        val disabledBoth = """
            style:
              ForbiddenMethodCall:
                active: false # turned off by generated config
              ForbiddenImport:
                active: false
              MaxLineLength:
                active: false
        """.trimIndent()
        DetektPurity.disabledPurityRules(disabledBoth).assert()
            .containsExactlyInAnyOrder("ForbiddenMethodCall", "ForbiddenImport")

        val activeOnly = """
            style:
              ForbiddenMethodCall:
                active: true
              # ForbiddenImport:
              #   active: false
              MaxLineLength:
                active: false
        """.trimIndent()
        DetektPurity.disabledPurityRules(activeOnly).assert().isEmpty()

        val project = domainProject("warn-disabled")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)
        val userConfig = File(project.projectDir, "config/detekt.yml").apply {
            parentFile.mkdirs()
            writeText(disabledBoth)
        }
        val extension = project.extensions.getByType(DetektExtension::class.java)
        extension.config.setFrom(userConfig)
        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        val action = DetektPurity.WarnDisabledPurityRules(
            project.extensions.getByType(WowExtension::class.java).detektPurity,
            extension.config,
        )
        action.execute(detektMain)
        project.extensions.getByType(WowExtension::class.java).detektPurity.set(false)
        action.execute(detektMain)
    }

    abstract class ConfigOnlyTask : DefaultTask() {
        @get:InputFiles
        abstract val config: ConfigurableFileCollection
    }
}
