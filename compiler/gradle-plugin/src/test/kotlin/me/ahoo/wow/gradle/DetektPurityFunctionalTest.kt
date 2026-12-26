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
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * End-to-end Gradle TestKit verification for automatic aggregate `decide`-purity detekt rules (#9279, #9545):
 * - detects clock (`Instant.now()`) and random (`kotlin.random.Random`) reads in domain sources via `detektMain`;
 * - excludes `<buildDir>/generated` (KSP-generated and extra generated Kotlin sources) from `detektMain` so strict
 *   formatting/style rules and purity checks never fire on generated files while preserving user exclusions;
 * - passes on pure domain code and suppressed non-aggregate adapters (`@ServiceRoute`) and reuses the configuration
 *   cache;
 * - respects `wow { detektPurity = false }` opt-out;
 * - lets the project's own `detekt { config }` override individual rules without conflict.
 */
class DetektPurityFunctionalTest {
    @TempDir
    lateinit var projectDir: File

    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }

    private fun write(path: String, content: String) {
        File(projectDir, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent() + "\n")
    }

    private fun detektPluginClasspath(): List<File> =
        requireNotNull(System.getProperty("wow-test.fixture.detektPluginClasspath")) {
            "System property wow-test.fixture.detektPluginClasspath is not set."
        }.split(File.pathSeparator).filter(String::isNotBlank).map(::File)

    private fun runner(vararg tasks: String): GradleRunner {
        val base = GradleRunner.create().withPluginClasspath()
        return base
            .withProjectDir(projectDir)
            .withPluginClasspath(base.pluginClasspath + detektPluginClasspath())
            .withArguments(*tasks, "--offline", "--stacktrace")
            .forwardOutput()
    }

    private fun writeBuild(extra: String = "") {
        val daemonJdk = File(
            requireNotNull(System.getProperty("wow-test.jdk.daemon")) {
                "System property wow-test.jdk.daemon is not set."
            },
        )
        write("settings.gradle.kts", """rootProject.name = "shop"""")
        write(
            "gradle.properties",
            """
            kotlin.compiler.execution.strategy=in-process
            org.gradle.jvmargs=-Xmx1g
            org.gradle.java.home=${daemonJdk.invariantSeparatorsPath}
            """,
        )
        write(
            "build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("me.ahoo.wow")
                id("io.gitlab.arturbosch.detekt")
            }

            java {
                sourceCompatibility = JavaVersion.VERSION_21
                targetCompatibility = JavaVersion.VERSION_21
            }

            kotlin {
                compilerOptions {
                    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
                }
            }

            repositories {
                ${FixtureRepositories.central}
                maven { url = uri("${System.getProperty("wow-test.fixture.repository")}") }
            }

            dependencies {
                implementation(files(${classpath("wow-test.fixture.compileClasspath")}))
                ksp(files(${classpath("wow-test.fixture.processorClasspath")}))
                wowTools(files(${classpath("wow-test.fixture.toolsClasspath")}))
            }

            $extra
            """,
        )
    }

    private fun writeDomain(imports: String = "", body: String) {
        write(
            "src/main/kotlin/sample/Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate
            $imports

            @BoundedContext(name = "shop")
            object ShopContext

            @CreateAggregate
            data class AddItem(val productId: String)

            data class ItemAdded(val productId: String)

            @AggregateRoot
            class Cart(val id: String) {
                var productId: String? = null

                fun onCommand(command: AddItem): ItemAdded = ItemAdded(command.productId)

                fun onSourcing(event: ItemAdded) {
                    $body
                }
            }
            """,
        )
    }

    @Test
    @Suppress("LongMethod") // End-to-end TestKit lifecycle for #9279.
    fun `detektMain should enforce decide-purity rules automatically, support opt-out, and respect user overrides`() {
        writeBuild()

        // 1. Clock read in domain state fails detektMain automatically without any manual detekt.yml.
        writeDomain(
            imports = "import java.time.Instant",
            body = """
                productId = event.productId + Instant.now().toEpochMilli()
            """.trimIndent(),
        )
        val clockFailure = runner("detektMain").buildAndFail()
        clockFailure.task(":${DetektPurity.WRITE_CONFIG_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        clockFailure.output.assert().contains(
            "ForbiddenMethodCall",
            "Aggregate decide and state logic must not read a clock directly",
            "@ServiceRoute",
            "@Suppress(\"ForbiddenMethodCall\")",
        )

        // 2. Random import in domain state also fails detektMain via ForbiddenImport.
        writeDomain(
            imports = "import kotlin.random.Random",
            body = """
                productId = event.productId + Random.nextInt()
            """.trimIndent(),
        )
        val randomFailure = runner("detektMain").buildAndFail()
        randomFailure.output.assert().contains(
            "ForbiddenImport",
            "Aggregate decide and state logic must not import a random source directly",
            "@ServiceRoute",
            "@file:Suppress(\"ForbiddenImport\")",
        )

        // 3. Pure domain state passes detektMain and reuses the configuration cache.
        writeDomain(body = "productId = event.productId")
        val pureFirst = runner("detektMain", "--configuration-cache").build()
        pureFirst.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        val pureSecond = runner("detektMain", "--configuration-cache").build()
        pureSecond.output.assert().contains("Configuration cache entry reused")

        // 4. Opting out via `wow { detektPurity = false }` disables Wow's purity rules cleanly.
        write(
            "config/empty-detekt.yml",
            """
            style:
              MaxLineLength:
                active: false
            """,
        )
        writeBuild(
            extra = """
            wow {
                detektPurity = false
            }
            extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension>("detekt") {
                config.setFrom(files("config/empty-detekt.yml"))
            }
            """.trimIndent(),
        )
        writeDomain(
            imports = "import java.time.Instant",
            body = """
                productId = event.productId + Instant.now().toEpochMilli()
            """.trimIndent(),
        )
        val optedOut = runner("detektMain").build()
        optedOut.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        optedOut.task(":${DetektPurity.WRITE_CONFIG_TASK}").assert().isNull()

        // 5. A project's own detekt.yml overrides individual rules (disabling ForbiddenMethodCall while keeping
        //    ForbiddenImport active from Wow's bundled purity config).
        write(
            "config/detekt.yml",
            """
            style:
              ForbiddenMethodCall:
                active: false
            """,
        )
        writeBuild(
            extra = """
            extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension>("detekt") {
                config.setFrom(files("config/detekt.yml"))
            }
            """.trimIndent(),
        )
        // Instant.now() is now allowed by the user's override.
        runner("detektMain").build().task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)

        // ForbiddenImport from Wow's purity config still fires because the user config did not disable it.
        writeDomain(
            imports = "import kotlin.random.Random",
            body = """
                productId = event.productId + Random.nextInt()
            """.trimIndent(),
        )
        runner("detektMain").buildAndFail().output.assert().contains("ForbiddenImport")
    }

    @Test
    @Suppress("LongMethod") // End-to-end TestKit verification for #9545.
    fun `detektMain should exclude generated sources while keeping user excludes and real violations`() {
        write(
            "config/strict-detekt.yml",
            """
            empty-blocks:
              EmptyFunctionBlock:
                active: true
            style:
              MaxLineLength:
                active: true
                maxLineLength: 80
              WildcardImport:
                active: true
                excludeImports: []
              NewLineAtEndOfFile:
                active: true
            """,
        )
        writeBuild(
            extra = """
            abstract class WriteNoisyGenerated : org.gradle.api.DefaultTask() {
                @get:org.gradle.api.tasks.OutputDirectory
                abstract val outputDir: org.gradle.api.file.DirectoryProperty

                @org.gradle.api.tasks.TaskAction
                fun generate() {
                    val file = outputDir.file("sample/NoisyGeneratedModel.kt").get().asFile
                    file.parentFile.mkdirs()
                    file.writeText(
                        listOf(
                            "package sample",
                            "import java.time.*",
                            "import kotlin.random.Random",
                            "internal object NoisyGeneratedModel {",
                            "    fun bad(): String {",
                            "        val veryLongGeneratedValueName = Instant.now().toString() + " +
                                "LocalDate.now().toString() + Random.nextInt()",
                            "        return veryLongGeneratedValueName",
                            "    }",
                            "    fun emptyGeneratedBlock() {}",
                            "}",
                        ).joinToString("\n"),
                    )
                }
            }

            val writeNoisyGenerated = tasks.register<WriteNoisyGenerated>("writeNoisyGenerated") {
                outputDir.set(layout.buildDirectory.dir("generated/noisy/main/kotlin"))
            }
            kotlin.sourceSets["main"].kotlin.srcDir(writeNoisyGenerated.flatMap { it.outputDir })

            extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension>("detekt") {
                config.setFrom(files("config/strict-detekt.yml"))
            }
            tasks.named<io.gitlab.arturbosch.detekt.Detekt>("detektMain") {
                exclude("**/LegacyAdapter.kt")
            }
            """.trimIndent(),
        )
        writeDomain(body = "productId = event.productId")
        write(
            "src/main/kotlin/sample/InventoryImports.kt",
            """
            @file:Suppress("ForbiddenImport")

            package sample

            import java.time.LocalDate
            import kotlin.random.Random

            class InventoryImports {
                @Suppress("ForbiddenMethodCall")
                fun importTag(): String =
                    LocalDate.now().toString() + "-" + Random.nextInt()
            }
            """,
        )
        write(
            "src/main/kotlin/sample/LegacyAdapter.kt",
            """
            package sample

            import java.time.LocalDate

            class LegacyAdapter {
                fun today(): String = LocalDate.now().toString()
            }
            """,
        )

        // 1. Both KSP-generated *Model.kt files and extra build/generated/ files with strict style and purity
        //    violations produce zero findings, user excludes remain active, and configuration cache is reused.
        val cleanFirst = runner("detektMain", "--configuration-cache").build()
        cleanFirst.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        val kspGeneratedFiles = File(projectDir, "build/generated/ksp/main/kotlin")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        kspGeneratedFiles.isNotEmpty().assert().isTrue()
        File(projectDir, "build/generated/noisy/main/kotlin/sample/NoisyGeneratedModel.kt").isFile.assert().isTrue()

        val cleanSecond = runner("detektMain", "--configuration-cache").build()
        cleanSecond.output.assert().contains("Configuration cache entry reused")

        // 2. A real aggregate violation in src/main/kotlin is still caught with the refined guidance message.
        writeDomain(
            imports = "import java.time.LocalDate",
            body = """
                productId = event.productId + LocalDate.now()
            """.trimIndent(),
        )
        val violation = runner("detektMain").buildAndFail()
        violation.output.assert().contains(
            "ForbiddenMethodCall",
            "Aggregate decide and state logic must not read a clock directly",
            "@ServiceRoute",
            "@Suppress(\"ForbiddenMethodCall\")",
        )
    }

    @Test
    @Suppress("LongMethod") // End-to-end TestKit verification for #10429.
    fun `check runs wowDetektPurity for clocks, randoms, zones, and locales without firing unrelated detekt rules`() {
        // Put a strict unrelated rule (MaxLineLength = 40) in the user's detekt.yml that `wowDetektPurity` must NOT
        // enforce (only `detekt` / `detektMain` enforce user rules; `detekt` itself is disabled here so we isolate
        // `wowDetektPurity` in `check`).
        write(
            "config/user-detekt.yml",
            """
            style:
              MaxLineLength:
                active: true
                maxLineLength: 40
            """,
        )
        writeBuild(
            extra = """
            extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension>("detekt") {
                config.setFrom(files("config/user-detekt.yml"))
            }
            tasks.named("detekt") { enabled = false }
            """.trimIndent(),
        )

        // 1. ./gradlew check fails when sourcing reads LocalDate.now().
        writeDomain(
            imports = "import java.time.LocalDate",
            body = "productId = event.productId + LocalDate.now()",
        )
        val localDateFailure = runner("check").buildAndFail()
        localDateFailure.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        localDateFailure.output.assert().contains("ForbiddenMethodCall", "LocalDate.now")

        // 2. ./gradlew check catches all newly added forbidden clock, random, default-zone, and default-locale calls
        //    (including kotlin.time.Clock, kotlin.uuid.Uuid.random, and unseeded shuffle/shuffled overloads).
        writeDomain(
            imports = """
                import java.time.Clock
                import java.time.MonthDay
                import java.time.OffsetTime
                import java.time.ZoneId
                import java.time.ZoneOffset
                import java.util.Calendar
                import java.util.Collections
                import java.util.Locale
                import java.util.TimeZone
                import kotlin.uuid.ExperimentalUuidApi
                import kotlin.uuid.Uuid
            """.trimIndent(),
            body = """
                val md = MonthDay.now()
                val ot = OffsetTime.now()
                val cal = Calendar.getInstance()
                val clk = Clock.system(ZoneOffset.UTC)
                val kclk = kotlin.time.Clock.System.now()
                @OptIn(ExperimentalUuidApi::class)
                val uid = Uuid.random()
                val pick = listOf("a", "b").random()
                val shuf = listOf("a", "b").shuffled()
                val list = mutableListOf("a", "b")
                list.shuffle()
                val seq = sequenceOf("a", "b").shuffled().toList()
                Collections.shuffle(list)
                val zone = ZoneId.systemDefault()
                val tz = TimeZone.getDefault()
                val loc = Locale.getDefault()
                productId = "${'$'}{event.productId}-${'$'}md-${'$'}ot-${'$'}{cal.timeInMillis}-${'$'}clk-${'$'}kclk-${'$'}uid-${'$'}pick-${'$'}shuf-${'$'}seq-${'$'}zone-${'$'}tz-${'$'}loc"
            """.trimIndent(),
        )
        val allNewFailures = runner("check").buildAndFail()
        allNewFailures.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        allNewFailures.output.assert().contains(
            "The method `java.time.MonthDay.now` has been forbidden",
            "The method `java.time.OffsetTime.now` has been forbidden",
            "The method `java.util.Calendar.getInstance` has been forbidden",
            "The method `java.time.Clock.system` has been forbidden",
            "The method `kotlin.time.Clock.System.now` has been forbidden",
            "The method `kotlin.uuid.Uuid.Companion.random` has been forbidden",
            "The method `kotlin.collections.random` has been forbidden",
            "The method `kotlin.collections.shuffled(kotlin.collections.Iterable)` has been forbidden",
            "The method `kotlin.collections.shuffle(kotlin.collections.MutableList)` has been forbidden",
            "The method `kotlin.sequences.shuffled(kotlin.sequences.Sequence)` has been forbidden",
            "The method `java.util.Collections.shuffle(kotlin.collections.MutableList)` has been forbidden",
            "The method `java.time.ZoneId.systemDefault` has been forbidden",
            "The method `java.util.TimeZone.getDefault` has been forbidden",
            "The method `java.util.Locale.getDefault` has been forbidden",
        )

        // 3. Pure domain code — including deterministic seeded shuffled(java.util.Random(seed)), an injected
        //    kotlin.time.Clock parameter type, and long lines violating user-detekt.yml's MaxLineLength=40 — passes
        //    check and reuses the configuration cache.
        writeDomain(
            imports = """
                import java.util.Collections
                import java.util.Random
                import kotlin.time.Clock
            """.trimIndent(),
            body = """
                fun acceptInjectedClock(clock: Clock): Int = clock.hashCode()
                val deterministic = listOf("a", "b").shuffled(Random(42L)).toMutableList()
                Collections.shuffle(deterministic, Random(42L))
                val aVeryLongPureAssignmentExceedingFortyChars = event.productId + deterministic.first() + ::acceptInjectedClock.name
                productId = aVeryLongPureAssignmentExceedingFortyChars
            """.trimIndent(),
        )
        val pureFirst = runner("check", "--configuration-cache").build()
        pureFirst.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        val pureSecond = runner("check", "--configuration-cache").build()
        pureSecond.output.assert().contains("Configuration cache entry reused")

        // 4. Opting out via `wow { detektPurity = false }` skips wowDetektPurity in check.
        writeBuild(
            extra = """
            wow {
                detektPurity = false
            }
            tasks.named("detekt") { enabled = false }
            """.trimIndent(),
        )
        writeDomain(
            imports = "import java.time.LocalDate",
            body = "productId = event.productId + LocalDate.now()",
        )
        val optedOut = runner("check").build()
        optedOut.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SKIPPED)
    }

    @Test
    @Suppress("LongMethod") // End-to-end split vs single-module me.ahoo.wow.service verification for #10429.
    fun `wowDetektPurity skips split service modules with no aggregates and enforces single-module services`() {
        val daemonJdk = File(
            requireNotNull(System.getProperty("wow-test.jdk.daemon")) {
                "System property wow-test.jdk.daemon is not set."
            },
        )
        write("settings.gradle.kts", """rootProject.name = "ops-server"""")
        write(
            "gradle.properties",
            """
            kotlin.compiler.execution.strategy=in-process
            org.gradle.jvmargs=-Xmx1g
            org.gradle.java.home=${daemonJdk.invariantSeparatorsPath}
            """,
        )
        write(
            "build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("me.ahoo.wow.service")
                id("io.gitlab.arturbosch.detekt")
            }

            java {
                sourceCompatibility = JavaVersion.VERSION_21
                targetCompatibility = JavaVersion.VERSION_21
            }

            kotlin {
                compilerOptions {
                    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
                }
            }

            repositories {
                ${FixtureRepositories.central}
                maven { url = uri("${System.getProperty("wow-test.fixture.repository")}") }
            }

            dependencies {
                implementation(files(${classpath("wow-test.fixture.compileClasspath")}))
                ksp(files(${classpath("wow-test.fixture.processorClasspath")}))
                wowTools(files(${classpath("wow-test.fixture.toolsClasspath")}))
            }

            tasks.named("detekt") { enabled = false }
            tasks.named("checkWowManifest") { enabled = false }
            """,
        )

        // 1. Split server module (0 aggregates of its own) using Clock.systemUTC() skips wowDetektPurity cleanly.
        write(
            "src/main/kotlin/sample/ServerWiring.kt",
            """
            package sample

            import java.time.Clock

            class ServerWiring(val clock: Clock = Clock.systemUTC())
            """,
        )
        val splitResult = runner("check").build()
        splitResult.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SKIPPED)

        // 2. Adding an @AggregateRoot turns it into a single-module service: wowDetektPurity runs and catches LocalDate.now().
        File(projectDir, "src/main/kotlin/sample/ServerWiring.kt").delete()
        writeDomain(
            imports = "import java.time.LocalDate",
            body = "productId = event.productId + LocalDate.now()",
        )
        val singleModuleFailure = runner("check").buildAndFail()
        singleModuleFailure.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        singleModuleFailure.output.assert().contains("ForbiddenMethodCall", "LocalDate.now")
    }

    @Test
    fun `wowDetektPurity works on a module with jvmToolchain newer than Detekt without manual jvmTarget`() {
        val daemonJdk = File(
            requireNotNull(System.getProperty("wow-test.jdk.daemon")) {
                "System property wow-test.jdk.daemon is not set."
            },
        )
        val moduleJdk = System.getProperty("wow-test.jdk.module")?.let(::File)
        assumeTrue(moduleJdk != null, "The build found no newer module JDK (e.g. JDK 25) for the toolchain check")
        val moduleVersion = requireNotNull(System.getProperty("wow-test.jdk.module.version")).toInt()

        write("settings.gradle.kts", """rootProject.name = "shop-toolchain"""")
        write(
            "gradle.properties",
            """
            kotlin.compiler.execution.strategy=in-process
            org.gradle.jvmargs=-Xmx1g
            org.gradle.java.home=${daemonJdk.invariantSeparatorsPath}
            org.gradle.java.installations.auto-detect=false
            org.gradle.java.installations.auto-download=false
            org.gradle.java.installations.paths=${daemonJdk.invariantSeparatorsPath},${moduleJdk!!.invariantSeparatorsPath}
            """,
        )
        write(
            "build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("me.ahoo.wow")
                id("io.gitlab.arturbosch.detekt")
            }

            kotlin {
                jvmToolchain($moduleVersion)
            }

            repositories {
                ${FixtureRepositories.central}
                maven { url = uri("${System.getProperty("wow-test.fixture.repository")}") }
            }

            dependencies {
                implementation(files(${classpath("wow-test.fixture.compileClasspath")}))
                ksp(files(${classpath("wow-test.fixture.processorClasspath")}))
                wowTools(files(${classpath("wow-test.fixture.toolsClasspath")}))
            }

            tasks.named("detekt") { enabled = false }
            """,
        )

        // Pure domain code compiles on JDK 25 and passes wowDetektPurity in check without manual Detekt jvmTarget.
        writeDomain(body = "productId = event.productId")
        val pureResult = runner("check").build()
        pureResult.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)

        // Impure domain code fails check on wowDetektPurity.
        writeDomain(
            imports = "import java.time.LocalDate",
            body = "productId = event.productId + LocalDate.now()",
        )
        val failure = runner("check").buildAndFail()
        failure.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        failure.output.assert().contains("The method `java.time.LocalDate.now` has been forbidden")
    }

    @Test
    fun `wowDetektPurity refuses one call for every entry in detekt-purity yml`() {
        writeBuild(extra = """tasks.named("detekt") { enabled = false }""")
        val statements = PURITY_CALLS_BY_METHOD.values.mapIndexed { index, call ->
            if (call == "Uuid.random()") {
                "@OptIn(ExperimentalUuidApi::class)\nval v$index = $call"
            } else {
                "val v$index = $call"
            }
        } + listOf(
            "val vImport = Random.nextInt()",
            "productId = listOf(${(0 until PURITY_CALLS_BY_METHOD.size).joinToString { "v$it" }}, vImport).joinToString()",
        )
        writeDomain(imports = PURITY_IMPORTS, body = statements.joinToString("\n"))

        val failure = runner("check").buildAndFail()
        failure.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        PURITY_CALLS_BY_METHOD.keys.forEach { method ->
            failure.output.assert().contains("The method `$method` has been forbidden")
        }
        failure.output.assert().contains("The import `kotlin.random.Random` has been forbidden")

        val (configuredMethods, configuredImports) = parsePurityConfig()
        configuredMethods.assert().isEqualTo(PURITY_CALLS_BY_METHOD.keys)
        configuredImports.assert().isEqualTo(setOf("kotlin.random.Random"))
    }
}

