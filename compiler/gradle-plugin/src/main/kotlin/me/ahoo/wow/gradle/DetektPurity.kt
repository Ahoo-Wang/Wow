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

import groovy.json.JsonSlurper
import me.ahoo.wow.gradle.DomainRole.FRAGMENT_DIRECTORY
import me.ahoo.wow.gradle.WowPlugin.Companion.GENERATE_FRAGMENT_TASK
import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileTreeElement
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.SourceTask
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.language.base.plugins.LifecycleBasePlugin
import java.io.File

/**
 * Automatically wires Wow's aggregate `decide`- and state-purity detekt rules (`ForbiddenMethodCall` and
 * `ForbiddenImport` for non-deterministic clock, random, default time zone, and default locale reads) into:
 *
 * - a dedicated [PURITY_TASK] (`wowDetektPurity`) task wired into `check` that runs ONLY Wow's purity YAML
 *   (`buildUponDefaultConfig = false`, `allRules = false`, `autoCorrect = false`) with type resolution, so a project's
 *   other detekt rules never unexpectedly start failing `check` (#10429); and
 * - `detektMain`, layered before the project's own `detekt { config }` files so Detekt's `CompositeConfig` lets user
 *   overrides take precedence (#9279).
 *
 * On split `me.ahoo.wow.service` modules that declare zero aggregates in their own Manifest fragment (such as a server
 * module whose aggregates live in a separate `-domain` module), [PURITY_TASK] skips automatically so server wiring and
 * background watchers are not stopped; single-module `me.ahoo.wow.service` projects with aggregates and all
 * `me.ahoo.wow` domain modules are checked. [WowExtension.detektPurityExcludes] injects explicit path glob exclusions
 * into both purity rules (`ForbiddenMethodCall` and `ForbiddenImport`) in the generated config so non-aggregate
 * adapters are exempted consistently across [PURITY_TASK] and `detektMain` without silencing unrelated user detekt
 * rules on `detektMain`. Setting [WowExtension.detektPurity] to `false` opts out completely.
 *
 * The plugin carries no compile or runtime dependency on Detekt: it reacts only when `io.gitlab.arturbosch.detekt` is
 * applied and accesses Detekt task/extension properties reflectively (preferring Detekt's `jvmTarget` convention
 * property when present and falling back to public `setJvmTarget`). Both
 * [PURITY_TASK] and `detektMain` exclude `<buildDir>/generated` (such as KSP-generated `*Model.kt` and
 * `*StateProperties.kt`) from their [SourceTask] inputs so generated sources are never scanned (#9545).
 */
internal object DetektPurity {
    const val DETEKT_PLUGIN_ID = "io.gitlab.arturbosch.detekt"
    const val DETEKT_EXTENSION = "detekt"
    const val DETEKT_MAIN_TASK = "detektMain"
    const val PURITY_TASK = "wowDetektPurity"
    const val WRITE_CONFIG_TASK = "writeWowDetektPurityConfig"
    const val WRITE_MAIN_CONFIG_TASK = "writeWowDetektMainPurityConfig"
    const val RESOURCE_PATH = "/META-INF/wow/detekt-purity.yml"
    const val OUTPUT_FILE = "wow/detekt-purity.yml"
    const val MAIN_OUTPUT_FILE = "wow/detekt-main-purity.yml"
    const val REPORTS_DIR = "reports/detekt/wow-purity"
    const val GENERATED_DIRECTORY = "generated"
    const val GENERATED_SOURCES_PATTERN = "**/build/generated/**"
    private const val DETEKT_TASK_CLASS = "io.gitlab.arturbosch.detekt.Detekt"

