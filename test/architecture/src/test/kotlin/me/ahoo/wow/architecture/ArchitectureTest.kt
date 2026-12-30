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

package me.ahoo.wow.architecture

import me.ahoo.test.asserts.assert
import me.ahoo.wow.architecture.ArchitectureFixtures.writeSource
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Guards the architecture rules. The Gradle `test` task passes the repository root (`wow-test.repository.root`)
 * and declares the scanned build scripts and sources as inputs.
 */
class ArchitectureTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    @Test
    fun `every module and the example should exist`() {
        (ArchitectureRules.MODULES + ArchitectureRules.EXAMPLES + ArchitectureRules.PLATFORM_SERVERS).forEach { module ->
            File(repositoryRoot, "${module.dir}/build.gradle.kts").isFile.assert()
                .describedAs("${module.dir}/build.gradle.kts must exist under $repositoryRoot")
                .isTrue()
        }
    }

    @Test
    fun `every example project the settings include should be listed among the examples`() {
        ArchitectureRules.wowSettingsProjects(repositoryRoot).filter(ArchitectureRules::isExample).toSet().assert()
            .describedAs("the example projects of settings.gradle.kts, as ArchitectureRules.EXAMPLES lists them")
            .isEqualTo(ArchitectureRules.EXAMPLES.map { it.name }.toSet())
    }

    @Test
    fun `every project of the settings' wow region should be in one group of the rules`() {
        val groups = ArchitectureRules.WOW_PROJECTS.map { it.name }
        groups.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.assert()
            .describedAs("projects in more than one group").isEmpty()
        ArchitectureRules.wowSettingsProjects(repositoryRoot).assert()
            .describedAs("the projects of the settings' wow region, as ArchitectureRules.WOW_PROJECTS lists them")
            .isEqualTo(groups.toSet())
        ArchitectureRules.TOOLS.forEach { tool ->
            File(repositoryRoot, "${tool.dir}/build.gradle.kts").isFile.assert().describedAs(tool.dir).isTrue()
        }
    }

    @Test
    fun `every module and platform service should have its allowed dependencies`() {
        ArchitectureRules.ALLOWED_PROJECT_DEPENDENCIES.keys.assert().isEqualTo(ArchitectureRules.MODULES.toSet())
        ArchitectureRules.ALLOWED_SERVER_DEPENDENCIES.keys.assert()
            .isEqualTo(ArchitectureRules.PLATFORM_SERVERS.toSet())
    }

    @Test
    fun `no project of the wow region should reach a 9x project`() {
        ArchitectureRules.nineXReachViolations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `9x reach rule should catch a project reaching a 9x project, but the shared versions`(@TempDir root: File) {
        root.writeBuild(
            mapOf(
                "wow-core" to "wow-core",
                "wow-dependencies" to "wow-dependencies",
                "spi" to "core/spi",
                "routing-spike" to "test/routing-spike",
            ),
            mapOf(
                "spi" to listOf("wow-dependencies"),
                "routing-spike" to listOf("spi", "wow-core"),
            ),
            wow = setOf("spi", "routing-spike"),
        )
        ArchitectureRules.nineXReachViolations(root).assert().containsExactly("routing-spike reaches :wow-core")
    }

    @TestFactory
    fun `modules should depend only on the projects the module graph allows`(): List<DynamicTest> =
        ArchitectureRules.MODULES.map { module ->
            DynamicTest.dynamicTest(module.name) {
                val allowed = ArchitectureRules.ALLOWED_PROJECT_DEPENDENCIES.getValue(module)
                ArchitectureRules.projectDependencies(repositoryRoot, module).minus(allowed).assert()
                    .describedAs("${module.name} depends on projects outside $allowed")
                    .isEmpty()
            }
        }

    @TestFactory
    fun `platform services should depend only on the projects their rules allow`(): List<DynamicTest> =
        ArchitectureRules.PLATFORM_SERVERS.map { server ->
            DynamicTest.dynamicTest(server.name) {
                val allowed = ArchitectureRules.ALLOWED_SERVER_DEPENDENCIES.getValue(server)
                ArchitectureRules.projectDependencies(repositoryRoot, server).minus(allowed).assert()
                    .describedAs("${server.name} depends on projects outside $allowed")
                    .isEmpty()
            }
        }

    @Test
    fun `platform services should reach Wow modules only`() {
        ArchitectureRules.platformOutsideWowViolations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `the platform's modules and services should be in the settings' wow region`() {
        ArchitectureRules.wowSettingsProjects(repositoryRoot).assert()
            .containsAll((ArchitectureRules.PLATFORM_MODULES + ArchitectureRules.PLATFORM_SERVERS).map { it.name })
    }

    @Test
    fun `a JSON mapper should be built through WowJson, or by a reader listed with its reason`() {
        // Review A5: one place sets what Wow stores and sends (exact decimals, its modules, its mix-ins). A reader of
        // other JSON, which those settings would change, is listed here on purpose.
        val readersOfOtherJson = mapOf(
            "core/spi/src/main/kotlin/me/ahoo/wow/spi/json/WowJson.kt" to "WowJson itself",
            "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/contract/ContractDirectory.kt" to "a peer's contract",
            "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/manifest/ManifestLoader.kt" to "a Manifest fragment",
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "ClickHouseWarehouseCatalog.kt" to "ClickHouse's own JSON",
        )
        val builders = ArchitectureRules.jsonMapperBuilders(repositoryRoot)
        (builders - readersOfOtherJson.keys).assert()
            .describedAs("Build a mapper with WowJson.builder(), or list the reader here with its reason")
            .isEmpty()
        (readersOfOtherJson.keys - builders).assert().describedAs(
            "Listed readers that build no mapper any more"
        ).isEmpty()
    }

    @Test
    fun `JSON mapper funnel should catch non-builder factories and ignore build tooling`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/JacksonKotlin.kt",
            "package me.ahoo.wow.runtime\nprivate val mapper = jacksonObjectMapper()\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/DslMapper.kt",
            "package me.ahoo.wow.runtime\nprivate val mapper = jsonMapper { }\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/DirectJsonMapper.kt",
            "package me.ahoo.wow.runtime\nprivate val mapper = JsonMapper()\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/DirectObjectMapper.kt",
            "package me.ahoo.wow.runtime\nprivate val mapper = ObjectMapper()\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/SharedMapper.kt",
            "package me.ahoo.wow.runtime\nprivate val mapper = JsonMapper.shared()\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/Jackson2Defaults.kt",
            "package me.ahoo.wow.runtime\nprivate val mapper = JsonMapper.builderWithJackson2Defaults().build()\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/DirectBuilder.kt",
            "package me.ahoo.wow.runtime\nprivate val mapper = JsonMapper.Builder(JsonFactory()).build()\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/SafeUse.kt",
            "package me.ahoo.wow.runtime\nfun wowJsonMapper(builder: JsonMapper.Builder): JsonMapper = WowJson.mapper\n",
        )
        root.writeSource(
            ArchitectureRules.COMPILER.dir,
            "me/ahoo/wow/compiler/ToolingMapper.kt",
            "package me.ahoo.wow.compiler\nprivate val mapper = jacksonObjectMapper()\n",
        )
        ArchitectureRules.jsonMapperBuilders(root).assert().containsExactlyInAnyOrder(
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/JacksonKotlin.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/DslMapper.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/DirectJsonMapper.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/DirectObjectMapper.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/SharedMapper.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/Jackson2Defaults.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/DirectBuilder.kt",
        )
    }

    @Test
    fun `JSON mapper funnel should catch spaced, split, Java and template calls (#9399)`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/SpacedCall.kt",
            "package me.ahoo.wow.runtime\nprivate val mapper = JsonMapper.builderWithJackson2Defaults ()\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/SplitCall.kt",
            "package me.ahoo.wow.runtime\n" +
                "private val mapper = JsonMapper\n    .builder(tools.jackson.core.json.JsonFactory())\n    .build()\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/CommentBetween.kt",
            "package me.ahoo.wow.runtime\nprivate val mapper = ObjectMapper/* note */.builder().build()\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/TemplateCall.kt",
            "package me.ahoo.wow.runtime\nprivate val s = \"mapper=\${run { JsonMapper.builder().build() }}\"\n",
        )
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/RawTemplateCall.kt",
            "package me.ahoo.wow.runtime\nprivate val s = \"\"\"mapper=\${JsonMapper.shared()}\"\"\"\n",
        )
        File(root, "${ArchitectureRules.RUNTIME.dir}/src/main/java/me/ahoo/wow/runtime/JavaDirect.java").apply {
            parentFile.mkdirs()
            writeText(
                "package me.ahoo.wow.runtime;\n" +
                    "class JavaDirect { Object m = new JsonMapper.Builder(new JsonFactory()).build(); }\n",
            )
        }
        ArchitectureRules.jsonMapperBuilders(root).assert().containsExactlyInAnyOrder(
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/SpacedCall.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/SplitCall.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/CommentBetween.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/TemplateCall.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/me/ahoo/wow/runtime/RawTemplateCall.kt",
            "${ArchitectureRules.RUNTIME.dir}/src/main/java/me/ahoo/wow/runtime/JavaDirect.java",
        )
    }

    @Test
    fun `JSON mapper funnel should ignore comments, strings, char literals and types (#9399)`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/SafeUse.kt",
            """
            package me.ahoo.wow.runtime
            import tools.jackson.databind.json.JsonMapper
            fun wowJsonMapper(builder: JsonMapper.Builder): JsonMapper {
                val type: JsonMapper.Builder? = null
                val quote = '"'
                val escapedChar = '\''
                // JsonMapper.Builder(JsonFactory()) mentioned in a line comment
                /* outer /* nested */ JsonMapper.builder() */
                val diagnostic = "build it through \"JsonMapper.builder()\" and ${'$'}{"JsonMapper.shared()"}"
                val raw = ""${'"'}Use JsonMapper.builder() and ""${'"'}"
                return WowJson.mapper
            }
            """.trimIndent(),
        )
        File(root, "${ArchitectureRules.RUNTIME.dir}/src/main/java/me/ahoo/wow/runtime/JavaSafe.java").apply {
            parentFile.mkdirs()
            writeText(
                "package me.ahoo.wow.runtime;\n" +
                    "class JavaSafe {\n" +
                    "    // JsonMapper.builder()\n" +
                    "    /* /* not nested in Java */ String ok = \"JsonMapper.builder()\";\n" +
                    "    String s = \"use \${JsonMapper.builder()\";\n" +
                    "    String block = \"\"\"\n" +
                    "        \\\"\\\"\\\" JsonMapper.builder()\n" +
                    "        \"\"\";\n" +
                    "    char q = '\"';\n" +
                    "} // JsonMapper.builder()",
            )
        }
        ArchitectureRules.jsonMapperBuilders(root).assert().isEmpty()
        // Unterminated constructs at EOF or newline do not throw.
        ArchitectureRules.stripCommentsAndStrings("val a = \"unterminated\nval b = 'x\n/* open").assert()
            .contains("val a =")
        ArchitectureRules.stripCommentsAndStrings("\"\"\"open", kotlin = true).assert().isEqualTo(" ")
        ArchitectureRules.stripCommentsAndStrings("\"open", kotlin = false).assert().isEqualTo(" ")
        ArchitectureRules.stripCommentsAndStrings("'open", kotlin = false).assert().isEqualTo(" ")
    }

    @TestFactory
    fun `production sources should follow the dependency rules`(): List<DynamicTest> =
        DependencyRules.DEPENDENCY_RULES.map { rule ->
            DynamicTest.dynamicTest(rule.name) {
                rule.violations(repositoryRoot).assert()
                    .describedAs("Rule violated: ${rule.name}")
                    .isEmpty()
            }
        }

    @Test
    fun `no module but those that bring Spring Boot should declare it, an auto-configuration's compileOnly aside`() {
        DependencyRules.springBootDeclarations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `the extensions that ship an auto-configuration should be the ones the rules list`() {
        val bringSpringBoot = setOf(
            ArchitectureRules.SPRING_BOOT,
            ArchitectureRules.TEST_SPRING_BOOT,
            ArchitectureRules.ANALYTICS_CATALOG_CLIENT,
        )
        (DependencyRules.importedAutoConfigurations(repositoryRoot) - bringSpringBoot).assert()
            .isEqualTo(DependencyRules.AUTO_CONFIGURATION_MODULES.toSet())
    }

    @Test
    fun `no deleted 9x project should come back or be depended on`() {
        ArchitectureRules.deletedNineXViolations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `the example should reach Wow modules only`() {
        ArchitectureRules.exampleOutsideWowViolations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `the example's domain and API modules should not reach the runtime`() {
        ArchitectureRules.exampleDomainOnRuntimeViolations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `production sources should carry no compatibility code`() {
        ArchitectureRules.compatibilityMarkers(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `module graph should read the project dependencies of a build script`(@TempDir root: File) {
        File(root, ArchitectureRules.KERNEL.dir).apply { mkdirs() }.resolve("build.gradle.kts").writeText(
            """
            dependencies {
                api(project(":spi"))
                implementation(project( ":runtime" ))
            }
            """.trimIndent(),
        )
        ArchitectureRules.projectDependencies(root, ArchitectureRules.KERNEL).assert()
            .containsExactlyInAnyOrder("spi", "runtime")
    }

    @Test
    fun `module graph should allow the test modules and the Manifest to a module's tests only`(@TempDir root: File) {
        File(root, ArchitectureRules.POSTGRES.dir).apply { mkdirs() }.resolve("build.gradle.kts").writeText(
            """
            dependencies {
                api(project(":spi"))
                implementation(project(":tck-containers"))
                testImplementation(project(":test-dsl"))
                testImplementation(project(":manifest"))
                integrationTestImplementation(project( ":tck" ))
                integrationTestImplementation(project(":runtime"))
            }
            """.trimIndent(),
        )
        ArchitectureRules.projectDependencies(root, ArchitectureRules.POSTGRES).assert()
            .containsExactlyInAnyOrder("spi", "tck-containers", "runtime")
    }

    @Test
    fun `module graph should read the projects and their directories from the settings`(@TempDir root: File) {
        File(root, "settings.gradle.kts").writeText(
            """
            include(":wow-compiler")
            include("example-domain")
            include(":compiler")
            project(":compiler").projectDir = file("compiler/compiler")
            """.trimIndent(),
        )
        ArchitectureRules.settingsProjects(root).assert().containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "wow-compiler" to "wow-compiler",
                "example-domain" to "example-domain",
                "compiler" to "compiler/compiler",
            ),
        )
    }

    @Test
    fun `deleted 9x rule should catch an include of or a dependency on a deleted 9x project`(@TempDir root: File) {
        root.writeBuild(
            mapOf(
                "wow-core" to "wow-core",
                "wow-dependencies" to "wow-dependencies",
                "spi" to "core/spi",
                "app" to "app",
            ),
            mapOf(
                "spi" to listOf("wow-dependencies"),
                "app" to listOf("spi", "example-domain", "wow-core"),
            ),
            wow = setOf("spi"),
        )
        ArchitectureRules.deletedNineXViolations(root).assert().containsExactly(
            "settings.gradle.kts: :wow-core",
            "app/build.gradle.kts: :example-domain",
            "app/build.gradle.kts: :wow-core",
        )
    }

    @Test
    fun `deleted 9x rule should catch deleted coordinates with or without a version while allowing substituted release artifacts`(
        @TempDir root: File,
    ) {
        File(root, "settings.gradle.kts").writeText(
            """
            //region wow
            include(":mongo")
            project(":mongo").projectDir = file("backends/mongo")
            include(":test-dsl")
            project(":test-dsl").projectDir = file("test/test-dsl")
            include(":view-store-domain")
            project(":view-store-domain").projectDir = file("platform/view-store/view-store-domain")
            include(":app")
            project(":app").projectDir = file("app")
            //endregion
            """.trimIndent(),
        )
        File(root, "app").apply { mkdirs() }.resolve("build.gradle.kts").writeText(
            """
            dependencies {
                implementation("me.ahoo.wow:wow-mongo")
                testImplementation("me.ahoo.wow:wow-test")
                implementation("me.ahoo.wow:wow-core")
                implementation("me.ahoo.wow:wow-core:9.3.0")
                implementation("me.ahoo.wow:wow-mongo:9.3.0")
                implementation("me.ahoo.wow:wow-view-store-domain")
                implementation("me.ahoo.wow:example-domain:9.3.0")
            }
            """.trimIndent(),
        )
        ArchitectureRules.deletedNineXViolations(root).assert().containsExactly(
            "app/build.gradle.kts: me.ahoo.wow:example-domain:9.3.0",
            "app/build.gradle.kts: me.ahoo.wow:wow-core",
            "app/build.gradle.kts: me.ahoo.wow:wow-core:9.3.0",
            "app/build.gradle.kts: me.ahoo.wow:wow-mongo:9.3.0",
            "app/build.gradle.kts: me.ahoo.wow:wow-view-store-domain",
        )
    }

    @Test
    fun `example rule should catch the example reaching a 9x module or a spike transitively`(@TempDir root: File) {
        root.writeBuild(
            mapOf(
                "wow-spring" to "wow-spring",
                "api" to "api/api",
                "spring-boot" to "host/spring-boot",
                "routing-spike" to "test/routing-spike",
                "eshop-catalog-api" to "examples/eshop/catalog/catalog-api",
                "eshop-catalog-domain" to "examples/eshop/catalog/catalog-domain",
                "eshop-catalog-server" to "examples/eshop/catalog/catalog-server",
                "eshop-inventory-domain" to "examples/eshop/inventory/inventory-domain",
                "eshop-e2e" to "examples/eshop/e2e",
                "wow-core" to "wow-core",
                "lease-spike" to "test/lease-spike",
            ),
            mapOf(
                "spring-boot" to listOf("wow-spring"),
                "eshop-catalog-api" to listOf("api"),
                "eshop-catalog-domain" to listOf("eshop-catalog-api", "routing-spike"),
                "eshop-catalog-server" to listOf("eshop-catalog-api", "spring-boot"),
                "eshop-inventory-domain" to listOf("api", "wow-core"),
                "eshop-e2e" to listOf("eshop-catalog-api", "eshop-inventory-domain", "lease-spike"),
            ),
            wow = setOf(
                "api", "spring-boot", "routing-spike", "lease-spike", "eshop-catalog-api", "eshop-catalog-domain",
                "eshop-catalog-server", "eshop-inventory-domain", "eshop-e2e",
            ),
        )
        ArchitectureRules.exampleOutsideWowViolations(root).assert().containsExactly(
            "eshop-catalog-domain reaches :routing-spike",
            "eshop-catalog-server reaches :wow-spring",
            "eshop-e2e reaches :lease-spike",
            "eshop-e2e reaches :wow-core",
            "eshop-inventory-domain reaches :wow-core",
        )
    }

    @Test
    fun `the eShop should be five contexts of an API, a domain and a server each, and its e2e tests`() {
        ArchitectureRules.ESHOP.map { it.name }.assert().containsExactly(
            "eshop-catalog-api", "eshop-catalog-domain", "eshop-catalog-server",
            "eshop-basket-api", "eshop-basket-domain", "eshop-basket-server",
            "eshop-ordering-api", "eshop-ordering-domain", "eshop-ordering-server",
            "eshop-inventory-api", "eshop-inventory-domain", "eshop-inventory-server",
            "eshop-payment-api", "eshop-payment-domain", "eshop-payment-server",
            "eshop-e2e",
        )
        ArchitectureRules.settingsProjects(repositoryRoot).assert()
            .containsAllEntriesOf(ArchitectureRules.ESHOP.associate { it.name to it.dir })
        ArchitectureRules.wowSettingsProjects(repositoryRoot).assert()
            .containsAll(ArchitectureRules.ESHOP.map { it.name })
    }

    @Test
    fun `eShop domain modules should be its APIs and domains, not its servers or e2e tests`() {
        listOf(
            "eshop-catalog-api",
            "eshop-catalog-domain",
            "eshop-payment-api",
            "eshop-payment-domain",
        ).forEach {
            ArchitectureRules.isExampleDomain(it).assert().describedAs(it).isTrue()
        }
        listOf("eshop-catalog-server", "eshop-payment-server", "eshop-e2e", "quickstart").forEach {
            ArchitectureRules.isExample(it).assert().describedAs(it).isTrue()
            ArchitectureRules.isExampleDomain(it).assert().describedAs(it).isFalse()
        }
    }

    @Test
    fun `example domain rule should catch an eShop domain or API module reaching the runtime`(@TempDir root: File) {
        root.writeBuild(
            mapOf(
                "kernel" to "core/kernel",
                "runtime" to "core/runtime",
                "spring-boot" to "host/spring-boot",
                "eshop-catalog-api" to "examples/eshop/catalog/catalog-api",
                "eshop-catalog-domain" to "examples/eshop/catalog/catalog-domain",
                "eshop-catalog-server" to "examples/eshop/catalog/catalog-server",
                "eshop-payment-api" to "examples/eshop/payment/payment-api",
                "eshop-payment-domain" to "examples/eshop/payment/payment-domain",
                "eshop-e2e" to "examples/eshop/e2e",
            ),
            mapOf(
                "runtime" to listOf("kernel"),
                "spring-boot" to listOf("runtime"),
                "eshop-catalog-domain" to listOf("eshop-catalog-api", "kernel"),
                "eshop-catalog-server" to listOf("eshop-catalog-domain", "spring-boot"),
                "eshop-payment-api" to listOf("runtime"),
                "eshop-payment-domain" to listOf("eshop-payment-api", "kernel"),
                "eshop-e2e" to listOf("eshop-catalog-server", "runtime"),
            ),
        )
        ArchitectureRules.exampleDomainOnRuntimeViolations(root).assert().containsExactly(
            "eshop-payment-api reaches :runtime",
            "eshop-payment-domain reaches :runtime",
        )
    }

    @Test
    fun `compatibility check should catch a deprecation and a compat marker`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.RUNTIME.dir,
            "me/ahoo/wow/runtime/Old.kt",
            """
            package me.ahoo.wow.runtime

            @Deprecated("old")
            fun old() = Unit // compat(wow<10): kept for 9.x
            """.trimIndent(),
        )
        ArchitectureRules.compatibilityMarkers(root).assert().hasSize(2)
    }

    /**
     * Writes a settings script including [projects] (name to directory), the [wow] ones in its `//region wow`, and a
     * build script per project.
     */
    private fun File.writeBuild(
        projects: Map<String, String>,
        dependencies: Map<String, List<String>>,
        wow: Set<String> = emptySet(),
    ) {
        fun includes(names: Collection<String>) = names.joinToString("\n") { name ->
            "include(\":$name\")\nproject(\":$name\").projectDir = file(\"${projects.getValue(name)}\")"
        }
        File(this, "settings.gradle.kts").writeText(
            includes(projects.keys - wow) + "\n\n//region wow\n" + includes(wow) + "\n//endregion\n",
        )
        projects.forEach { (name, dir) ->
            File(this, dir).apply { mkdirs() }.resolve("build.gradle.kts").writeText(
                dependencies[name].orEmpty().joinToString("\n", "dependencies {\n", "\n}") {
                    "    implementation(project(\":$it\"))"
                },
            )
        }
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
