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

import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileTreeElement
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.SourceTask
import org.gradle.api.tasks.TaskAction

/**
 * Automatically wires Wow's aggregate `decide`-purity detekt rules (`ForbiddenMethodCall` and `ForbiddenImport` for
 * non-deterministic clock and random reads) into `detektMain` when the Detekt Gradle plugin
 * (`io.gitlab.arturbosch.detekt`) is applied to a module built with `me.ahoo.wow` or `me.ahoo.wow.service` (#9279).
 *
 * The plugin carries no compile or runtime dependency on Detekt: it reacts only when `io.gitlab.arturbosch.detekt` is
 * applied and accesses `DetektExtension.getConfig()` and `Detekt.getConfig()` through their public Gradle
 * [ConfigurableFileCollection] signatures. Wow's purity YAML is layered before the project's own `detekt { config }`
 * files so Detekt's `CompositeConfig` lets user overrides take precedence. Setting [WowExtension.detektPurity] to
 * `false` opts out of the purity rules completely.
 *
 * When wiring `detektMain`, the plugin also excludes `<buildDir>/generated` (such as KSP-generated `*Model.kt` and
 * `*StateProperties.kt` under `build/generated/ksp/main/kotlin`) from the task's [SourceTask] inputs so project rules
 * like `detekt-formatting` never scan generated sources (#9545).
 */
internal object DetektPurity {
    const val DETEKT_PLUGIN_ID = "io.gitlab.arturbosch.detekt"
    const val DETEKT_EXTENSION = "detekt"
    const val DETEKT_MAIN_TASK = "detektMain"
    const val WRITE_CONFIG_TASK = "writeWowDetektPurityConfig"
    const val RESOURCE_PATH = "/META-INF/wow/detekt-purity.yml"
    const val OUTPUT_FILE = "wow/detekt-purity.yml"
    const val GENERATED_DIRECTORY = "generated"
    const val GENERATED_SOURCES_PATTERN = "**/build/generated/**"

