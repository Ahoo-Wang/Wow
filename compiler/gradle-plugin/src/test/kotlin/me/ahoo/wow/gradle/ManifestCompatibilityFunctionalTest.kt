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

    @TempDir
    lateinit var secondProjectDir: File

    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }

    private fun write(path: String, content: String, dir: File = projectDir) {
        File(dir, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent())
    }

    private fun writeCart(
        addItem: String,
        itemAdded: String,
        event: String = "ItemAdded",
        named: String = "",
        extraState: String = "",
        dir: File = projectDir,
    ) {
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

            $named
            data class $event($itemAdded)

            @AggregateRoot
            class Cart(private val state: CartState) {
                fun onCommand(command: AddItem): $event = $event(command.productId)
            }

            class CartState(val id: String) {
                var productId: String? = null
                $extraState

                fun onSourcing(event: $event) { productId = event.productId }
            }
            """,
            dir,
        )
    }

    private fun runner(vararg tasks: String, dir: File = projectDir): GradleRunner = GradleRunner.create()
        .withProjectDir(dir)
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

        val missing = runner("check")
            .withEnvironment(System.getenv() + ("CI" to "true"))
            .buildAndFail()
        missing.output.assert().contains(
            "project ':' has no Manifest baseline (${baseline.canonicalPath}): run updateWowManifestBaseline of project ':'",
        )

        runner(WowPlugin.UPDATE_BASELINE_TASK).build()
        baseline.readText().assert().contains("\"name\" : \"AddItem\"", "\"generatorRevision\" : 3")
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
        ).doesNotContain("finish the rollout")
        report.readText().assert().contains(
            "Manifest against its baseline: 0 unreadable, 0 breaking, 2 additive",
            "ADDITIVE contexts[shop].aggregates[cart].commands[AddItem].schema.note: optional field added",
            "ADDITIVE contexts[shop].aggregates[cart].events[ItemAdded].schema.at: optional field added",
        ).doesNotContain("finish the rollout")
        val addedUnscheduled = runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
        addedUnscheduled.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        addedUnscheduled.output.assert().doesNotContain("finish the rollout")
        File(projectDir, "build/wow/manifest-baseline.txt").readText().assert().doesNotContain("finish the rollout")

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

        // A pre-release of a major's first version keeps the line open: the event gives a field up, and it records.
        File(projectDir, "build.gradle.kts").apply { writeText(readText().replace("2.0.0", "3.0.0-alpha.1")) }
        writeCart(
            addItem = "val productId: String, val note: String? = null",
            itemAdded = "val productId: String",
            named = "@com.fasterxml.jackson.annotation.JsonIgnoreProperties(\"at\")",
        )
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
        baseline.writeText(baseline.readText().replace("\"generatorRevision\" : 3", "\"generatorRevision\" : 4"))
        runner("check").buildAndFail().output.assert()
            .contains(
                "was recorded by schema generator revision 4, but this build uses revision 3",
                "run updateWowManifestBaseline of project ':'",
            )
            .doesNotContain("breaking change")
        val updatedRevision = runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
        updatedRevision.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        updatedRevision.output.assert().contains("Schema generator revision changed from 4 to 3")
        baseline.readText().assert().contains("\"generatorRevision\" : 3")

        // Adding a nullable field to the aggregate's state without raising stateRevision warns on check and record
        // that untouched snapshots keep the earlier shape and report Wow-Freshness: behind until rewritten.
        writeCart(
            addItem = "val productId: String",
            itemAdded = "val productId: String",
            event = "ItemPut",
            extraState = "var note: String? = null",
        )
        val shapeNotice = "contexts[shop].aggregates[cart].snapshot.stateRevision: the state's JSON shape changed " +
            "at state revision 1: stored snapshots keep the earlier shape until their aggregates commit again or " +
            "are loaded past the cache, and snapshot queries answer Wow-Freshness: behind while any is left; leave " +
            "it if that will do, or write @AggregateRoot(stateRevision = 2) to have them written again"
        runner("check").buildAndFail().output.assert().contains(
            "The Manifest baseline of project ':' does not record the Manifest this build produces",
            "Warnings:\n  - $shapeNotice",
        )
        val recordedShape = runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
        recordedShape.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        recordedShape.output.assert().contains(shapeNotice)
        File(projectDir, "build/wow/manifest-baseline.txt").readText().assert().contains("ADDITIVE $shapeNotice")
    }

    @Test
    @Suppress("LongMethod") // End-to-end Gradle TestKit fixture for #8486, #8482 and #8837.
    fun `the gate should guard event field tombstones and scheduled command readability across majors`() {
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
        fun writeOrder(
            cancelFields: String,
            eventFields: String,
            cancelCall: String = """CancelOrder("timeout")""",
            revision: Int = 1,
            includeUpgrade: Boolean = false,
            line: String = "data class Line(val sku: String, val note: String = \"\")",
            cancelReading: String = "",
        ) {
            val revisionAnn = if (revision > 1) "@Revision($revision)" else ""
            val upgrade = if (includeUpgrade) {
                """
                @Upgrade(event = OrderPlaced::class, from = 1)
                fun upgrade(old: tools.jackson.databind.node.ObjectNode): tools.jackson.databind.node.ObjectNode = old
                """.trimIndent()
            } else {
                ""
            }
            write(
                "src/main/kotlin/sample/Order.kt",
                """
                package sample

                import me.ahoo.wow.api.annotation.AggregateRoot
                import me.ahoo.wow.api.annotation.BoundedContext
                import me.ahoo.wow.api.annotation.CreateAggregate
                import me.ahoo.wow.api.annotation.OnCommand
                import me.ahoo.wow.api.annotation.Revision
                import me.ahoo.wow.api.annotation.Upgrade
                import me.ahoo.wow.api.decide.DecideScope
                import me.ahoo.wow.api.schedule.ScheduleRule
                import com.fasterxml.jackson.annotation.JsonIgnoreProperties
                import kotlin.time.Duration.Companion.minutes

                @BoundedContext(name = "shop")
                object ShopContext

                @CreateAggregate
                data class PlaceOrder(val orderId: String)
                $cancelReading
                data class CancelOrder($cancelFields)

                $line

                $revisionAnn
                data class OrderPlaced($eventFields, val line: Line? = null)
                data class OrderCancelled(val reason: String, val line: Line? = null)

                $upgrade

                @AggregateRoot
                class Order(val id: String) {
                    @OnCommand(schedules = [CancelOrder::class])
                    fun onCommand(command: PlaceOrder, scope: DecideScope): OrderPlaced {
                        scope.schedule("timeout", ScheduleRule.after(5.minutes), $cancelCall)
                        return OrderPlaced(command.orderId)
                    }

                    fun onCommand(command: CancelOrder): OrderCancelled = OrderCancelled(command.reason)
                    fun onSourcing(event: OrderPlaced) = Unit
                    fun onSourcing(event: OrderCancelled) = Unit
                }
                """,
            )
        }

        val baseline = File(projectDir, WowPlugin.BASELINE_FILE)
        val build = File(projectDir, "build.gradle.kts")

        // Release 1.0.0: OrderPlaced(orderId, count: Int) + scheduled CancelOrder(reason: String).
        writeOrder(cancelFields = "val reason: String", eventFields = "val orderId: String, val count: Int = 0")
        runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
            .task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)

        // Release 2.0.0 (#10338): a field lost from the value type two events hold is refused at both places...
        build.writeText(build.readText().replace("""version = "1.0.0"""", """version = "2.0.0""""))
        val events = "contexts[shop].aggregates[order].events"
        val counted = "val orderId: String, val count: Int = 0"
        writeOrder("val reason: String", counted, line = "data class Line(val sku: String)")
        runner(WowPlugin.UPDATE_BASELINE_TASK, "-P$ALLOW_BREAKING", "-P$DISCARD_HISTORY").buildAndFail().output.assert()
            .contains(
                "refuses to record 2 change(s) to what its stored events and scheduled commands read, which no version",
                "  - $events[OrderPlaced].schema.line.note: ",
                "  - $events[OrderCancelled].schema.line.note: ",
                "or name \"note\" in @JsonIgnoreProperties on that class",
            )

        // ...and named once on that type, both pass. Removing count from OrderPlaced keeps it in $defs (x-wow-given-up).
        val named = "@JsonIgnoreProperties(\"note\") data class Line(val sku: String)"
        val given = "val orderId: String"
        writeOrder("val reason: String", given, line = "$named\n@JsonIgnoreProperties(\"count\")")
        runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
            .task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        baseline.readText().assert()
            .contains("\"x-wow-given-up\" : [ \"count\" ]")
            .doesNotContain("\"eventTombstones\"")

        // Release 3.0.0 (#8486, #10491): re-add optional count: String? at rev 1 -> UNREADABLE even on a new major!
        build.writeText(build.readText().replace("""version = "2.0.0"""", """version = "3.0.0""""))
        writeOrder("val reason: String", "val orderId: String, val count: String? = null", line = named)
        runner("check").buildAndFail().output.assert().contains(
            "change(s) to what its stored events and scheduled commands read, which no version and no flag allows",
            "contexts[shop].aggregates[order].events[OrderPlaced].schema.count",
            "'count' of ",
        )

        // Raising @Revision(2) with @Upgrade clears the given-up name on OrderPlaced and passes.
        writeOrder(
            cancelFields = "val reason: String",
            eventFields = "val orderId: String, val count: String? = null",
            revision = 2,
            includeUpgrade = true,
            line = named,
        )
        runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
            .task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        baseline.readText().assert()
            .contains("\"x-wow-given-up\" : [ \"note\" ]")
            .doesNotContain("\"x-wow-given-up\" : [ \"count\" ]")

        // Release 4.0.0 (#8482): adding a required field to scheduled CancelOrder -> UNREADABLE even on a new major!
        build.writeText(build.readText().replace("""version = "3.0.0"""", """version = "4.0.0""""))
        writeOrder(
            cancelFields = "val reason: String, val actor: String = \"sys\", val ticketId: String",
            eventFields = "val orderId: String, val count: String? = null",
            cancelCall = """CancelOrder("timeout", ticketId = "t1")""",
            revision = 2,
            includeUpgrade = true,
            line = named,
        )
        runner("check").buildAndFail().output.assert().contains(
            "leave the service's own stored history unreadable, which no version allows",
            "contexts[shop].aggregates[order].commands[CancelOrder].schema.ticketId",
            "pending timers holding shop.order.CancelOrder",
        )

        // #8837, #10339: a field added to the scheduled CancelOrder prints one rollout notice in the report and on the
        // console without failing the update, and removing it later keeps its name in the baseline (storedCommands)...
        val event = "val orderId: String, val count: String? = null"
        val revised = { cancelFields: String, reading: String ->
            writeOrder(cancelFields, event, revision = 2, includeUpgrade = true, line = named, cancelReading = reading)
        }
        val notice = "contexts[shop].aggregates[order].commands[CancelOrder].schema.note: optional field added; " +
            "until every node runs this release, an earlier one that sets or fires a timer of this command drops the " +
            "value (or rejects it when a timer fires into another context) instead of applying it: finish the rollout " +
            "before anything schedules it with the new value"
        revised("val reason: String, val note: String? = null", "")
        runner("check").buildAndFail().output.assert().contains("Warnings:\n  - $notice")
        File(projectDir, "build/wow/manifest-compatibility.txt").readText().assert().contains("ADDITIVE $notice")
        val addedScheduled = runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
        addedScheduled.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        addedScheduled.output.assert().contains(notice)
        File(projectDir, "build/wow/manifest-baseline.txt").readText().assert().contains("ADDITIVE $notice")
        build.writeText(build.readText().replace("""version = "4.0.0"""", """version = "5.0.0""""))
        // (#10338) ...once its class names it: the timers stored before hold a value no flag lets it drop unsaid.
        revised("val reason: String", "")
        runner(WowPlugin.UPDATE_BASELINE_TASK, "-P$ALLOW_BREAKING", "-P$DISCARD_HISTORY").buildAndFail().output.assert()
            .contains(
                "refuses to record 1 change(s) to what its stored events and scheduled commands read, which no version",
                "  - contexts[shop].aggregates[order].commands[CancelOrder].schema.note: pending timers holding " +
                    "shop.order.CancelOrder store 'note'",
                "add a new command for the new shape, or name \"note\" in @JsonIgnoreProperties on that class",
            )
        revised("val reason: String", "@JsonIgnoreProperties(\"note\")")
        runner(WowPlugin.UPDATE_BASELINE_TASK, "check").build()
            .task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        baseline.readText().assert().contains("\"x-wow-given-up\" : [ \"note\" ]").doesNotContain("\"storedCommands\"")

        // ...so it cannot come back at another type (or its former type), even on a new major.
        build.writeText(build.readText().replace("""version = "5.0.0"""", """version = "6.0.0""""))
        revised("val reason: String, val note: Int? = null", "")
        runner("check").buildAndFail().output.assert().contains(
            "change(s) to what its stored events and scheduled commands read, which no version and no flag allows",
            "contexts[shop].aggregates[order].commands[CancelOrder].schema.note",
            "'note' of ",
        )
    }

    @Test
    @Suppress("LongMethod") // End-to-end Gradle TestKit fixture for #9277 and #10428.
    fun `missing baseline should write and fail locally across fresh workspaces while passing on re-run`() {
        val gradleProps = """
            kotlin.compiler.execution.strategy=in-process
            org.gradle.jvmargs=-Xmx1g
        """.trimIndent()
        val baseBuild = """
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
        """.trimIndent()
        fun setupWorkspace(dir: File) {
            write("settings.gradle.kts", """rootProject.name = "shop"""", dir)
            write("gradle.properties", gradleProps, dir)
            write("build.gradle.kts", baseBuild, dir)
            writeCart(
                addItem = "val productId: String, val quantity: Int",
                itemAdded = "val productId: String",
                dir = dir,
            )
        }
        setupWorkspace(projectDir)
        val baseline = File(projectDir, WowPlugin.BASELINE_FILE)
        val localEnv = System.getenv() - "CI"
        val ciEnv = localEnv + ("CI" to "true")

        // 1. In CI, a missing baseline fails with its full path and is never created.
        val ciMissing = runner("check").withEnvironment(ciEnv).buildAndFail()
        ciMissing.output.assert().contains(
            "project ':' has no Manifest baseline (${baseline.canonicalPath}): run updateWowManifestBaseline of project ':'",
        )
        baseline.exists().assert().isFalse()

        // 2. Locally with explicit opt-out, a missing baseline fails with its full path without creating the file.
        write("build.gradle.kts", "$baseBuild\nwow { autoInitializeBaseline = false }\n")
        val disabled = runner("check").withEnvironment(localEnv).buildAndFail()
        disabled.output.assert().contains(
            "project ':' has no Manifest baseline (${baseline.canonicalPath}): run updateWowManifestBaseline of project ':'",
        )
        baseline.exists().assert().isFalse()

        // 3. Locally with default settings, the first build writes the missing baseline and fails naming its full path.
        write("build.gradle.kts", baseBuild)
        val firstLocal = runner("check", "--configuration-cache").withEnvironment(localEnv).buildAndFail()
        firstLocal.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        firstLocal.output.assert().contains(
            "project ':' had no Manifest baseline: wrote the initial baseline to ${baseline.canonicalPath}. " +
                "Review it, commit it, and run the build again.",
        )
        baseline.isFile.assert().isTrue()
        val initialContent = baseline.readText()
        initialContent.assert().contains("\"name\" : \"AddItem\"", "\"generatorRevision\" : 3").doesNotContain("1.0.0")

        // 4. Subsequent local build in the same workspace finds the file and passes without rewriting it.
        val secondLocal = runner("check", "--configuration-cache").withEnvironment(localEnv).build()
        secondLocal.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        baseline.readText().assert().isEqualTo(initialContent)

        // 5. Once a baseline exists, a domain change fails the gate and never overwrites the baseline.
        writeCart(
            addItem = "val productId: String, val quantity: Int, val note: String? = null",
            itemAdded = "val productId: String",
        )
        val drifted = runner("check").withEnvironment(localEnv).buildAndFail()
        drifted.output.assert()
            .contains("The Manifest baseline of project ':' does not record the Manifest this build produces")
            .doesNotContain("wrote the initial baseline")
        baseline.readText().assert().isEqualTo(initialContent)

        // 6. A second fresh workspace without CI and without a committed baseline fails too and leaves the file (#10428).
        setupWorkspace(secondProjectDir)
        val secondBaseline = File(secondProjectDir, WowPlugin.BASELINE_FILE)
        val freshFailure = runner("check", dir = secondProjectDir).withEnvironment(localEnv).buildAndFail()
        freshFailure.task(":${WowPlugin.CHECK_TASK}")?.outcome.assert().isEqualTo(TaskOutcome.FAILED)
        freshFailure.output.assert().contains(
            "project ':' had no Manifest baseline: wrote the initial baseline to ${secondBaseline.canonicalPath}. " +
                "Review it, commit it, and run the build again.",
        )
        secondBaseline.isFile.assert().isTrue()
    }
}
