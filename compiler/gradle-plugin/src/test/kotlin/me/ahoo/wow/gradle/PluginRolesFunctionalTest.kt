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
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile

/**
 * The three plugins by role (decision D363 ①), built with Gradle TestKit: the quickstart's single module, which applies
 * `me.ahoo.wow.service` alone; a domain module whose api module does not declare it; the integration test suite; and
 * a domain, its api and its service under Gradle's isolated projects, since no plugin configures another project; and
 * the KSP tasks of several modules, which may overlap.
 */
class PluginRolesFunctionalTest {
    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }

    private fun write(root: File, path: String, content: String) {
        File(root, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent())
    }

    /** The build file of the module at [path] (the root for an empty one), applying the Wow plugin [id]. */
    /** A module of the plugin [id]; a domain module's generated contract in [contractPackage]. */
    private fun module(
        root: File,
        path: String,
        id: String,
        dependencies: String = "",
        contractPackage: String? = null,
    ) {
        val compiler = if (id == WowPlugin.API_ID) {
            ""
        } else {
            "ksp(files(${classpath("wow-test.fixture.processorClasspath")}))"
        }
        write(
            root,
            if (path.isEmpty()) "build.gradle.kts" else "$path/build.gradle.kts",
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
            ${contractPackage?.let { "wow { contractPackage = \"$it\" }" }.orEmpty()}
            """,
        )
    }

    private fun settings(root: File, name: String, vararg modules: String) {
        write(
            root,
            "settings.gradle.kts",
            "rootProject.name = \"$name\"\n" + modules.joinToString("\n") { "include(\"$it\")" }
        )
        write(root, "gradle.properties", "kotlin.compiler.execution.strategy=in-process\norg.gradle.jvmargs=-Xmx1g")
    }

    /** The bank of the quickstart: its context ([context]), commands, events and account, in package [pkg] of [path]. */
    private fun bank(root: File, path: String, pkg: String = "bank", context: String = "bank") {
        val sources = if (path.isEmpty()) "src/main/kotlin/$pkg" else "$path/src/main/kotlin/$pkg"
        write(
            root,
            "$sources/Account.kt",
            """
            package $pkg

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "$context")
            object Bank

            @CreateAggregate
            data class OpenAccount(val owner: String)
            data class AccountOpened(val owner: String)

            @AggregateRoot
            class Account(private val state: AccountState) {
                fun onCommand(command: OpenAccount): AccountOpened = AccountOpened(command.owner)
            }

            class AccountState(val id: String) {
                var owner: String = ""
                    private set

                fun onSourcing(event: AccountOpened) { owner = event.owner }
            }
            """,
        )
    }

    private fun runner(root: File, vararg arguments: String): GradleRunner = GradleRunner.create()
        .withProjectDir(root)
        .withPluginClasspath()
        .withArguments(*arguments, "--offline", "--stacktrace")
        .forwardOutput()

    @Test
    fun `a single module should be its domain and its service with the service plugin alone`(@TempDir root: File) {
        settings(root, "bank")
        module(root, "", WowPlugin.SERVICE_ID, contractPackage = "bank")
        // One fact, one place: the module's contexts are hosted by bank-service, its contract and Manifest alike.
        File(root, "build.gradle.kts").appendText("\nwow { service = \"bank-service\" }\n")
        bank(root, "")
        val result = runner(
            root,
            // The gate needs a baseline: record it, then check against it.
            WowPlugin.UPDATE_BASELINE_TASK,
            "check",
            WowPlugin.MERGE_TASK,
            WowPlugin.OPENAPI_TASK,
            WowPlugin.GENERATE_CONTRACT_TASK,
            "jar",
            "--configuration-cache",
        ).build()
        result.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        val manifest = ManifestJson.read(File(root, "build/wow/manifest.json"))
        manifest.service.assert().isEqualTo(ServiceInfo("bank-service", "unspecified"))
        manifest.contexts.single().aggregates.single().name.assert().isEqualTo("account")
        File(root, "build/wow/openapi.json").isFile.assert().isTrue()
        ZipFile(File(root, "build/libs/bank.jar")).use { jar ->
            // The root project's fragment under its bounded context: independent of the checkout directory.
            jar.getEntry("${Manifest.FRAGMENT_DIRECTORY}/bank/${WowPlugin.ROOT_FRAGMENT}.json").assert().isNotNull()
            // The name the node runs under, or refuses to start: the build's, for the contexts it serves.
            val service = jar.getInputStream(jar.getEntry(ServiceRole.SERVICE_RESOURCE)).use { it.readBytes() }
            val expected = "{\n  \"format\" : 1,\n  \"name\" : \"bank-service\",\n  \"contexts\" : [ \"bank\" ]\n}\n"
            String(service).assert().isEqualTo(expected)
        }
        // No api module of its own: the contract of its context, for an api module to carry once it splits one out.
        ManifestJson.read(File(root, "build/wow/contract.json")).let { contract ->
            contract.contexts.map { it.name }.assert().containsExactly("bank")
            contract.service.assert().isEqualTo(ServiceInfo("bank-service"))
        }
    }

    @Test
    fun `a domain module whose classes are in an api module that does not declare it should name the line`(
        @TempDir root: File,
    ) {
        settings(root, "bank", "bank-api", "bank-domain")
        // The api module applies the api plugin but declares no domain module.
        module(root, "bank-api", WowPlugin.API_ID)
        write(
            root,
            "bank-api/src/main/kotlin/bankapi/Messages.kt",
            """
            package bankapi

            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class OpenAccount(val owner: String)
            data class AccountOpened(val owner: String)
            """,
        )
        module(
            root,
            "bank-domain",
            WowPlugin.ID,
            dependencies = """api(project(":bank-api"))""",
            contractPackage = "bankapi"
        )
        write(
            root,
            "bank-domain/src/main/kotlin/bank/Account.kt",
            """
            package bank

            import bankapi.AccountOpened
            import bankapi.OpenAccount
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext

            @BoundedContext(name = "bank")
            object Bank

            @AggregateRoot
            class Account(private val state: AccountState) {
                fun onCommand(command: OpenAccount): AccountOpened = AccountOpened(command.owner)
            }

            class AccountState(val id: String) {
                var owner: String = ""
                    private set

                fun onSourcing(event: AccountOpened) { owner = event.owner }
            }
            """,
        )
        runner(root, ":bank-domain:${WowPlugin.GENERATE_CONTRACT_TASK}").buildAndFail().output.assert().contains(
            "The contract of project ':bank-domain' reaches no api module",
            "context bank has its classes bankapi.AccountOpened, bankapi.OpenAccount in project ':bank-api'",
            "add dependencies { wowContract(project(\":bank-domain\")) }",
        )
    }

    @Test
    fun `the service plugin's integration test suite should run apart from check, with what the build script gives it`(
        @TempDir root: File,
    ) {
        settings(root, "bank")
        module(root, "", WowPlugin.SERVICE_ID)
        // The module's build script runs after its plugins, so it configures the suite they registered. JUnit and
        // fluent-assert are the catalog's, which the build resolves first for the fixtures (fixtureExternalClasspath).
        val junit = System.getProperty("wow-test.junit.version")
        val fluentAssert = System.getProperty("wow-test.fluent-assert.version")
        File(root, "build.gradle.kts").appendText(
            """

            testing {
                suites {
                    named<JvmTestSuite>("integrationTest") {
                        useJUnitJupiter("$junit")
                        dependencies {
                            implementation("me.ahoo.test:fluent-assert-core:$fluentAssert")
                        }
                    }
                }
            }
            """.trimIndent(),
        )
        bank(root, "")
        write(
            root,
            "src/integrationTest/kotlin/bank/AccountIT.kt",
            """
            package bank

            import me.ahoo.test.asserts.assert
            import org.junit.jupiter.api.Test

            class AccountIT {
                @Test
                fun opens() {
                    AccountState("a").owner.assert().isEmpty()
                }
            }
            """,
        )
        val check = runner(root, WowPlugin.UPDATE_BASELINE_TASK, "check").build()
        check.task(":test")?.outcome.assert().isNotNull()
        check.task(":${WowPlugin.INTEGRATION_TEST}").assert().isNull()
        val integration = runner(root, WowPlugin.INTEGRATION_TEST).build()
        integration.task(":${WowPlugin.INTEGRATION_TEST}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        File(root, "build/test-results/integrationTest/TEST-bank.AccountIT.xml").readText().assert()
            .contains("tests=\"1\"", "failures=\"0\"")
    }

    @Test
    fun `integration tests the build sets up before the plugin applies should stay the build's`(@TempDir root: File) {
        settings(root, "bank", "suite", "sources")
        // A suite of its own, as a convention plugin applied first would register it.
        write(
            root,
            "suite/build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("${WowPlugin.SERVICE_ID}") apply false
            }

            testing {
                suites {
                    register<JvmTestSuite>("integrationTest") {
                        targets.all {
                            testTask.configure { description = "Runs the build's own suite." }
                        }
                    }
                }
            }

            apply(plugin = "${WowPlugin.SERVICE_ID}")
            """,
        )
        // A source set and a test task of its own, as a root build's convention would set them up.
        write(
            root,
            "sources/build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("${WowPlugin.SERVICE_ID}") apply false
            }

            val integrationTest = sourceSets.create("integrationTest")
            tasks.register<Test>("integrationTest") {
                description = "Runs the build's own source set."
                testClassesDirs = integrationTest.output.classesDirs
                classpath = integrationTest.runtimeClasspath
            }

            apply(plugin = "${WowPlugin.SERVICE_ID}")
            """,
        )
        runner(root, "tasks", "--all").build().output.assert()
            .contains("suite:integrationTest - Runs the build's own suite.")
            .contains("sources:integrationTest - Runs the build's own source set.")
            .doesNotContain("Runs the container-backed integration tests.")
    }

    /** The documented three-module layout: the bank's api, domain and server modules. */
    private fun threeModules(root: File) {
        settings(root, "bank", "bank-api", "bank-domain", "bank-server")
        module(root, "bank-api", WowPlugin.API_ID, dependencies = """wowContract(project(":bank-domain"))""")
        write(
            root,
            "bank-api/src/main/kotlin/bankapi/Messages.kt",
            """
            package bankapi

            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class OpenAccount(val owner: String)
            data class AccountOpened(val owner: String)
            """,
        )
        module(
            root,
            "bank-domain",
            WowPlugin.ID,
            dependencies = """api(project(":bank-api"))""",
            contractPackage = "bankapi"
        )
        write(
            root,
            "bank-domain/src/main/kotlin/bank/Account.kt",
            """
            package bank

            import bankapi.AccountOpened
            import bankapi.OpenAccount
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext

            @BoundedContext(name = "bank")
            object Bank

            @AggregateRoot
            class Account(private val state: AccountState) {
                fun onCommand(command: OpenAccount): AccountOpened = AccountOpened(command.owner)
            }

            class AccountState(val id: String) {
                var owner: String = ""
                    private set

                fun onSourcing(event: AccountOpened) { owner = event.owner }
            }
            """,
        )
        module(root, "bank-server", WowPlugin.SERVICE_ID, dependencies = """implementation(project(":bank-domain"))""")
    }

    @Test
    fun `an incremental KSP round should keep each model's context, the context's file among its sources`(
        @TempDir root: File,
    ) {
        settings(root, "bank", "bank-domain")
        File(root, "gradle.properties").appendText("\nksp.incremental=true\nksp.incremental.log=true\n")
        module(root, "bank-domain", WowPlugin.ID)
        val sources = "bank-domain/src/main/kotlin/bank"
        write(
            root,
            "$sources/Bank.kt",
            """
            package bank

            import me.ahoo.wow.api.annotation.BoundedContext

            @BoundedContext(name = "bank")
            object Bank
            """,
        )
        write(
            root,
            "$sources/Account.kt",
            """
            package bank

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate
            data class OpenAccount(val owner: String)
            data class AccountOpened(val owner: String)

            @AggregateRoot
            class Account(private val state: AccountState) {
                fun onCommand(command: OpenAccount): AccountOpened = AccountOpened(command.owner)
            }

            class AccountState(val id: String) {
                var owner: String = ""
                    private set

                fun onSourcing(event: AccountOpened) { owner = event.owner }
            }
            """,
        )
        runner(root, ":bank-domain:kspKotlin").build()
        // An incremental round of the aggregate's file alone: the context's file is not one KSP found changed.
        File(root, "$sources/Account.kt").appendText("\n// changed\n")
        runner(root, ":bank-domain:kspKotlin").build()
        File(root, "bank-domain/build/generated/ksp/main/kotlin/bank/AccountModel.kt").readText().assert()
            .contains("fun accountModel(context: kotlin.String = \"bank\"")
        // KSP's own record: the model is an output of the context's file too, so it is regenerated with it.
        val outputs = File(root, "bank-domain/build/kspCaches/main/logs/kspSourceToOutputs.log").readLines()
        val ofBank = outputs.dropWhile { !it.endsWith("src/main/kotlin/bank/Bank.kt:") }.drop(1)
            .takeWhile { it.startsWith("    ") }
        ofBank.any { it.endsWith("bank/AccountModel.kt") }.assert().describedAs(outputs.joinToString("\n")).isTrue()
    }

    @Test
    fun `the KSP tasks of every module may overlap, and each still writes its fragment and its contract`(
        @TempDir root: File,
    ) {
        val contexts = listOf("bank", "shop", "mail", "post")
        settings(root, "bank", *contexts.map { "$it-domain" }.toTypedArray(), "bank-server")
        contexts.forEach { context ->
            module(root, "$context-domain", WowPlugin.ID, contractPackage = context)
            bank(root, "$context-domain", pkg = context, context = context)
        }
        module(
            root,
            "bank-server",
            WowPlugin.SERVICE_ID,
            dependencies = contexts.joinToString("\n") { "implementation(project(\":$it-domain\"))" },
        )
        // No build service holds them to one at a time: with --parallel, the modules' KSP runs may overlap in the
        // daemon, and each still resolves its class path and writes its whole part.
        val result = runner(
            root,
            ":bank-server:${WowPlugin.MERGE_TASK}",
            WowPlugin.GENERATE_CONTRACT_TASK,
            "--parallel",
        ).build()
        contexts.forEach { context ->
            result.task(":$context-domain:kspKotlin")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
            ManifestJson.read(File(root, "$context-domain/build/wow/contract.json")).contexts.map { it.name }.assert()
                .containsExactly(context)
        }
        ManifestJson.read(File(root, "bank-server/build/wow/manifest.json")).contexts.associate { context ->
            context.name to context.aggregates.map { it.name }
        }.assert().isEqualTo(contexts.associateWith { listOf("account") })
    }

    @Test
    fun `a domain, its api and its service should build under isolated projects`(@TempDir root: File) {
        threeModules(root)
        runner(
            root,
            ":bank-server:${WowPlugin.MERGE_TASK}",
            ":bank-api:${WowPlugin.CONTRACT_JAR_TASK}",
            "-Dorg.gradle.unsafe.isolated-projects=true",
        ).build()
        ManifestJson.read(File(root, "bank-server/build/wow/manifest.json")).contexts.map { it.name }.assert()
            .containsExactly("bank")
        ZipFile(File(root, "bank-api/build/libs/bank-api-contract.jar")).use { jar ->
            jar.getEntry("bankapi/BankContract.class").assert().isNotNull()
            jar.getEntry("META-INF/wow/contract.json").assert().isNotNull()
        }
    }

    @Test
    fun `every task should reuse the configuration cache, and a relocated build should take its outputs from the cache`(
        @TempDir directory: File,
    ) {
        val cache = File(directory, "build-cache").invariantSeparatorsPath
        val first = File(directory, "first")
        threeModules(first)
        File(first, "settings.gradle.kts").appendText("\nbuildCache { local { directory = file(\"$cache\") } }\n")
        // What a local build stores, CI takes: the gate's `CI` switch is in no cache key.
        val local = System.getenv() - "CI"
        // Every run stores what it builds in the cache, the second directory's build takes it from there.
        runner(
            first,
            ":bank-server:${WowPlugin.UPDATE_BASELINE_TASK}",
            "--configuration-cache",
            "--build-cache"
        ).withEnvironment(local).build()
        val tasks = arrayOf(
            ":bank-domain:${WowPlugin.GENERATE_FRAGMENT_TASK}",
            ":bank-domain:${WowPlugin.GENERATE_CONTRACT_TASK}",
            ":bank-api:${WowPlugin.ASSEMBLE_CONTRACT_TASK}",
            ":bank-api:${WowPlugin.GENERATE_CONTRACT_SOURCES_TASK}",
            ":bank-server:${WowPlugin.MERGE_TASK}",
            ":bank-server:${WowPlugin.OPENAPI_TASK}",
            ":bank-server:${WowPlugin.CHECK_TASK}",
        )
        runner(first, *tasks, "--configuration-cache", "--build-cache").withEnvironment(local).build().output.assert()
            .contains("Configuration cache entry stored")
        val again = runner(first, *tasks, "--configuration-cache", "--build-cache").withEnvironment(local).build()
        again.output.assert().contains("Configuration cache entry reused")
        tasks.forEach { again.task(it)?.outcome.assert().describedAs(it).isEqualTo(TaskOutcome.UP_TO_DATE) }

        // The same sources in another directory: each cacheable task's outputs come from the cache.
        val second = File(directory, "second")
        first.copyRecursively(second)
        File(second, ".gradle").deleteRecursively()
        second.walkTopDown().filter { it.isDirectory && it.name == "build" }.toList().forEach { it.deleteRecursively() }
        val relocated = runner(second, *tasks, "--build-cache").withEnvironment(local + ("CI" to "true")).build()
        tasks.forEach { relocated.task(it)?.outcome.assert().describedAs(it).isEqualTo(TaskOutcome.FROM_CACHE) }
    }
}