private val PURITY_CALLS_BY_METHOD = linkedMapOf(
    "java.lang.System.currentTimeMillis" to "System.currentTimeMillis()",
    "java.lang.System.nanoTime" to "System.nanoTime()",
    "java.time.Instant.now" to "Instant.now()",
    "java.time.LocalDate.now" to "LocalDate.now()",
    "java.time.LocalDateTime.now" to "LocalDateTime.now()",
    "java.time.LocalTime.now" to "LocalTime.now()",
    "java.time.OffsetDateTime.now" to "OffsetDateTime.now()",
    "java.time.OffsetTime.now" to "OffsetTime.now()",
    "java.time.ZonedDateTime.now" to "ZonedDateTime.now()",
    "java.time.YearMonth.now" to "YearMonth.now()",
    "java.time.Year.now" to "Year.now()",
    "java.time.MonthDay.now" to "MonthDay.now()",
    "java.util.Calendar.getInstance" to "Calendar.getInstance()",
    "java.time.Clock.systemUTC" to "Clock.systemUTC()",
    "java.time.Clock.systemDefaultZone" to "Clock.systemDefaultZone()",
    "java.time.Clock.system" to "Clock.system(ZoneOffset.UTC)",
    "kotlin.time.Clock.System.now" to "kotlin.time.Clock.System.now()",
    "java.util.Date.<init>()" to "Date()",
    "java.util.UUID.randomUUID" to "UUID.randomUUID()",
    "kotlin.uuid.Uuid.Companion.random" to "Uuid.random()",
    "java.lang.Math.random" to "Math.random()",
    "java.util.Random.<init>()" to "java.util.Random()",
    "java.util.concurrent.ThreadLocalRandom.current" to "ThreadLocalRandom.current()",
    "kotlin.collections.random" to "listOf(\"a\", \"b\").random()",
    "kotlin.collections.randomOrNull" to "listOf(\"a\", \"b\").randomOrNull()",
    "kotlin.collections.shuffled(kotlin.collections.Iterable)" to "listOf(\"a\", \"b\").shuffled()",
    "kotlin.collections.shuffle(kotlin.collections.MutableList)" to "mutableListOf(\"a\", \"b\").shuffle()",
    "kotlin.sequences.shuffled(kotlin.sequences.Sequence)" to "sequenceOf(\"a\", \"b\").shuffled().toList()",
    "java.util.Collections.shuffle(kotlin.collections.MutableList)" to
        "Collections.shuffle(mutableListOf(\"a\", \"b\"))",
    "kotlin.ranges.random" to "(1..3).random()",
    "kotlin.ranges.randomOrNull" to "(1..3).randomOrNull()",
    "kotlin.text.random" to "\"abc\".random()",
    "kotlin.text.randomOrNull" to "\"abc\".randomOrNull()",
    "java.time.ZoneId.systemDefault" to "ZoneId.systemDefault()",
    "java.util.TimeZone.getDefault" to "TimeZone.getDefault()",
    "java.util.Locale.getDefault" to "Locale.getDefault()",
)

