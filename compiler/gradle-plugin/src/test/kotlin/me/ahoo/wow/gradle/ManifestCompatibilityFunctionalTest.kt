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
 * The Manifest gate on a single-module service built with the plugin (Gradle TestKit): `check` fails without a
 * baseline; the recorded baseline holds the compatibility line, not the version, so a new minor alone keeps it current;
 * an additive change fails until it is recorded, and a breaking one fails with the change's path within the line, each
 * naming `updateWowManifestBaseline`; `-Pwow.manifest.allowBreaking`, with no value, records a break within the
 * line; the next major records a break, and so does a pre-release of a major's first version. A change that leaves the
 * service's own stored history unreadable fails on every version, and only `-Pwow.manifest.discardHistory` records
 * it, naming each change in the build's log; it does not stand for `-Pwow.manifest.allowBreaking` (#8431).
 */
class ManifestCompatibilityFunctionalTest {
    private companion object {
        /** The flag as the pages spell it, written out: users type it. */
        const val ALLOW_BREAKING = "wow.manifest.allowBreaking"

        /** The flag that records a change leaving the service's own stored history unreadable, written out alike. */
        const val DISCARD_HISTORY = "wow.manifest.discardHistory"
    }

    @TempDir
    lateinit var projectDir: File

    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }

    private fun write(path: String, content: String) {
        File(projectDir, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent())
    }

    private fun writeCart(addItem: String, itemAdded: String, event: String = "ItemAdded") {
        write(
            "src/main/kotlin/sample/Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "shop")
            object ShopContext

            @CreateAggregate
            data class AddItem($addItem)

            data class $event($itemAdded)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: AddItem): $event = $event(command.productId)
            }

            class CartState(val id: String) {
                var productId: String? = null

                fun onSourcing(event: $event) { productId = event.productId }
            }
            """,
        )
    }

    private fun runner(vararg tasks: String): GradleRunner = GradleRunner.create()
        .withProjectDir(projectDir)
        .withPluginClasspath()
        .withArguments(*tasks, "--offline", "--stacktrace")
        .forwardOutput()

    @Test
    @Suppress("LongMethod") // The fixture and its builds.
    fun `the gate should need a baseline, record additive changes and fail breaking ones with their paths`() {
        write("settings.gradle.kts", """rootProject.name = "shop"""")
        write(
            "gradle.properties",
            """
            kotlin.compiler.execution.strategy=in-process
            org.gradle.jvmargs=-Xmx1g
            """,
        )
        write(
            "build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("me.ahoo.wow.service")
            }

            version = "1.0.0"

            repositories {
                ${FixtureRepositories.central}
                maven { url = uri("${System.getProperty("wow-test.fixture.repository")}") }
            }

            dependencies {
                implementation(files(${classpath("wow-test.fixture.compileClasspath")}))
                ksp(files(${classpath("wow-test.fixture.processorClasspath")}))
                wowTools(files(${classpath("wow-test.fixture.toolsClasspath")}))
            }
            """,
        )
        writeCart(addItem = "val productId: String, val quantity: Int", itemAdded = "val productId: String")
        val baseline = File(projectDir, WowPlugin.BASELINE_FILE)
        val report = File(projectDir, "build/wow/manifest-compatibility.txt")

        val missing = runner("check").buildAndFail()
        missing.output.assert().contains(
            "project ':' has no Manifest baseline (baseline.json): run updateWowManifestBaseline of project ':'",
        )

        runner(WowPlugin.UPDATE_BASELINE_TASK).build()
        baseline.readText().assert().contains("\"name\" : \"AddItem\"", "\"generatorRevision\" : 1")
            .doesNotContain("1.0.0")
        runner("check").build().task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)

        // A new version alone: the baseline records no version, so it stays current.
        File(projectDir, "build.gradle.kts").apply { writeText(readText().replace("1.0.0", "1.1.0")) }
        runner("check").build().task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)

        // An optional field of the command and a new field of the event keep the contract, but the baseline must
        // record them.
        writeCart(
            addItem = "val productId: String, val quantity: Int, val note: String? = null",
            itemAdded = "val productId: String, val at: Long = 0",
        )
        runner("check").buildAndFail().output.assert().contains(
            "The Manifest baseline of project ':' does not record the Manifest this build produces",
            "run updateWowManifestBaseline of project ':', review the diff and commit it",
        )
        report.readText().assert().contains(
            "Manifest against its baseline: 0 unreadable, 0 breaking, 2 additive",
            "ADDITIVE contexts[shop].aggregates[cart].commands[AddItem].schema.note: optional field added",
            "ADDITIVE contexts[shop].aggregates[cart].events[ItemAdded].schema.at: optional field added",
        )
        runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
            .task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)

        // A property with a default that is not null: a node of the release before refuses the command a newer node
        // admitted during a rollout, so within the line it is added only as nullable (#7534).
        writeCart(
            addItem = "val productId: String, val quantity: Int, val note: String? = null, val priority: Int = 0",
            itemAdded = "val productId: String, val at: Long = 0",
        )
        runner("check").buildAndFail().output.assert().contains(
            "The Manifest of project ':' has 1 breaking change(s) within its compatibility line 1 (version 1.1.0)",
            "  - contexts[shop].aggregates[cart].commands[AddItem].schema.priority: field added with a default that " +
                "is not null: a node of the earlier release refuses a command a newer node admitted",
            "declare it nullable with no default but null (Int? = null)",
        )
        runner(WowPlugin.UPDATE_BASELINE_TASK).buildAndFail().output.assert()
            .contains("project ':' refuses to record 1 breaking change(s) within its compatibility line 1")

        // The command loses its quantity: a client that sends it is refused.
        writeCart(
            addItem = "val productId: String, val note: String? = null",
            itemAdded = "val productId: String, val at: Long = 0",
        )
        val breaking = runner("check").buildAndFail()
        breaking.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        breaking.output.assert().contains(
            "The Manifest of project ':' has 1 breaking change(s) within its compatibility line 1 (version 1.1.0)",
            "  - contexts[shop].aggregates[cart].commands[AddItem].schema.quantity: field removed",
            "a break needs the service's next major version, then run updateWowManifestBaseline of project ':'",
        )
        // Nor does the baseline record it within the line.
        runner(WowPlugin.UPDATE_BASELINE_TASK).buildAndFail().output.assert()
            .contains("project ':' refuses to record 1 breaking change(s) within its compatibility line 1")
        // Unless the flag says so, written as the pages and the refusal write it, with no value; `=false` says no.
        runner(WowPlugin.UPDATE_BASELINE_TASK, "-P$ALLOW_BREAKING=false").buildAndFail().output.assert()
            .contains("project ':' refuses to record 1 breaking change(s) within its compatibility line 1")
        val allowed = runner(WowPlugin.UPDATE_BASELINE_TASK, "-P$ALLOW_BREAKING", "check").run()
        allowed.task(":${WowPlugin.UPDATE_BASELINE_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        allowed.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        File(projectDir, "build/wow/manifest-baseline.txt").readText().assert()
            .contains("With -P$ALLOW_BREAKING: recorded 1 breaking change(s) within the line")
        baseline.readText().assert().doesNotContain("\"quantity\"")

        // The next major may break: the baseline records it on the line 2.
        File(projectDir, "build.gradle.kts").apply { writeText(readText().replace("1.1.0", "2.0.0")) }
        runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
            .task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        baseline.readText().assert().contains("\"line\" : 2")

        // A pre-release of a major's first version keeps the line open: the event loses a field, and it records.
        File(projectDir, "build.gradle.kts").apply { writeText(readText().replace("2.0.0", "3.0.0-alpha.1")) }
        writeCart(addItem = "val productId: String, val note: String? = null", itemAdded = "val productId: String")
        runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
            .task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        baseline.readText().assert().contains("\"line\" : 3")

        // The event renamed without its old name kept, by the next major's pre-release: the records stored as
        // ItemAdded no longer load, which no version allows, nor the flag that allows a client's break (#8431).
        val build = File(projectDir, "build.gradle.kts")
        build.writeText(build.readText().replace("3.0.0-alpha.1", "4.0.0-SNAPSHOT"))
        writeCart(
            addItem = "val productId: String, val note: String? = null",
            itemAdded = "val productId: String",
            event = "ItemPut",
        )
        val removed = "contexts[shop].aggregates[cart].events[ItemAdded]: event removed: its stored records no " +
            "longer load, and an aggregate that holds one fails to load. List ItemAdded in " +
            "@AggregateRoot(retiredEvents) to retire it: its records are then skipped"
        runner("check").buildAndFail().output.assert().contains(
            "The Manifest of project ':' has 1 change(s) that leave the service's own stored history unreadable, " +
                "which no version allows:",
            "  - $removed",
            "run updateWowManifestBaseline of project ':' with -P$DISCARD_HISTORY.",
        )
        runner(WowPlugin.UPDATE_BASELINE_TASK, "-P$ALLOW_BREAKING").buildAndFail().output.assert().contains(
            "project ':' refuses to record 1 change(s) that leave the service's own stored history unreadable",
            "record it with -P$DISCARD_HISTORY.",
        )
        runner(WowPlugin.UPDATE_BASELINE_TASK, "-P$DISCARD_HISTORY=false").buildAndFail().output.assert()
            .contains("project ':' refuses to record 1 change(s) that leave the service's own stored history")
        // The person's word that the history is given up: recorded, and each change it gave up told in the build's log.
        val discarded = runner(WowPlugin.UPDATE_BASELINE_TASK, "-P$DISCARD_HISTORY", "check").build()
        discarded.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        discarded.output.assert().contains("With -P$DISCARD_HISTORY: recorded $removed")
        baseline.readText().assert().contains("\"line\" : 4", "\"name\" : \"ItemPut\"")
            .doesNotContain("\"name\" : \"ItemAdded\"")

        // Nor does it stand for the other: a client's break within the line still needs -Pwow.manifest.allowBreaking.
        build.writeText(build.readText().replace("4.0.0-SNAPSHOT", "4.1.0"))
        writeCart(addItem = "val productId: String", itemAdded = "val productId: String", event = "ItemPut")
        runner(WowPlugin.UPDATE_BASELINE_TASK, "-P$DISCARD_HISTORY").buildAndFail().output.assert()
            .contains("project ':' refuses to record 1 breaking change(s) within its compatibility line 4")

        // A baseline recorded by another schema generator revision reports the revision mismatch instead of breaks
        // and updates cleanly without breaking/discard flags (#8551).
        baseline.writeText(baseline.readText().replace("\"generatorRevision\" : 1", "\"generatorRevision\" : 2"))
        runner("check").buildAndFail().output.assert()
            .contains(
                "was recorded by schema generator revision 2, but this build uses revision 1",
                "run updateWowManifestBaseline of project ':'",
            )
            .doesNotContain("breaking change")
        val updatedRevision = runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
        updatedRevision.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        updatedRevision.output.assert().contains("Schema generator revision changed from 2 to 1")
        baseline.readText().assert().contains("\"generatorRevision\" : 1")
    }
}
