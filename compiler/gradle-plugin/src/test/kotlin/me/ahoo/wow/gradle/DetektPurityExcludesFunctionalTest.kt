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

/**
 * End-to-end Gradle TestKit verification for `wow { detektPurityExcludes }` (#11543):
 * - exempts matching non-aggregate adapters on both `wowDetektPurity` (`check`) and `detektMain`;
 * - supports both Detekt double-star globs and project-relative path patterns;
 * - keeps the project's own detekt rules active on excluded adapters during `detektMain`;
 * - keeps aggregate `decide` and state files strictly enforced on both tasks;
 * - reuses the configuration cache and invalidates `writeWowDetektPurityConfig` when excludes change;
 * - fails clearly when an invalid exclude pattern is configured.
 */
class DetektPurityExcludesFunctionalTest {
    @TempDir
    lateinit var projectDir: File

    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }

    private fun write(path: String, content: String, root: File = projectDir) {
        File(root, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent() + "\n")
    }

    private fun detektPluginClasspath(): List<File> =
        requireNotNull(System.getProperty("wow-test.fixture.detektPluginClasspath")) {
            "System property wow-test.fixture.detektPluginClasspath is not set."
        }.split(File.pathSeparator).filter(String::isNotBlank).map(::File)

    private fun runner(vararg tasks: String, root: File = projectDir): GradleRunner {
        val base = GradleRunner.create().withPluginClasspath()
        return base
            .withProjectDir(root)
            .withPluginClasspath(base.pluginClasspath + detektPluginClasspath())
            .withArguments(*tasks, "--offline", "--stacktrace")
            .forwardOutput()
    }

    private fun writeBuild(vararg excludes: String, root: File = projectDir) {
        val daemonJdk = File(requireNotNull(System.getProperty("wow-test.jdk.daemon")))
        val wowBlock = excludes.takeIf { it.isNotEmpty() }?.let { patterns ->
            val adds = patterns.joinToString("\n") { """    detektPurityExcludes.add("$it")""" }
            "wow {\n$adds\n}\n"
        }.orEmpty()
        write("settings.gradle.kts", """rootProject.name = "shop"""", root)
        write(
            "gradle.properties",
            """
            kotlin.compiler.execution.strategy=in-process
            org.gradle.jvmargs=-Xmx1g
            org.gradle.java.home=${daemonJdk.invariantSeparatorsPath}
            """,
            root,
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

            ${wowBlock}extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension>("detekt") {
                config.setFrom(files("config/user-detekt.yml"))
            }
            tasks.named("detekt") { enabled = false }
            """,
            root,
        )
    }

    private fun writeDomain(imports: String = "", body: String, root: File = projectDir) {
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
            root,
        )
    }

    @Test
    @Suppress("LongMethod") // End-to-end TestKit lifecycle for #11543.
    fun `detektPurityExcludes exempts adapters on wowDetektPurity and detektMain while enforcing aggregates and user rules`() {
        write(
            "config/user-detekt.yml",
            """
            empty-blocks:
              EmptyFunctionBlock:
                active: true
            """,
        )
        writeBuild()
        writeDomain(body = "productId = event.productId")
        write(
            "src/main/kotlin/sample/adapter/ClockAdapter.kt",
            """
            package sample.adapter

            import java.time.Instant
            import kotlin.random.Random

            class ClockAdapter {
                fun stamp(): String = Instant.now().toString() + "-" + Random.nextInt()
            }
            """,
        )
        write(
            "src/main/kotlin/sample/infra/SystemHelper.kt",
            """
            package sample.infra

            import java.time.LocalDate

            class SystemHelper {
                fun today(): String = LocalDate.now().toString()
            }
            """,
        )

        // 1. Without excludes, both wowDetektPurity (check) and detektMain reject the non-aggregate adapters.
        val unexcludedCheck = runner("check").buildAndFail()
        unexcludedCheck.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        unexcludedCheck.output.assert().contains("ForbiddenMethodCall", "ForbiddenImport", "detektPurityExcludes")
        val unexcludedMain = runner("detektMain").buildAndFail()
        unexcludedMain.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        unexcludedMain.output.assert().contains("ForbiddenMethodCall", "ForbiddenImport")

        // 2. wow { detektPurityExcludes } exempts matching paths on both tasks (including `./` and `glob:` forms)
        //    and reuses the configuration cache.
        writeBuild("./sample/adapter/", "glob:sample/infra/**")
        val excludedCheckFirst = runner("check", "--configuration-cache").build()
        excludedCheckFirst.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        runner("check", "--configuration-cache").build().output.assert().contains("Configuration cache entry reused")

        val excludedMainFirst = runner("detektMain", "--configuration-cache").build()
        excludedMainFirst.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        runner("detektMain", "--configuration-cache").build().output.assert()
            .contains("Configuration cache entry reused")

        // 3. Project's own detekt rules (EmptyFunctionBlock) still check excluded adapters during detektMain.
        write(
            "src/main/kotlin/sample/adapter/ClockAdapter.kt",
            """
            package sample.adapter

            import java.time.Instant
            import kotlin.random.Random

            class ClockAdapter {
                fun stamp(): String = Instant.now().toString() + "-" + Random.nextInt()
                fun noop() {}
            }
            """,
        )
        runner("check").build().task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        val userRuleFailure = runner("detektMain").buildAndFail()
        userRuleFailure.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        userRuleFailure.output.assert().contains("EmptyFunctionBlock")

        write(
            "src/main/kotlin/sample/adapter/ClockAdapter.kt",
            """
            package sample.adapter

            import java.time.Instant
            import kotlin.random.Random

            class ClockAdapter {
                fun stamp(): String = Instant.now().toString() + "-" + Random.nextInt()
            }
            """,
        )

        // 4. Aggregate files remain strictly enforced on both wowDetektPurity and detektMain.
        writeDomain(imports = "import java.time.Instant", body = "productId = event.productId + Instant.now()")
        val aggregateCheck = runner("check").buildAndFail()
        aggregateCheck.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        aggregateCheck.output.assert().contains("ForbiddenMethodCall", "Instant.now")
        val aggregateMain = runner("detektMain").buildAndFail()
        aggregateMain.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        aggregateMain.output.assert().contains("ForbiddenMethodCall", "Instant.now")

        // 5. Removing an exclude invalidates writeWowDetektPurityConfig and re-enables purity checks on that path.
        writeDomain(body = "productId = event.productId")
        writeBuild("sample/infra/**")
        val reenabled = runner("check").buildAndFail()
        reenabled.task(":${DetektPurity.WRITE_CONFIG_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        reenabled.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        reenabled.output.assert().contains("ForbiddenMethodCall", "ForbiddenImport")

        // 6. Invalid exclude pattern fails writeWowDetektPurityConfig clearly.
        writeBuild("regex:.*Adapter")
        val invalidPattern = runner("check").buildAndFail()
        invalidPattern.task(":${DetektPurity.WRITE_CONFIG_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        invalidPattern.output.assert().contains("wow.detektPurityExcludes", "regex:")
    }

    @Test
    @Suppress("LongMethod") // End-to-end verification for ancestor-dir reach guard and user Forbidden* rules (#11543).
    fun `detektPurityExcludes refuses ancestor-matching globs and preserves user ForbiddenImport and ForbiddenMethodCall rules`() {
        // Place the project under an ancestor directory named `infra/` to verify `infra/` cannot silently exempt Cart.kt.
        val nestedRoot = File(projectDir, "infra/shop").apply { mkdirs() }
        write(
            "config/user-detekt.yml",
            """
            style:
              ForbiddenImport:
                active: true
                imports:
                  - value: 'java.util.logging.*'
                    reason: 'USER-FORBIDDEN-IMPORT'
              ForbiddenMethodCall:
                active: true
                methods:
                  - value: 'java.lang.System.getenv'
                    reason: 'USER-FORBIDDEN-METHOD'
            """,
            nestedRoot,
        )
        writeDomain(
            imports = "import java.time.Instant",
            body = "productId = event.productId + Instant.now()",
            root = nestedRoot,
        )
        write(
            "src/main/kotlin/sample/adapter/ClockAdapter.kt",
            """
            package sample.adapter

            import java.time.Instant
            import java.util.logging.Logger

            class ClockAdapter {
                fun stamp(): String =
                    Logger.GLOBAL_LOGGER_NAME + "-" + System.getenv("WOW_TEST") + "-" + Instant.now()
            }
            """,
            nestedRoot,
        )

        // 1. Broad `infra/` matches ancestor `<tmp>/infra/shop/src/main/kotlin` -> refused before Detekt runs.
        writeBuild("infra/", root = nestedRoot)
        val broadCheck = runner("check", root = nestedRoot).buildAndFail()
        broadCheck.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        broadCheck.output.assert().contains("wow.detektPurityExcludes", "infra/", "matches source root")
        val broadMain = runner("detektMain", root = nestedRoot).buildAndFail()
        broadMain.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        broadMain.output.assert().contains("wow.detektPurityExcludes", "infra/", "matches source root")

        // 2. Narrow `sample/adapter/` does not match the ancestor dir: impure Cart.kt still fails wowDetektPurity.
        writeBuild("sample/adapter/", root = nestedRoot)
        val narrowImpure = runner("check", root = nestedRoot).buildAndFail()
        narrowImpure.task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        narrowImpure.output.assert().contains("ForbiddenMethodCall", "Instant.now")

        // 3. With pure Cart.kt, wowDetektPurity passes on ClockAdapter.kt, while detektMain STILL enforces the user's
        //    own ForbiddenMethodCall (`System.getenv`) and ForbiddenImport (`java.util.logging.*`) rules without
        //    emitting a shadowed-excludes warning.
        writeDomain(body = "productId = event.productId", root = nestedRoot)
        runner("check", root = nestedRoot).build()
            .task(":${DetektPurity.PURITY_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        val userForbidden = runner("detektMain", root = nestedRoot).buildAndFail()
        userForbidden.task(":detektMain")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        userForbidden.output.assert().contains("USER-FORBIDDEN-IMPORT", "USER-FORBIDDEN-METHOD")
        userForbidden.output.assert().doesNotContain("overrides wow.detektPurityExcludes")

        // 4. When user config overrides `excludes:` on a purity rule without replacing `methods:`, detektMain warns
        //    that the user's `excludes:` takes precedence over wow.detektPurityExcludes.
        write(
            "config/user-detekt.yml",
            """
            style:
              ForbiddenMethodCall:
                active: true
                excludes:
                  - '**/other/**'
            """,
            nestedRoot,
        )
        val shadowedWarning = runner("detektMain", root = nestedRoot).buildAndFail()
        shadowedWarning.output.assert().contains("overrides wow.detektPurityExcludes", "ForbiddenMethodCall")
    }
}
