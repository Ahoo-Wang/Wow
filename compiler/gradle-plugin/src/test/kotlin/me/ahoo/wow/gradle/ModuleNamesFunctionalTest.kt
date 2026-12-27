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
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.tools.ManifestJson
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile

/**
 * Modules are named by bounded context and project path (decision D363 ②, finding G1, #5496, #11355):
 * `META-INF/wow/manifest/<context>/<module>.json`. Two domain modules both named `domain` in one build (`:orders:domain`
 * and `:billing:domain`) or across independent composite builds (`service-a`'s `:domain` and `service-b`'s `:domain`)
 * keep distinct fragments and provider classes, and the service merges all contexts cleanly. The service module has no
 * model of its own, so it contributes no fragment (D363 ①).
 */
class ModuleNamesFunctionalTest {
    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }

    private fun write(root: File, path: String, content: String) {
        File(root, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent())
    }

    private fun module(
        root: File,
        path: String,
        dependencies: String = "",
        id: String = WowPlugin.ID,
        group: String? = null,
    ) {
        val groupLine = group?.let { """group = "$it"""" }.orEmpty()
        write(
            root,
            "$path/build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("$id")
            }

            $groupLine

            repositories {
                ${FixtureRepositories.central}
                maven { url = uri("${System.getProperty("wow-test.fixture.repository")}") }
            }

            dependencies {
                implementation(files(${classpath("wow-test.fixture.compileClasspath")}))
                ksp(files(${classpath("wow-test.fixture.processorClasspath")}))
                wowTools(files(${classpath("wow-test.fixture.toolsClasspath")}))
                $dependencies
            }
            """,
        )
    }

    /** A domain module at [path] of the bounded [context], its classes in the package [pkg]. */
    private fun context(
        root: File,
        path: String,
        context: String,
        pkg: String = context,
        group: String? = null,
        aggregate: String = "Ledger",
    ) {
        module(root, path, group = group)
        write(
            root,
            "$path/src/main/kotlin/$pkg/$aggregate.kt",
            """
            package $pkg

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "$context")
            object ${aggregate}Context

            @CreateAggregate
            data class Open$aggregate(val name: String)
            data class ${aggregate}Opened(val name: String)

            @AggregateRoot
            class $aggregate(private val state: ${aggregate}State) {
                fun onCommand(command: Open$aggregate): ${aggregate}Opened = ${aggregate}Opened(command.name)
            }

            class ${aggregate}State(val id: String) {
                var name: String? = null

                fun onSourcing(event: ${aggregate}Opened) { name = event.name }
            }
            """,
        )
    }

    @Test
    fun `two modules of one name should keep a fragment each, and the service both contexts`(@TempDir root: File) {
        write(
            root,
            "settings.gradle.kts",
            """rootProject.name = "shop"; include(":orders:domain", ":billing:domain", ":orders-domain", ":app:server")""",
        )
        write(root, "gradle.properties", "kotlin.compiler.execution.strategy=in-process\norg.gradle.jvmargs=-Xmx1g")
        context(root, "orders/domain", "orders")
        context(root, "billing/domain", "billing")
        context(root, "orders-domain", "refunds")
        module(
            root,
            "app/server",
            id = WowPlugin.SERVICE_ID,
            dependencies = """
                implementation(project(":orders:domain"))
                implementation(project(":billing:domain"))
                implementation(project(":orders-domain"))
            """,
        )
        GradleRunner.create().withProjectDir(root).withPluginClasspath().forwardOutput()
            .withArguments(
                ":app:server:${WowPlugin.MERGE_TASK}",
                ":app:server:${WowPlugin.GENERATE_CONTRACT_TASK}",
                ":orders:domain:jar",
                ":billing:domain:jar",
                ":orders-domain:jar",
                "--offline",
            )
            .build()
        val manifest = ManifestJson.read(File(root, "app/server/build/wow/manifest.json"))
        manifest.contexts.map { it.name }.assert().containsExactly("billing", "orders", "refunds")
        manifest.service.assert().isEqualTo(ServiceInfo("app-server", "unspecified"))
        // The server has no model or processor of its own: no fragment, and an empty contract.
        File(root, "app/server/build/wow/manifest-fragment/${Manifest.FRAGMENT_DIRECTORY}").exists().assert().isFalse()
        ManifestJson.read(File(root, "app/server/build/wow/contract.json")).contexts.assert().isEmpty()
        mapOf(
            "orders/domain/build/libs/domain.jar" to "orders/orders/domain",
            "billing/domain/build/libs/domain.jar" to "billing/billing/domain",
            "orders-domain/build/libs/orders-domain.jar" to "refunds/orders-domain",
        ).forEach { (jarPath, fragment) ->
            ZipFile(File(root, jarPath)).use { jar ->
                jar.getEntry("${Manifest.FRAGMENT_DIRECTORY}/$fragment.json").assert().isNotNull()
            }
        }
    }

    @Test
    fun `two modules whose providers share a name and a package should be refused, naming both`(@TempDir root: File) {
        write(
            root,
            "settings.gradle.kts",
            """rootProject.name = "shop"; include(":orders:domain", ":orders-domain", ":server")"""
        )
        write(root, "gradle.properties", "kotlin.compiler.execution.strategy=in-process\norg.gradle.jvmargs=-Xmx1g")
        // Both keep their models in `orders` under context `orders`: both generate `orders.OrdersDomainModelProvider`.
        context(root, "orders/domain", "orders", pkg = "orders", aggregate = "Order")
        context(root, "orders-domain", "orders", pkg = "orders", aggregate = "Shipment")
        module(
            root,
            "server",
            id = WowPlugin.SERVICE_ID,
            dependencies = """
                implementation(project(":orders:domain"))
                implementation(project(":orders-domain"))
            """,
        )
        val result = GradleRunner.create().withProjectDir(root).withPluginClasspath().forwardOutput()
            .withArguments(":server:${WowPlugin.MERGE_TASK}", "--offline")
            .buildAndFail()
        result.output.assert().contains(
            "The model provider orders.OrdersDomainModelProvider is registered by project ':orders:domain' and " +
                "project ':orders-domain'",
        )
    }

    @Test
    fun `two included polyrepo builds both naming their domain module domain should merge cleanly (#11355)`(
        @TempDir root: File,
    ) {
        val serviceA = File(root, "service-a")
        val serviceB = File(root, "service-b")
        write(serviceA, "settings.gradle.kts", """rootProject.name = "service-a"; include(":domain")""")
        write(serviceB, "settings.gradle.kts", """rootProject.name = "service-b"; include(":domain")""")
        context(serviceA, "domain", "orders", pkg = "com.acme", group = "com.acme.orders", aggregate = "Order")
        context(serviceB, "domain", "billing", pkg = "com.acme", group = "com.acme.billing", aggregate = "Invoice")

        write(
            root,
            "settings.gradle.kts",
            """
            rootProject.name = "local-runner"
            includeBuild("service-a")
            includeBuild("service-b")
            include(":app")
            """,
        )
        write(root, "gradle.properties", "kotlin.compiler.execution.strategy=in-process\norg.gradle.jvmargs=-Xmx1g")
        module(
            root,
            "app",
            id = WowPlugin.SERVICE_ID,
            dependencies = """
                implementation("com.acme.orders:domain")
                implementation("com.acme.billing:domain")
            """,
        )
        GradleRunner.create().withProjectDir(root).withPluginClasspath().forwardOutput()
            .withArguments(
                ":app:${WowPlugin.MERGE_TASK}",
                ":service-a:domain:jar",
                ":service-b:domain:jar",
                "--offline"
            )
            .build()

        val manifest = ManifestJson.read(File(root, "app/build/wow/manifest.json"))
        manifest.contexts.map { it.name }.assert().containsExactly("billing", "orders")
        ZipFile(File(serviceA, "domain/build/libs/domain.jar")).use { jar ->
            jar.getEntry("${Manifest.FRAGMENT_DIRECTORY}/orders/domain.json").assert().isNotNull()
            jar.getInputStream(jar.getEntry(Manifest.MODEL_PROVIDERS)).reader().readText().trim().assert()
                .isEqualTo("com.acme.OrdersDomainModelProvider")
        }
        ZipFile(File(serviceB, "domain/build/libs/domain.jar")).use { jar ->
            jar.getEntry("${Manifest.FRAGMENT_DIRECTORY}/billing/domain.json").assert().isNotNull()
            jar.getInputStream(jar.getEntry(Manifest.MODEL_PROVIDERS)).reader().readText().trim().assert()
                .isEqualTo("com.acme.BillingDomainModelProvider")
        }
    }

    @Test
    fun `two included polyrepo builds generating one provider class should be refused, naming both builds (#11355)`(
        @TempDir root: File,
    ) {
        val serviceA = File(root, "service-a")
        val serviceB = File(root, "service-b")
        write(serviceA, "settings.gradle.kts", """rootProject.name = "service-a"; include(":domain")""")
        write(serviceB, "settings.gradle.kts", """rootProject.name = "service-b"; include(":domain")""")
        // `shop-2` + `domain` and `shop2` + `domain` have distinct fragments (`shop-2/domain.json` vs `shop2/domain.json`)
        // but both produce `com.acme.Shop2DomainModelProvider`: owners must carry buildTreePath so neither hides the other.
        context(serviceA, "domain", "shop-2", pkg = "com.acme", group = "com.acme.a", aggregate = "Order")
        context(serviceB, "domain", "shop2", pkg = "com.acme", group = "com.acme.b", aggregate = "Invoice")

        write(
            root,
            "settings.gradle.kts",
            """
            rootProject.name = "local-runner"
            includeBuild("service-a")
            includeBuild("service-b")
            include(":app")
            """,
        )
        write(root, "gradle.properties", "kotlin.compiler.execution.strategy=in-process\norg.gradle.jvmargs=-Xmx1g")
        module(
            root,
            "app",
            id = WowPlugin.SERVICE_ID,
            dependencies = """
                implementation("com.acme.a:domain")
                implementation("com.acme.b:domain")
            """,
        )
        val result = GradleRunner.create().withProjectDir(root).withPluginClasspath().forwardOutput()
            .withArguments(":app:${WowPlugin.MERGE_TASK}", "--offline")
            .buildAndFail()
        result.output.assert().contains(
            "The model provider com.acme.Shop2DomainModelProvider is registered by project ':service-a:domain' and " +
                "project ':service-b:domain': each module's provider is named after its bounded context and module " +
                "in the package its models share",
        )
        result.output.assert().contains("change one context's name")
    }
}