private val PURITY_IMPORTS = """
    import java.time.Clock
    import java.time.Instant
    import java.time.LocalDate
    import java.time.LocalDateTime
    import java.time.LocalTime
    import java.time.MonthDay
    import java.time.OffsetDateTime
    import java.time.OffsetTime
    import java.time.Year
    import java.time.YearMonth
    import java.time.ZoneId
    import java.time.ZoneOffset
    import java.time.ZonedDateTime
    import java.util.Calendar
    import java.util.Collections
    import java.util.Date
    import java.util.Locale
    import java.util.TimeZone
    import java.util.UUID
    import java.util.concurrent.ThreadLocalRandom
    import kotlin.random.Random
    import kotlin.uuid.ExperimentalUuidApi
    import kotlin.uuid.Uuid
""".trimIndent()

private fun parsePurityConfig(): Pair<Set<String>, Set<String>> {
    val text = checkNotNull(
        DetektPurity::class.java.classLoader.getResourceAsStream("META-INF/wow/detekt-purity.yml"),
    ) { "META-INF/wow/detekt-purity.yml not found on classpath." }.bufferedReader().use { it.readText() }
    val methods = linkedSetOf<String>()
    val imports = linkedSetOf<String>()
    var listKind = ""
    val valuePattern = Regex("""^\s*-\s*value:\s*(?:'([^']+)'|"([^"]+)"|([^\s#]+))\s*(?:#.*)?$""")
    val listItemPattern = Regex("""^\s*-\s+""")
    text.lineSequence().forEach { line ->
        val trimmed = line.trimStart()
        when {
            trimmed.startsWith("methods:") -> listKind = "methods"
            trimmed.startsWith("imports:") -> listKind = "imports"
            trimmed.startsWith("excludes:") || trimmed.startsWith("Forbidden") -> listKind = ""
            listKind.isNotEmpty() && listItemPattern.containsMatchIn(line) -> {
                val match = checkNotNull(valuePattern.matchEntire(line)) {
                    "Unparsed detekt-purity.yml entry in $listKind: $line"
                }
                val entry = match.groupValues.drop(1).first { it.isNotEmpty() }
                if (listKind == "methods") methods += entry else imports += entry
            }
        }
    }
    return methods to imports
}