    private val bundledYaml: String by lazy {
        DetektPurity::class.java.getResourceAsStream(RESOURCE_PATH)!!.bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }
    }

    /**
     * Sets [WowExtension.detektPurity] convention to `true` and attaches Wow's purity rules to `detektMain` whenever
     * the Detekt plugin is applied to [project].
     */
    fun register(project: Project, extension: WowExtension) {
        extension.detektPurity.convention(true)
        project.pluginManager.withPlugin(DETEKT_PLUGIN_ID) {
            configure(project, extension)
        }
    }

    private fun configure(project: Project, extension: WowExtension) {
        val writeConfig = project.tasks.register(WRITE_CONFIG_TASK, WriteDetektPurityConfig::class.java) { task ->
            task.description = "Writes Wow's bundled aggregate decide-purity detekt configuration."
            task.content.convention(bundledYaml)
            task.outputFile.set(project.layout.buildDirectory.file(OUTPUT_FILE))
        }
        val enabledFiles: FileCollection = project.files(writeConfig.flatMap { it.outputFile })
        val emptyFiles: FileCollection = project.files()
        val purityFiles: Provider<FileCollection> = extension.detektPurity.map { enabled ->
            if (enabled) enabledFiles else emptyFiles
        }
        val extensionConfig = project.extensions.findByName(DETEKT_EXTENSION)?.let(::configOf)
        val generatedDir = project.layout.buildDirectory.dir(GENERATED_DIRECTORY)
        project.tasks.configureEach { task ->
            if (task.name == DETEKT_MAIN_TASK) {
                attach(task, purityFiles, extensionConfig, generatedDir, extension.detektPurity)
            }
        }
    }

    /**
     * Attaches [purityFiles] before [extensionConfig] on [task]'s `config` [ConfigurableFileCollection], preserving
     * the extension's own config files while letting user rules override Wow's purity defaults in Detekt's
     * `CompositeConfig`. Also excludes generated sources under [generatedDir] when [task] is a [SourceTask], and
     * warns at execution time when a user config explicitly disables `ForbiddenMethodCall` or `ForbiddenImport` while
     * [detektPurity] is enabled (#9833).
     */
    internal fun attach(
        task: Task,
        purityFiles: Provider<FileCollection>,
        extensionConfig: ConfigurableFileCollection?,
        generatedDir: Provider<Directory>,
        detektPurity: Provider<Boolean>? = null,
    ) {
        val taskConfig = configOf(task) ?: return
        if (extensionConfig != null) {
            taskConfig.setFrom(purityFiles, extensionConfig)
            if (detektPurity != null) {
                task.doFirst(WarnDisabledPurityRules(detektPurity, extensionConfig))
            }
        } else {
            taskConfig.from(purityFiles)
        }
        if (task is SourceTask) {
            excludeGeneratedSources(task, generatedDir)
        }
    }

    /**
     * Returns any Wow decide-purity rule (`ForbiddenMethodCall`, `ForbiddenImport`) explicitly set `active: false` in
     * a Detekt YAML file (#9833).
     */
    internal fun disabledPurityRules(yaml: String): Set<String> {
        val disabled = LinkedHashSet<String>()
        var currentRule: String? = null
        var ruleIndent = -1
        for (rawLine in yaml.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = rawLine.takeWhile { it == ' ' || it == '\t' }.length
            if (currentRule != null && indent <= ruleIndent) {
                currentRule = null
                ruleIndent = -1
            }
            val ruleMatch = PURITY_RULE_HEADER.matchEntire(rawLine)
            if (ruleMatch != null) {
                currentRule = ruleMatch.groupValues[2]
                ruleIndent = ruleMatch.groupValues[1].length
            } else if (currentRule != null && ACTIVE_FALSE.matches(rawLine)) {
                disabled += currentRule
            }
        }
        return disabled
    }

    /** Configuration-cache safe action warning when a user detekt config disables Wow's purity rules (#9833). */
    internal class WarnDisabledPurityRules(
        private val detektPurity: Provider<Boolean>,
        private val userConfig: ConfigurableFileCollection,
    ) : Action<Task> {
        override fun execute(task: Task) {
            if (!detektPurity.getOrElse(true)) return
            userConfig.files.filter { it.isFile }.forEach { file ->
                val disabled = disabledPurityRules(file.readText(Charsets.UTF_8))
                if (disabled.isNotEmpty()) {
                    task.logger.warn(
                        "Wow decide-purity detekt rules {} are set active: false in {}; re-enable them to keep " +
                            "aggregate decide-purity checks active, or set wow { detektPurity = false } to opt out.",
                        disabled.joinToString(),
                        file.path,
                    )
                }
            }
        }
    }

    private val PURITY_RULE_HEADER = Regex("""^(\s*)(ForbiddenMethodCall|ForbiddenImport)\s*:\s*(?:#.*)?$""")
    private val ACTIVE_FALSE = Regex("""^\s*active\s*:\s*false\b(?:\s*#.*)?$""")

    /**
     * Additively excludes generated sources under [generatedDir] from [task] without overwriting user-defined
     * exclusions. Adds both the relative pattern [GENERATED_SOURCES_PATTERN] and [GeneratedDirectorySpec] because
     * KSP registers `build/generated/ksp/main/kotlin` directly as a source root, where a `FileTreeElement`'s relative
     * path starts at the Kotlin package rather than `build/generated/`.
     */
    internal fun excludeGeneratedSources(task: SourceTask, generatedDir: Provider<Directory>) {
        task.exclude(GENERATED_SOURCES_PATTERN)
        task.exclude(GeneratedDirectorySpec(generatedDir))
    }

    /** Returns `getConfig()` of a Detekt extension or task as a [ConfigurableFileCollection], or `null` if absent. */
    internal fun configOf(target: Any): ConfigurableFileCollection? {
        val getter = target.javaClass.methods.firstOrNull { it.name == "getConfig" && it.parameterCount == 0 }
            ?: return null
        return getter.invoke(target) as? ConfigurableFileCollection
    }

    /**
     * Configuration-cache safe [Spec] matching any [FileTreeElement] located under [generatedDir]. Captures only the
     * lazy [Provider] of `<buildDir>/generated`, never a [Project] or [Task].
     */
    internal class GeneratedDirectorySpec(
        private val generatedDir: Provider<Directory>,
    ) : Spec<FileTreeElement> {
        override fun isSatisfiedBy(element: FileTreeElement): Boolean {
            val generatedPath = generatedDir.get().asFile.canonicalFile.toPath()
            return element.file.canonicalFile.toPath().startsWith(generatedPath)
        }
    }

    /** Writes the bundled `detekt-purity.yml` to [outputFile] on demand; configuration-cache compatible. */
    @CacheableTask
    internal abstract class WriteDetektPurityConfig : DefaultTask() {
        @get:Input
        abstract val content: Property<String>

        @get:OutputFile
        abstract val outputFile: RegularFileProperty

        @TaskAction
        fun write() {
            val file = outputFile.get().asFile
            file.parentFile.mkdirs()
            file.writeText(content.get(), Charsets.UTF_8)
        }
    }
}
