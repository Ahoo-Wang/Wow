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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.ManifestJson
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile

/**
 * Gradle TestKit functional tests for declarative schema overrides packaged by `me.ahoo.wow.api` into
 * `META-INF/wow/schema-overrides.json` and discovered automatically by downstream domain modules.
 */
class SchemaOverridesApiFunctionalTest {
    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }

    private fun write(root: File, path: String, content: String) {
        File(root, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent())
    }

    private fun settings(root: File, name: String, vararg modules: String) {
        write(
            root,
            "settings.gradle.kts",
            "rootProject.name = \"$name\"\n" + modules.joinToString("\n") { "include(\"$it\")" },
        )
        write(root, "gradle.properties", "kotlin.compiler.execution.strategy=in-process\norg.gradle.jvmargs=-Xmx1g")
    }

    private fun module(
        root: File,
        path: String,
        id: String,
        dependencies: String = "",
        extra: String = "",
    ) {
        val compiler = if (id == WowPlugin.API_ID) {
            ""
        } else {
            "ksp(files(${classpath("wow-test.fixture.processorClasspath")}))"
        }
        write(
            root,
            "$path/build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("$id")
            }

            repositories {
                ${FixtureRepositories.central}
                maven { url = uri("${System.getProperty("wow-test.fixture.repository")}") }
            }

            dependencies {
                implementation(files(${classpath("wow-test.fixture.compileClasspath")}))
                $compiler
                wowTools(files(${classpath("wow-test.fixture.toolsClasspath")}))
                $dependencies
            }

            $extra
            """,
        )
    }

    private fun writeMoneySource(root: File, modulePath: String) {
        write(
            root,
            "$modulePath/src/main/kotlin/shared/Money.kt",
            """
            package shared

            import com.fasterxml.jackson.annotation.JsonValue

            class Money(@get:JsonValue val cents: Long)
            """,
        )
    }

    private fun writeOrderDomainSources(root: File, modulePath: String = "shop-domain") {
        write(
            root,
            "$modulePath/src/main/kotlin/shop/Order.kt",
            """
            package shop

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate
            import shared.Money

            @BoundedContext(name = "shop")
            object Shop

            @CreateAggregate
            data class PlaceOrder(val total: Money)
            data class OrderPlaced(val total: Money)

            @AggregateRoot
            class Order(private val state: OrderState) {
                fun onCommand(command: PlaceOrder): OrderPlaced = OrderPlaced(command.total)
            }

            class OrderState(val id: String) {
                var total: Money? = null
                    private set

                fun onSourcing(event: OrderPlaced) { total = event.total }
            }
            """,
        )
    }

    private fun moneySchema(root: File, modulePath: String = "shop-domain"): Map<*, *> {
        val fragmentFile = File(
            root,
            "$modulePath/build/${DomainRole.FRAGMENT_DIRECTORY}/${Manifest.FRAGMENT_DIRECTORY}/shop/$modulePath.json",
        )
        return ManifestJson.read(fragmentFile).defs["shop.Money"] as Map<*, *>
    }

    private fun runner(root: File, vararg arguments: String): GradleRunner = GradleRunner.create()
        .withProjectDir(root)
        .withPluginClasspath()
        .withArguments(*arguments, "--offline", "--stacktrace")
        .forwardOutput()

    private fun setupCommerceFixture(root: File) {
        settings(root, "commerce", "shared-api", "plain-api", "shop-domain")
        module(
            root,
            "shared-api",
            WowPlugin.API_ID,
            extra = """
            wow {
                schemaOverrides.put("shared.Money", ${"\"\"\""}{"type":"string","pattern":"^[0-9]+${'$'}"}${"\"\"\""})
                schemaOverrides.put("shared.Code", ${"\"\"\""}{"type":"string","minLength":2}${"\"\"\""})
            }
            """,
        )
        writeMoneySource(root, "shared-api")
        module(root, "plain-api", WowPlugin.API_ID)
        write(root, "plain-api/src/main/kotlin/plain/Marker.kt", "package plain\ndata class Marker(val label: String)")
        module(
            root,
            "shop-domain",
            WowPlugin.ID,
            dependencies = """implementation(project(":shared-api"))""",
            extra = """wow { contractPackage = "shop" }""",
        )
        writeOrderDomainSources(root)
    }

    @Test
    fun `api module packages schemaOverrides in jar and domain module discovers them with cache invalidation`(
        @TempDir root: File,
    ) {
        setupCommerceFixture(root)
        val first = runner(
            root,
            ":shared-api:jar",
            ":plain-api:jar",
            ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}",
            "--configuration-cache",
        ).build()
        first.task(":shared-api:${WowPlugin.GENERATE_SCHEMA_OVERRIDES_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.SUCCESS)
        first.task(":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.SUCCESS)

        ZipFile(File(root, "shared-api/build/libs/shared-api.jar")).use { jar ->
            val entry = jar.getEntry(ApiRole.SCHEMA_OVERRIDES_RESOURCE)
            entry.assert().isNotNull()
            val text = jar.getInputStream(entry).reader(Charsets.UTF_8).readText()
            text.indexOf("\"shared.Code\"").assert().isLessThan(text.indexOf("\"shared.Money\""))
            text.assert().contains("\"pattern\" : \"^[0-9]+$\"")
        }
        ZipFile(File(root, "plain-api/build/libs/plain-api.jar")).use { jar ->
            jar.getEntry(ApiRole.SCHEMA_OVERRIDES_RESOURCE).assert().isNull()
        }
        moneySchema(root).assert().isEqualTo(
            mapOf("type" to "string", "pattern" to "^[0-9]+$", "x-wow-class" to "shared.Money"),
        )

        val upToDate = runner(root, ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}", "--configuration-cache").build()
        upToDate.task(":shared-api:${WowPlugin.GENERATE_SCHEMA_OVERRIDES_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.UP_TO_DATE)
        upToDate.task(":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.UP_TO_DATE)

        module(
            root,
            "shared-api",
            WowPlugin.API_ID,
            extra = """
            wow {
                schemaOverrides.put("shared.Money", ${"\"\"\""}{"type":"string","pattern":"^[0-9]{1,10}${'$'}"}${"\"\"\""})
            }
            """,
        )
        val updated = runner(root, ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}", "--configuration-cache").build()
        updated.task(":shared-api:${WowPlugin.GENERATE_SCHEMA_OVERRIDES_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.SUCCESS)
        updated.task(":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.SUCCESS)
        moneySchema(root).assert().isEqualTo(
            mapOf("type" to "string", "pattern" to "^[0-9]{1,10}$", "x-wow-class" to "shared.Money"),
        )
    }

    @Test
    fun `api module rejects invalid schemaOverrides JSON at build time`(@TempDir root: File) {
        settings(root, "invalid", "bad-api")
        module(
            root,
            "bad-api",
            WowPlugin.API_ID,
            extra = """
            wow {
                schemaOverrides.put("shared.Money", "[]")
            }
            """,
        )
        runner(root, ":bad-api:jar").buildAndFail().output.assert()
            .contains("The schema override of shared.Money is not a JSON object")
    }

    @Test
    fun `domain module consuming a packaged api jar discovers overrides and can override them explicitly`(
        @TempDir root: File,
    ) {
        val producerRoot = File(root, "producer").apply { mkdirs() }
        settings(producerRoot, "producer", "shared-api")
        module(
            producerRoot,
            "shared-api",
            WowPlugin.API_ID,
            extra = """
            wow {
                schemaOverrides.put("shared.Money", ${"\"\"\""}{"type":"string","pattern":"^[0-9]+${'$'}"}${"\"\"\""})
            }
            """,
        )
        writeMoneySource(producerRoot, "shared-api")
        runner(producerRoot, ":shared-api:jar").build()
        val apiJar = File(producerRoot, "shared-api/build/libs/shared-api.jar")
        apiJar.isFile.assert().isTrue()

        val consumerRoot = File(root, "consumer").apply { mkdirs() }
        settings(consumerRoot, "consumer", "shop-domain")
        val jarPath = apiJar.invariantSeparatorsPath
        module(
            consumerRoot,
            "shop-domain",
            WowPlugin.ID,
            dependencies = """implementation(files("$jarPath"))""",
            extra = """wow { contractPackage = "shop" }""",
        )
        writeOrderDomainSources(consumerRoot)
        runner(consumerRoot, ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}").build()
        moneySchema(consumerRoot).assert().isEqualTo(
            mapOf("type" to "string", "pattern" to "^[0-9]+$", "x-wow-class" to "shared.Money"),
        )

        module(
            consumerRoot,
            "shop-domain",
            WowPlugin.ID,
            dependencies = """implementation(files("$jarPath"))""",
            extra = """
            wow {
                contractPackage = "shop"
                schemaOverrides.put("shared.Money", ${"\"\"\""}{"type":"string","format":"decimal"}${"\"\"\""})
            }
            """,
        )
        runner(consumerRoot, ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}").build()
        moneySchema(consumerRoot).assert().isEqualTo(
            mapOf("type" to "string", "format" to "decimal", "x-wow-class" to "shared.Money"),
        )
    }

    @Test
    fun `conflicting api modules fail consumer fragment generation until consumer overrides explicitly`(
        @TempDir root: File,
    ) {
        settings(root, "conflict", "alpha-api", "beta-api", "shop-domain")
        module(
            root,
            "alpha-api",
            WowPlugin.API_ID,
            extra = """
            wow {
                schemaOverrides.put("shared.Money", ${"\"\"\""}{"type":"string","pattern":"^[0-9]+${'$'}"}${"\"\"\""})
            }
            """,
        )
        writeMoneySource(root, "alpha-api")
        module(
            root,
            "beta-api",
            WowPlugin.API_ID,
            extra = """
            wow {
                schemaOverrides.put("shared.Money", ${"\"\"\""}{"type":"integer","format":"int64"}${"\"\"\""})
            }
            """,
        )
        val deps = """
            implementation(project(":alpha-api"))
            implementation(project(":beta-api"))
        """
        module(root, "shop-domain", WowPlugin.ID, dependencies = deps, extra = """wow { contractPackage = "shop" }""")
        writeOrderDomainSources(root)

        runner(root, ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}").buildAndFail().output.assert().contains(
            "Conflicting schema overrides",
            "shared.Money",
            "alpha-api",
            "beta-api",
        )

        module(
            root,
            "shop-domain",
            WowPlugin.ID,
            dependencies = deps,
            extra = """
            wow {
                contractPackage = "shop"
                schemaOverrides.put("shared.Money", ${"\"\"\""}{"type":"string","format":"decimal"}${"\"\"\""})
            }
            """,
        )
        runner(root, ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}").build()
        moneySchema(root).assert().isEqualTo(
            mapOf("type" to "string", "format" to "decimal", "x-wow-class" to "shared.Money"),
        )
    }

    private fun writePlainMoneySource(root: File, modulePath: String) {
        write(
            root,
            "$modulePath/src/main/kotlin/shared/Money.kt",
            """
            package shared

            data class Money(val cents: Long, val currency: String)
            """,
        )
    }

    @Test
    fun `api module schemaOverrides for a plain bean are forwarded to downstream domain KSP query leaves`(
        @TempDir root: File,
    ) {
        settings(root, "commerce", "shared-api", "shop-domain")
        module(
            root,
            "shared-api",
            WowPlugin.API_ID,
            extra = """
            wow {
                schemaOverrides.put("shared.Money", ${"\"\"\""}{"type":"string"}${"\"\"\""})
            }
            """,
        )
        writePlainMoneySource(root, "shared-api")
        module(
            root,
            "shop-domain",
            WowPlugin.ID,
            dependencies = """implementation(project(":shared-api"))""",
            extra = """wow { contractPackage = "shop" }""",
        )
        writeOrderDomainSources(root)

        val first = runner(root, ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}", "--configuration-cache").build()
        first.task(":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.SUCCESS)
        val queryProperties = File(root, "shop-domain/build/generated/ksp/main/kotlin/shop/OrderStateProperties.kt")
        queryProperties.readText().assert()
            .contains("STATE__TOTAL")
            .doesNotContain("STATE__TOTAL__CENTS")
            .doesNotContain("STATE__TOTAL__CURRENCY")

        val upToDate = runner(root, ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}", "--configuration-cache").build()
        upToDate.task(":shop-domain:kspKotlin")?.outcome.assert().isEqualTo(TaskOutcome.UP_TO_DATE)
        upToDate.task(":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.UP_TO_DATE)

        // Removing the override from shared-api must invalidate KSP so query properties re-generate with bean fields.
        module(root, "shared-api", WowPlugin.API_ID)
        val removed = runner(root, ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}", "--configuration-cache").build()
        removed.task(":shop-domain:kspKotlin")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        removed.task(":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.SUCCESS)
        queryProperties.readText().assert()
            .contains("STATE__TOTAL__CENTS")
            .contains("STATE__TOTAL__CURRENCY")
    }

    @Test
    fun `packaged api jar schemaOverrides for a plain bean are forwarded to downstream domain KSP query leaves`(
        @TempDir root: File,
    ) {
        val producerRoot = File(root, "producer").apply { mkdirs() }
        settings(producerRoot, "producer", "shared-api")
        module(
            producerRoot,
            "shared-api",
            WowPlugin.API_ID,
            extra = """
            wow {
                schemaOverrides.put("shared.Money", ${"\"\"\""}{"type":"string"}${"\"\"\""})
            }
            """,
        )
        writePlainMoneySource(producerRoot, "shared-api")
        runner(producerRoot, ":shared-api:jar").build()
        val apiJar = File(producerRoot, "shared-api/build/libs/shared-api.jar").invariantSeparatorsPath

        val consumerRoot = File(root, "consumer").apply { mkdirs() }
        settings(consumerRoot, "consumer", "shop-domain")
        module(
            consumerRoot,
            "shop-domain",
            WowPlugin.ID,
            dependencies = """implementation(files("$apiJar"))""",
            extra = """wow { contractPackage = "shop" }""",
        )
        writeOrderDomainSources(consumerRoot)

        val result = runner(
            consumerRoot,
            ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}",
            "--configuration-cache",
        ).build()
        result.task(":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.SUCCESS)
        val queryProperties =
            File(consumerRoot, "shop-domain/build/generated/ksp/main/kotlin/shop/OrderStateProperties.kt")
        queryProperties.readText().assert()
            .contains("STATE__TOTAL")
            .doesNotContain("STATE__TOTAL__CENTS")
            .doesNotContain("STATE__TOTAL__CURRENCY")

        // Replacing the packaged jar without overrides must invalidate collectWowQueryLeaves and KSP even on CC hit.
        module(producerRoot, "shared-api", WowPlugin.API_ID)
        runner(producerRoot, ":shared-api:jar").build()
        val updated = runner(
            consumerRoot,
            ":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}",
            "--configuration-cache",
        ).build()
        updated.task(":shop-domain:kspKotlin")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        updated.task(":shop-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}")?.outcome.assert()
            .isEqualTo(TaskOutcome.SUCCESS)
        queryProperties.readText().assert()
            .contains("STATE__TOTAL__CENTS")
            .contains("STATE__TOTAL__CURRENCY")
    }
}