    private val bundledYaml: String by lazy {
        DetektPurity::class.java.getResourceAsStream(RESOURCE_PATH)!!.bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }
    }

    /**
     * Sets [WowExtension.detektPurity] convention to `true` and [WowExtension.detektPurityExcludes] to empty,
     * attaches Wow's purity rules to `detektMain`, and registers [PURITY_TASK] wired into `check` whenever the
     * Detekt plugin is applied to [project].
     */
    fun register(project: Project, extension: WowExtension, service: Boolean) {
        extension.detektPurity.convention(true)
        extension.detektPurityExcludes.convention(emptySet())
        project.pluginManager.withPlugin(DETEKT_PLUGIN_ID) {
            configure(project, extension, service)
        }
    }

    private fun configure(project: Project, extension: WowExtension, service: Boolean) {
        val writeConfig = project.tasks.register(WRITE_CONFIG_TASK, WriteDetektPurityConfig::class.java) { task ->
            task.description = "Writes Wow's bundled aggregate decide-purity detekt configuration."
            task.content.convention(bundledYaml)
            task.excludes.set(extension.detektPurityExcludes)
            task.outputFile.set(project.layout.buildDirectory.file(OUTPUT_FILE))
        }
        val extensionConfig = project.extensions.findByName(DETEKT_EXTENSION)?.let(::configOf)
        val enabledFiles: FileCollection = project.files(writeConfig.flatMap { it.outputFile })
        val emptyFiles: FileCollection = project.files()
        val purityFiles: Provider<FileCollection> = extension.detektPurity.map { enabled ->
            if (enabled) enabledFiles else emptyFiles
        }
        val mainPurityFiles: Provider<FileCollection> = if (extensionConfig != null) {
            val writeMainConfig = project.tasks.register(
                WRITE_MAIN_CONFIG_TASK,
                WriteDetektPurityConfig::class.java,
            ) { task ->
                task.description = "Writes Wow's aggregate decide-purity detekt configuration for detektMain."
                task.content.convention(bundledYaml)
                task.excludes.set(extension.detektPurityExcludes)
                task.userConfig.from(extensionConfig)
                task.outputFile.set(project.layout.buildDirectory.file(MAIN_OUTPUT_FILE))
            }
            val emptyFilesProvider: Provider<FileCollection> = project.provider { emptyFiles }
            val mainEnabledFiles: FileCollection = project.files(writeMainConfig.flatMap { it.outputFile })
            val activeMainFiles: Provider<FileCollection> = extension.detektPurityExcludes.map { excludes ->
                if (excludes.isEmpty()) enabledFiles else mainEnabledFiles
            }
            extension.detektPurity.flatMap { enabled ->
                if (enabled) activeMainFiles else emptyFilesProvider
            }
        } else {
            purityFiles
        }
        val generatedDir = project.layout.buildDirectory.dir(GENERATED_DIRECTORY)
        val mainSourceRoots = mainSourceDirectoriesOf(project)
        project.tasks.configureEach { task ->
            if (task.name == DETEKT_MAIN_TASK) {
                attach(
                    task = task,
                    purityFiles = mainPurityFiles,
                    extensionConfig = extensionConfig,
                    generatedDir = generatedDir,
                    detektPurity = extension.detektPurity,
                    detektPurityExcludes = extension.detektPurityExcludes,
                    sourceRoots = mainSourceRoots,
                )
            }
        }
        registerPurityTask(project, extension, service, purityFiles, generatedDir, mainSourceRoots)
    }

    private fun mainSourceDirectoriesOf(project: Project): FileCollection {
        val main = project.extensions.getByType(SourceSetContainer::class.java)
            .getByName(SourceSet.MAIN_SOURCE_SET_NAME)
        return (main.extensions.findByName("kotlin") as? SourceDirectorySet)?.sourceDirectories
            ?: main.allJava.sourceDirectories
    }

    private fun registerPurityTask(
        project: Project,
        extension: WowExtension,
        service: Boolean,
        purityFiles: Provider<FileCollection>,
        generatedDir: Provider<Directory>,
        mainSourceRoots: FileCollection,
    ) {
        val taskClass = detektTaskClass(project)
        val main = project.extensions.getByType(SourceSetContainer::class.java)
            .getByName(SourceSet.MAIN_SOURCE_SET_NAME)
        val java = project.extensions.getByType(JavaPluginExtension::class.java)
        val toolchains = project.extensions.getByType(JavaToolchainService::class.java)
        val fragmentDir = project.layout.buildDirectory.dir(FRAGMENT_DIRECTORY)
        val mainSources = main.allSource.matching { it.include("**/*.kt", "**/*.kts") }
        val jvmTarget = detektJvmTargetOf(project, java)
        val jdkHome = detektJdkHomeOf(project, java, toolchains)
        val reportsDir = project.layout.buildDirectory.dir(REPORTS_DIR).map { it.asFile }

        val purityTask = project.tasks.register(PURITY_TASK, taskClass) { task ->
            task.group = LifecycleBasePlugin.VERIFICATION_GROUP
            task.description = "Checks aggregate decide and state purity using Wow's bundled detekt rules."
            setDetektBoolean(task, "setBuildUponDefaultConfig", false)
            setDetektBoolean(task, "setAllRules", false)
            setDetektBoolean(task, "setAutoCorrect", false)
            invokeGetter<ConfigurableFileCollection>(task, "getConfig").setFrom(purityFiles)
            val detektClasspath = invokeGetter<ConfigurableFileCollection>(task, "getDetektClasspath")
            invokeGetter<ConfigurableFileCollection>(task, "getClasspath")
                .setFrom(purityClasspath(main.compileClasspath, detektClasspath))
            applyJvmTarget(task, jvmTarget)
            invokeGetter<DirectoryProperty>(task, "getJdkHome").convention(jdkHome)
            invokeGetter<Property<File>>(task, "getReportsDir").set(reportsDir)
            task.setSource(mainSources)
            excludeGeneratedSources(task, generatedDir)
            task.doFirst(
                ValidatePurityExcludes(
                    extension.detektPurity,
                    extension.detektPurityExcludes,
                    mainSourceRoots,
                    generatedDir,
                ),
            )
            if (service) {
                task.dependsOn(GENERATE_FRAGMENT_TASK)
            }
            task.onlyIf(PurityEnabledSpec(extension.detektPurity, service, fragmentDir))
        }
        project.tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) { check ->
            check.dependsOn(purityTask)
        }
    }

    /** Loads `io.gitlab.arturbosch.detekt.Detekt` from the applied Detekt plugin's class loader. */
    @Suppress("UNCHECKED_CAST")
    private fun detektTaskClass(project: Project): Class<out SourceTask> {
        val plugin = project.plugins.getPlugin(DETEKT_PLUGIN_ID)
        return Class.forName(DETEKT_TASK_CLASS, false, plugin.javaClass.classLoader) as Class<out SourceTask>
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
        detektPurityExcludes: Provider<Set<String>>? = null,
        sourceRoots: FileCollection? = null,
    ) {
        val taskConfig = configOf(task) ?: return
        if (extensionConfig != null) {
            taskConfig.setFrom(purityFiles, extensionConfig)
            if (detektPurity != null) {
                task.doFirst(WarnDisabledPurityRules(detektPurity, extensionConfig, detektPurityExcludes))
            }
        } else {
            taskConfig.from(purityFiles)
        }
        if (detektPurity != null && detektPurityExcludes != null && sourceRoots != null) {
            task.doFirst(ValidatePurityExcludes(detektPurity, detektPurityExcludes, sourceRoots, generatedDir))
        }
        if (task is SourceTask) {
            excludeGeneratedSources(task, generatedDir)
        }
    }

    /**
     * Returns whether any JSON fragment file under [fragmentDir] declares at least one aggregate in its `contexts`
     * array. Split `me.ahoo.wow.service` modules with no aggregates of their own return `false`.
     */
    internal fun hasOwnAggregates(fragmentDir: File): Boolean {
        if (!fragmentDir.isDirectory) return false
        return fragmentDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("json", ignoreCase = true) }
            .any(::fragmentHasAggregates)
    }

    private fun fragmentHasAggregates(file: File): Boolean {
        val root = runCatching { JsonSlurper().parse(file) }.getOrNull() as? Map<*, *> ?: return false
        val contexts = root["contexts"] as? Collection<*> ?: return false
        return contexts.any { context ->
            val aggregates = (context as? Map<*, *>)?.get("aggregates") as? Collection<*>
            aggregates != null && aggregates.isNotEmpty()
        }
    }

    /**
     * Configuration-cache safe `onlyIf` predicate for [PURITY_TASK]: disabled when [detektPurity] is `false`, and
     * skipped on split `me.ahoo.wow.service` modules whose own Manifest fragment declares zero aggregates.
     */
    internal class PurityEnabledSpec(
        private val detektPurity: Provider<Boolean>,
        private val service: Boolean,
        private val fragmentDir: Provider<Directory>,
    ) : Spec<Task> {
        override fun isSatisfiedBy(task: Task): Boolean {
            if (!detektPurity.getOrElse(true)) return false
            if (!service) return true
            return hasOwnAggregates(fragmentDir.get().asFile)
        }
    }

    /**
     * Returns any Wow decide-purity rule (`ForbiddenMethodCall`, `ForbiddenImport`) explicitly set `active: false` in
     * a Detekt YAML file (#9833).
     */
    internal fun disabledPurityRules(yaml: String): Set<String> =
        DetektPurityConfig.inspectUserPurityRules(yaml).disabledRules

    /**
     * Configuration-cache safe action warning when a user detekt config disables Wow's purity rules (#9833) or
     * overrides a purity rule's `excludes:` while [detektPurityExcludes] is non-empty (#11543).
     */
    internal class WarnDisabledPurityRules(
        private val detektPurity: Provider<Boolean>,
        private val userConfig: ConfigurableFileCollection,
        private val detektPurityExcludes: Provider<Set<String>>? = null,
    ) : Action<Task> {
        override fun execute(task: Task) {
            if (!detektPurity.getOrElse(true)) return
            val hasExcludes = detektPurityExcludes?.getOrElse(emptySet())?.isNotEmpty() == true
            userConfig.files.filter { it.isFile }.forEach { file ->
                val overrides = DetektPurityConfig.inspectUserPurityRules(file.readText(Charsets.UTF_8))
                if (overrides.disabledRules.isNotEmpty()) {
                    task.logger.warn(
                        "Wow decide-purity detekt rules {} are set active: false in {}; re-enable them to keep " +
                            "aggregate decide-purity checks active, or set wow { detektPurity = false } to opt out.",
                        overrides.disabledRules.joinToString(),
                        file.path,
                    )
                }
                val shadowedExcludes = overrides.overriddenExcludeRules -
                    overrides.overriddenTargetRules -
                    overrides.disabledRules
                if (hasExcludes && shadowedExcludes.isNotEmpty()) {
                    task.logger.warn(
                        "User detekt config {} defines excludes: for {}, which overrides wow.detektPurityExcludes on " +
                            "detektMain; repeat excluded paths there if needed on detektMain.",
                        file.path,
                        shadowedExcludes.joinToString(),
                    )
                }
            }
        }
    }

    /**
     * Configuration-cache safe action verifying that no pattern in [detektPurityExcludes] matches an entire non-generated
     * main source root on this checkout (#11543).
     */
    internal class ValidatePurityExcludes(
        private val detektPurity: Provider<Boolean>,
        private val detektPurityExcludes: Provider<Set<String>>,
        private val sourceRoots: FileCollection,
        private val generatedDir: Provider<Directory>,
    ) : Action<Task> {
        override fun execute(task: Task) {
            if (!detektPurity.getOrElse(true)) return
            val patterns = detektPurityExcludes.getOrElse(emptySet())
            if (patterns.isEmpty()) return
            val generatedPath = generatedDir.get().asFile.canonicalFile.toPath()
            val nonGenerated = sourceRoots.files
                .map { it.canonicalFile }
                .filterNot { it.toPath().startsWith(generatedPath) }
            val existing = nonGenerated.filter { it.isDirectory }
            DetektPurityConfig.validateExcludeReach(patterns, existing.ifEmpty { nonGenerated })
        }
    }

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
     * Builds the type-resolution classpath for [PURITY_TASK]. Detekt embeds its own Kotlin compiler (e.g. Kotlin 2.0
     * in Detekt 1.23.x), which rejects Kotlin metadata from a newer `kotlin-stdlib` jar (e.g. 2.4.x) and would
     * silently skip stdlib extensions such as `Collection.random()` and `Collection.shuffled()`. Prepending the
     * `kotlin-stdlib` jars from [detektClasspath] ahead of [compileClasspath] lets Detekt resolve stdlib extensions
     * cleanly while keeping the project's newer stdlib behind it so APIs added after Detekt's embedded Kotlin version
     * (such as `kotlin.time.Clock.System.now()`) still resolve.
     */
    internal fun purityClasspath(
        compileClasspath: FileCollection,
        detektClasspath: FileCollection,
    ): FileCollection {
        val detektStdlib = detektClasspath.filter(KotlinStdlibJarSpec)
        return detektStdlib.plus(compileClasspath)
    }

    /** Configuration-cache safe [Spec] matching `kotlin-stdlib*.jar` files. */
    internal object KotlinStdlibJarSpec : Spec<File> {
        override fun isSatisfiedBy(file: File): Boolean =
            file.name.startsWith("kotlin-stdlib") && file.name.endsWith(".jar")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> invokeGetter(target: Any, getterName: String): T =
        target.javaClass.getMethod(getterName).invoke(target) as T

    internal fun applyJvmTarget(task: Any, jvmTarget: Provider<String>) {
        val propGetter = task.javaClass.methods.firstOrNull {
            it.name.startsWith("getJvmTargetProp") && it.parameterCount == 0
        }
        if (propGetter != null) {
            @Suppress("UNCHECKED_CAST")
            (propGetter.invoke(task) as Property<String>).convention(jvmTarget)
        } else {
            task.javaClass.getMethod("setJvmTarget", String::class.java).invoke(task, jvmTarget.get())
        }
    }

    private fun setDetektBoolean(target: Any, setterName: String, value: Boolean) {
        target.javaClass.getMethod(setterName, Boolean::class.javaPrimitiveType).invoke(target, value)
    }

    /**
     * Resolves the lazy `jvmTarget` convention for [PURITY_TASK], preferring `compileKotlin`'s `compilerOptions`
     * target over the Java toolchain / `targetCompatibility` and capping at [MAX_DETEKT_JVM_TARGET] so modules
     * compiling with a newer toolchain (e.g. JDK 25) do not exceed Detekt's embedded Kotlin compiler ceiling.
     */
    internal fun detektJvmTargetOf(project: Project, java: JavaPluginExtension): Provider<String> {
        val kotlinTarget = project.tasks.named(COMPILE_KOTLIN_TASK).flatMap(::kotlinJvmTargetOf)
        val javaTarget = java.toolchain.languageVersion
            .map { it.asInt().toString() }
            .orElse(project.provider { java.targetCompatibility.majorVersion })
        return kotlinTarget.orElse(javaTarget).map(::capDetektJvmTarget)
    }

    private fun kotlinJvmTargetOf(compileTask: Task): Provider<String> {
        val options = compileTask.javaClass.getMethod("getCompilerOptions").invoke(compileTask)

        @Suppress("UNCHECKED_CAST")
        val jvmTarget = options.javaClass.getMethod("getJvmTarget").invoke(options) as Property<Any>
        return jvmTarget.map { target -> target.javaClass.getMethod("getTarget").invoke(target) as String }
    }

    /**
     * Resolves the lazy `jdkHome` convention for [PURITY_TASK]: uses the project's Java toolchain when its major
     * version is within [MAX_DETEKT_JVM_TARGET], and falls back to the Gradle daemon's JDK (`java.home`) when the
     * module targets a newer toolchain (e.g. JDK 25) whose class files Detekt's embedded Kotlin compiler cannot read.
     */
    internal fun detektJdkHomeOf(
        project: Project,
        java: JavaPluginExtension,
        toolchains: JavaToolchainService,
    ): Provider<Directory> {
        val daemonJdk = project.layout.dir(project.providers.systemProperty("java.home").map(::File))
        val toolchainJdk = toolchains.launcherFor(java.toolchain).map { it.metadata.installationPath }
        return java.toolchain.languageVersion.flatMap { version ->
            if (version.asInt() > MAX_DETEKT_JVM_TARGET) daemonJdk else toolchainJdk
        }.orElse(toolchainJdk)
    }

    internal fun capDetektJvmTarget(raw: String): String {
        val parsed = raw.substringAfter('.').toInt()
        val capped = parsed.coerceAtMost(MAX_DETEKT_JVM_TARGET)
        return if (capped <= LEGACY_JAVA_VERSION) "1.$capped" else capped.toString()
    }

    private const val COMPILE_KOTLIN_TASK = "compileKotlin"
    private const val LEGACY_JAVA_VERSION = 8
    internal const val MAX_DETEKT_JVM_TARGET = 22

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

    /** Writes the bundled `detekt-purity.yml` (with any [excludes]) to [outputFile] on demand; configuration-cache compatible. */
    @CacheableTask
    internal abstract class WriteDetektPurityConfig : DefaultTask() {
        @get:Input
        abstract val content: Property<String>

        @get:Input
        abstract val excludes: SetProperty<String>

        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val userConfig: ConfigurableFileCollection

        @get:OutputFile
        abstract val outputFile: RegularFileProperty

        @TaskAction
        fun write() {
            val skipRules = userConfig.files
                .filter { it.isFile }
                .flatMapTo(LinkedHashSet()) { file ->
                    DetektPurityConfig.inspectUserPurityRules(file.readText(Charsets.UTF_8)).overriddenTargetRules
                }
            val file = outputFile.get().asFile
            file.parentFile.mkdirs()
            file.writeText(
                DetektPurityConfig.renderConfig(content.get(), excludes.get(), skipRules),
                Charsets.UTF_8,
            )
        }
    }
}
