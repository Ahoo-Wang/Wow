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
import org.gradle.api.GradleException
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.InputFiles
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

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
        project.extensions.getByType(WowExtension::class.java).detektPurityExcludes.get().assert().isEmpty()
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

        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        val files = detektMain.config.files.toList()
        files.map { it.canonicalFile }.assert().containsExactly(purityFile.canonicalFile, userConfig.canonicalFile)
        detektMain.excludes.assert().contains(DetektPurity.GENERATED_SOURCES_PATTERN)

        val purityTask = project.tasks.getByName(DetektPurity.PURITY_TASK) as Detekt
        purityTask.buildUponDefaultConfig.assert().isFalse()
        purityTask.allRules.assert().isFalse()
        purityTask.autoCorrect.assert().isFalse()
        purityTask.config.files.map { it.canonicalFile }.assert().containsExactly(purityFile.canonicalFile)
        purityTask.excludes.assert().contains(DetektPurity.GENERATED_SOURCES_PATTERN)
        purityTask.onlyIf.isSatisfiedBy(purityTask).assert().isTrue()
        val check = project.tasks.getByName("check")
        check.taskDependencies.getDependencies(check).map { it.name }.assert().contains(DetektPurity.PURITY_TASK)
    }

    @Test
    fun `bundled detekt-purity yaml declares exact forbidden method calls and imports`() {
        val project = domainProject("bundled-yaml")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)
        val writeTask = project.tasks.getByName(DetektPurity.WRITE_CONFIG_TASK) as DetektPurity.WriteDetektPurityConfig
        writeTask.write()
        val yamlText = writeTask.outputFile.get().asFile.readText(Charsets.UTF_8)
        val yamlValues = Regex("""^\s*-\s*value:\s*'([^']+)'""", RegexOption.MULTILINE)
            .findAll(yamlText)
            .map { it.groupValues[1] }
            .toList()
        yamlValues.assert().contains(
            "java.time.Instant.now",
            "java.time.MonthDay.now",
            "java.time.OffsetTime.now",
            "java.util.Calendar.getInstance",
            "java.time.Clock.system",
            "kotlin.time.Clock.System.now",
            "java.lang.System.currentTimeMillis",
            "java.util.UUID.randomUUID",
            "kotlin.uuid.Uuid.Companion.random",
            "kotlin.collections.random",
            "kotlin.collections.randomOrNull",
            "kotlin.collections.shuffled(kotlin.collections.Iterable)",
            "kotlin.collections.shuffle(kotlin.collections.MutableList)",
            "kotlin.sequences.shuffled(kotlin.sequences.Sequence)",
            "java.util.Collections.shuffle(kotlin.collections.MutableList)",
            "java.time.ZoneId.systemDefault",
            "java.util.TimeZone.getDefault",
            "java.util.Locale.getDefault",
            "kotlin.random.Random",
        )
        yamlText.assert().contains(
            "ForbiddenMethodCall:",
            "ForbiddenImport:",
            "@ServiceRoute",
            "@Suppress(\"ForbiddenMethodCall\")",
            "@file:Suppress(\"ForbiddenImport\")",
        )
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

        val purityTask = project.tasks.getByName(DetektPurity.PURITY_TASK) as Detekt
        purityTask.config.files.assert().isEmpty()
        purityTask.onlyIf.isSatisfiedBy(purityTask).assert().isFalse()
    }

    @Test
    fun `hasOwnAggregates and PurityEnabledSpec skip split service modules with zero own aggregates`() {
        val dir = File(directory, "split-service").apply { mkdirs() }
        val project = wowProject(dir, kotlin = true, id = WowPlugin.SERVICE_ID)
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)

        val purityTask = project.tasks.getByName(DetektPurity.PURITY_TASK) as Detekt
        val fragmentDir = project.layout.buildDirectory.dir(DomainRole.FRAGMENT_DIRECTORY).get().asFile
        // No fragment yet -> skipped on a service module.
        DetektPurity.hasOwnAggregates(fragmentDir).assert().isFalse()
        purityTask.onlyIf.isSatisfiedBy(purityTask).assert().isFalse()

        // Service fragment with routes only (empty aggregates) -> still skipped.
        val fragment = File(fragmentDir, "META-INF/wow/manifest/ops-server.json").apply {
            parentFile.mkdirs()
            writeText("""{"format":1,"contexts":[{"name":"ops","aggregates":[],"routes":[{"name":"r"}]}]}""")
        }
        DetektPurity.hasOwnAggregates(fragmentDir).assert().isFalse()
        purityTask.onlyIf.isSatisfiedBy(purityTask).assert().isFalse()

        // Single-module service fragment with an aggregate -> enabled.
        fragment.writeText("""{"format":1,"contexts":[{"name":"shop","aggregates":[{"name":"cart"}]}]}""")
        DetektPurity.hasOwnAggregates(fragmentDir).assert().isTrue()
        purityTask.onlyIf.isSatisfiedBy(purityTask).assert().isTrue()

        // Opting out disables even when own aggregates exist.
        project.extensions.getByType(WowExtension::class.java).detektPurity.set(false)
        purityTask.onlyIf.isSatisfiedBy(purityTask).assert().isFalse()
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

    @Test
    fun `purityClasspath, jvmTarget capping, jdkHome fallback, and malformed fragments are handled cleanly`() {
        val project = domainProject("helpers-extra")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)

        // purityClasspath prepends detektClasspath's kotlin-stdlib*.jar ahead of compileClasspath.
        val appJar = File(project.projectDir, "libs/app.jar")
        val newStdlib = File(project.projectDir, "libs/kotlin-stdlib-2.4.21.jar")
        val stdlibPom = File(project.projectDir, "libs/kotlin-stdlib.pom")
        val detektStdlib = File(project.projectDir, "libs/kotlin-stdlib-2.0.21.jar")
        val detektCli = File(project.projectDir, "libs/detekt-cli-1.23.8.jar")
        val compile = project.files(appJar, newStdlib, stdlibPom)
        val detektCp = project.files(detektStdlib, detektCli, stdlibPom)
        DetektPurity.purityClasspath(compile, detektCp).files.toList().assert()
            .containsExactly(detektStdlib, appJar, newStdlib, stdlibPom)

        // capDetektJvmTarget formats legacy 1.8 and caps targets above Detekt's ceiling (22).
        DetektPurity.capDetektJvmTarget("1.8").assert().isEqualTo("1.8")
        DetektPurity.capDetektJvmTarget("17").assert().isEqualTo("17")
        DetektPurity.capDetektJvmTarget("21").assert().isEqualTo("21")
        DetektPurity.capDetektJvmTarget("25").assert().isEqualTo(DetektPurity.MAX_DETEKT_JVM_TARGET.toString())

        // detektJvmTargetOf prefers compileKotlin.compilerOptions.jvmTarget and falls back to Java toolchain/compat.
        val javaExt = project.extensions.getByType(JavaPluginExtension::class.java)
        val toolchains = project.extensions.getByType(JavaToolchainService::class.java)
        val compileKotlin = project.tasks.named("compileKotlin", KotlinCompile::class.java).get()
        compileKotlin.compilerOptions.jvmTarget.convention(null as JvmTarget?)
        compileKotlin.compilerOptions.jvmTarget.set(null as JvmTarget?)
        javaExt.targetCompatibility = JavaVersion.VERSION_1_8
        DetektPurity.detektJvmTargetOf(project, javaExt).get().assert().isEqualTo("1.8")
        javaExt.toolchain.languageVersion.set(JavaLanguageVersion.of(25))
        DetektPurity.detektJvmTargetOf(project, javaExt).get().assert()
            .isEqualTo(DetektPurity.MAX_DETEKT_JVM_TARGET.toString())
        // Toolchain > 22 falls back to daemon JDK (java.home) for Detekt's jdkHome.
        DetektPurity.detektJdkHomeOf(project, javaExt, toolchains).get().asFile.canonicalFile.assert()
            .isEqualTo(File(System.getProperty("java.home")).canonicalFile)
        // Toolchain <= 22 uses the toolchain JDK.
        javaExt.toolchain.languageVersion.set(JavaLanguageVersion.of(21))
        DetektPurity.detektJdkHomeOf(project, javaExt, toolchains).get().asFile.isDirectory.assert().isTrue()
        // Explicit Kotlin compilerOptions.jvmTarget takes precedence over Java toolchain.
        compileKotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        DetektPurity.detektJvmTargetOf(project, javaExt).get().assert().isEqualTo("17")

        // User explicit jvmTarget on Detekt task overrides our convention rather than being clobbered.
        val purityTask = project.tasks.getByName(DetektPurity.PURITY_TASK) as Detekt
        purityTask.jvmTarget.assert().isEqualTo("17")
        purityTask.jvmTarget = "11"
        purityTask.jvmTarget.assert().isEqualTo("11")

        // applyJvmTarget falls back to public setJvmTarget when no internal getJvmTargetProp getter exists.
        val setterOnly = SetterOnlyJvmTarget()
        DetektPurity.applyJvmTarget(setterOnly, project.provider { "21" })
        setterOnly.jvmTarget.assert().isEqualTo("21")

        // Malformed or non-JSON files under fragment directory return false.
        val badDir = File(project.projectDir, "bad-fragments").apply { mkdirs() }
        File(badDir, "notes.txt").writeText("ignored")
        File(badDir, "broken.json").writeText("{not valid json")
        File(badDir, "array-root.json").writeText("""["not-an-object"]""")
        File(badDir, "no-contexts.json").writeText("""{"format":1}""")
        File(badDir, "non-object-context.json").writeText("""{"contexts":["bad",{}]}""")
        DetektPurity.hasOwnAggregates(badDir).assert().isFalse()
    }

    @Test
    fun `detektPurityExcludes renders normalized, deduplicated, YAML-safe excludes and respects user rule overrides`() {
        val project = domainProject("purity-excludes")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)
        val userConfig = File(project.projectDir, "config/detekt.yml").apply {
            parentFile.mkdirs()
            writeText(
                """
                style:
                  ForbiddenImport:
                    active: true
                    imports:
                      - value: 'java.util.logging.*'
                  ForbiddenMethodCall:
                    active: true
                    excludes:
                      - '**/other/**'
                """.trimIndent(),
            )
        }
        val detektExt = project.extensions.getByType(DetektExtension::class.java)
        detektExt.config.setFrom(userConfig)
        val extension = project.extensions.getByType(WowExtension::class.java)
        extension.detektPurityExcludes.addAll(
            listOf("**/adapter/**", "./sample/infra/", "ClockHelper.kt", "**/O'BrienAdapter.kt"),
        )
        extension.detektPurityExcludes.addAll(listOf("build/generated/**", "**/build/generated/**", "glob:custom/**"))

        val writeTask = project.tasks.getByName(DetektPurity.WRITE_CONFIG_TASK) as DetektPurity.WriteDetektPurityConfig
        writeTask.write()
        val rendered = writeTask.outputFile.get().asFile.readText(Charsets.UTF_8)
        val expectedBlock = """
            |    excludes:
            |      - '**/build/generated/**'
            |      - '**/ClockHelper.kt'
            |      - '**/O''BrienAdapter.kt'
            |      - '**/adapter/**'
            |      - '**/sample/infra/**'
            |      - 'glob:**/custom/**'
        """.trimMargin()
        rendered.split(expectedBlock).size.assert().isEqualTo(3)
        rendered.assert().contains("detektPurityExcludes")

        val writeMainTask = project.tasks.getByName(DetektPurity.WRITE_MAIN_CONFIG_TASK) as
            DetektPurity.WriteDetektPurityConfig
        writeMainTask.write()
        writeMainTask.outputFile.get().asFile.readText(Charsets.UTF_8).split(expectedBlock).size.assert().isEqualTo(2)

        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        detektMain.config.files.map { it.canonicalFile }.assert().containsExactly(
            writeMainTask.outputFile.get().asFile.canonicalFile,
            userConfig.canonicalFile,
        )
        DetektPurity.WarnDisabledPurityRules(
            extension.detektPurity,
            detektExt.config,
            extension.detektPurityExcludes,
        ).execute(detektMain)
    }

    @Test
    fun `normalizeExcludePattern, inspectUserPurityRules, renderConfig, and validateExcludeReach handle edge cases`() {
        DetektPurityConfig.normalizeExcludePattern("**/adapter/**").assert().isEqualTo("**/adapter/**")
        DetektPurityConfig.normalizeExcludePattern("**/adapter/").assert().isEqualTo("**/adapter/**")
        DetektPurityConfig.normalizeExcludePattern("sample/adapter/**").assert().isEqualTo("**/sample/adapter/**")
        DetektPurityConfig.normalizeExcludePattern("./sample/adapter/").assert().isEqualTo("**/sample/adapter/**")
        DetektPurityConfig.normalizeExcludePattern("ClockAdapter.kt").assert().isEqualTo("**/ClockAdapter.kt")
        DetektPurityConfig.normalizeExcludePattern("**Adapter.kt").assert().isEqualTo("**Adapter.kt")
        DetektPurityConfig.normalizeExcludePattern("/abs/path/Adapter.kt").assert().isEqualTo("/abs/path/Adapter.kt")
        DetektPurityConfig.normalizeExcludePattern("C:/proj/adapter/**").assert().isEqualTo("C:/proj/adapter/**")
        DetektPurityConfig.normalizeExcludePattern("glob:**/adapter/**").assert().isEqualTo("glob:**/adapter/**")
        DetektPurityConfig.normalizeExcludePattern("glob:./sample/adapter/").assert()
            .isEqualTo("glob:**/sample/adapter/**")

        val inspected = DetektPurityConfig.inspectUserPurityRules(
            """
            style:
              ForbiddenMethodCall:
                active: true
                methods:
                  - value: 'kotlin.io.println'
              ForbiddenImport:
                active: true
                excludes:
                  - '**/other/**'
            """.trimIndent(),
        )
        inspected.disabledRules.assert().isEmpty()
        inspected.overriddenTargetRules.assert().containsExactly(DetektPurityConfig.FORBIDDEN_METHOD_CALL)
        inspected.overriddenExcludeRules.assert().containsExactly(DetektPurityConfig.FORBIDDEN_IMPORT)

        // Template returned verbatim when excludes are empty or only duplicate generated sources.
        val sampleTemplate = "ForbiddenMethodCall:\n      - '**/build/generated/**'\n" +
            "ForbiddenImport:\n      - '**/build/generated/**'\n"
        DetektPurityConfig.renderConfig(sampleTemplate, emptyList()).assert().isEqualTo(sampleTemplate)
        DetektPurityConfig.renderConfig(sampleTemplate, listOf("build/generated/**", "glob:**/build/generated/**"))
            .assert().isEqualTo(sampleTemplate)

        assertThrows<IllegalArgumentException> { DetektPurityConfig.normalizeExcludePattern("") }
        assertThrows<IllegalArgumentException> { DetektPurityConfig.normalizeExcludePattern("   ") }
        assertThrows<IllegalArgumentException> { DetektPurityConfig.normalizeExcludePattern("./") }
        assertThrows<IllegalArgumentException> { DetektPurityConfig.normalizeExcludePattern("**/a\n**/b") }
        assertThrows<IllegalArgumentException> { DetektPurityConfig.normalizeExcludePattern("**/a\r**/b") }
        assertThrows<IllegalArgumentException> { DetektPurityConfig.normalizeExcludePattern("regex:.*Adapter\\.kt") }
        assertThrows<IllegalArgumentException> { DetektPurityConfig.normalizeExcludePattern("glob:   ") }
        assertThrows<IllegalArgumentException> { DetektPurityConfig.normalizeExcludePattern("**/[unclosed") }
        assertThrows<IllegalStateException> {
            DetektPurityConfig.renderConfig(
                "ForbiddenMethodCall:\n      - '**/build/generated/**'\n",
                listOf("**/adapter/**"),
            )
        }

        // validateExcludeReach rejects patterns matching an ancestor directory or whole source root.
        val root = File(directory, "infra/shop/src/main/kotlin").apply { mkdirs() }
        DetektPurityConfig.validateExcludeReach(emptyList(), listOf(root))
        DetektPurityConfig.validateExcludeReach(listOf("sample/infra/"), listOf(root))
        assertThrows<GradleException> { DetektPurityConfig.validateExcludeReach(listOf("infra/"), listOf(root)) }
        assertThrows<GradleException> { DetektPurityConfig.validateExcludeReach(listOf("**/*.kt"), listOf(root)) }
    }

    @Test
    fun `inspectUserPurityRules handles inline maps, quoted keys, anchors, and aliases and ValidatePurityExcludes guards symlinks`() {
        val inlineYaml = """
            style:
              ForbiddenImport: { active: true, imports: [{ value: 'java.util.logging.*' }] }
              'ForbiddenMethodCall': { "active": false, 'methods': [], 'excludes': ['**/a/**'] }
        """.trimIndent()
        val inlineOverrides = DetektPurityConfig.inspectUserPurityRules(inlineYaml)
        inlineOverrides.disabledRules.assert().containsExactly(DetektPurityConfig.FORBIDDEN_METHOD_CALL)
        inlineOverrides.overriddenTargetRules.assert()
            .containsExactlyInAnyOrder(DetektPurityConfig.FORBIDDEN_IMPORT, DetektPurityConfig.FORBIDDEN_METHOD_CALL)
        inlineOverrides.overriddenExcludeRules.assert().containsExactly(DetektPurityConfig.FORBIDDEN_METHOD_CALL)

        val quotedAndAnchored = """
            style:
              "ForbiddenImport": &shared # inline comment
                "imports":
                  - value: 'java.util.logging.*'
              ForbiddenMethodCall: *shared
        """.trimIndent()
        DetektPurityConfig.inspectUserPurityRules(quotedAndAnchored).overriddenTargetRules.assert()
            .containsExactlyInAnyOrder(DetektPurityConfig.FORBIDDEN_IMPORT, DetektPurityConfig.FORBIDDEN_METHOD_CALL)

        // ValidatePurityExcludes probes unresolved symlink paths so a symlinked `infra` root is refused too (#11543).
        val realRoot = File(directory, "real-mod/src/main/kotlin").apply { mkdirs() }
        val linkParent = File(directory, "linked").apply { mkdirs() }
        val linkPath = File(linkParent, "infra").toPath()
        val symlink = Files.createSymbolicLink(linkPath, realRoot.parentFile.parentFile.toPath())
        val linkedSrcRoot = File(symlink.toFile(), "src/main/kotlin")

        val project = domainProject("validate-action")
        project.pluginManager.apply(DetektPurity.DETEKT_PLUGIN_ID)
        val extension = project.extensions.getByType(WowExtension::class.java)
        val detektMain = project.tasks.getByName(DetektPurity.DETEKT_MAIN_TASK) as Detekt
        val generatedDir = project.layout.buildDirectory.dir(DetektPurity.GENERATED_DIRECTORY)
        val action = DetektPurity.ValidatePurityExcludes(
            extension.detektPurity,
            extension.detektPurityExcludes,
            project.files(linkedSrcRoot, generatedDir.get().asFile),
            generatedDir,
        )
        action.execute(detektMain) // empty excludes -> no-op
        extension.detektPurityExcludes.add("sample/adapter/")
        action.execute(detektMain) // narrow exclude -> passes
        extension.detektPurityExcludes.set(listOf("glob:infra/"))
        assertThrows<GradleException> { action.execute(detektMain) }
        extension.detektPurity.set(false)
        action.execute(detektMain) // disabled -> no-op
    }

    abstract class ConfigOnlyTask : DefaultTask() {
        @get:InputFiles
        abstract val config: ConfigurableFileCollection
    }

    class SetterOnlyJvmTarget {
        var jvmTarget: String? = null
    }
}
