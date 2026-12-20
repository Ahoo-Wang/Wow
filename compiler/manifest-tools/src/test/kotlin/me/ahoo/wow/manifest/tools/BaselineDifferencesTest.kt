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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.ADD_ITEM
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CONTEXT
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.TRANSFER_SPACE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.compat.BaselineDifferences
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** A stale baseline's failure names what the record would rewrite, classified or not (#9029). */
class BaselineDifferencesTest {
    private val owner = "project ':shop-server'"
    private val framework = "Only members the framework writes differ (its error codes, its wow.* schemas): most " +
        "likely the framework changed them with its version (a schema override of the service on a framework type " +
        "changes them too); run updateWowManifestBaseline of $owner to record them."

    private class Service(directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        private val recordReport = File(directory, "build/report/baseline.txt")

        fun build(manifest: Manifest, version: String = "10.1.0") =
            ManifestJson.write(manifest.copyWith(service = ServiceInfo("shop-service", version)), current)

        fun record(manifest: Manifest) {
            build(manifest)
            ManifestTools.recordBaseline(current, baseline, false, recordReport, "project ':shop-server'")
        }

        fun gate(): Int = ManifestTools.checkCompatibility(baseline, current, report, "project ':shop-server'")

        fun failure(): String = assertThrows<IllegalStateException> { gate() }.message.orEmpty()
    }

    private fun withErrors(vararg descriptions: Pair<String, String>): Manifest =
        BASELINE.copyWith(errors = descriptions.map { (code, description) -> ErrorManifest(code, 409, description) })

    @Test
    fun `a baseline whose only difference is an error's description should fail naming that path`(
        @TempDir directory: File,
    ) {
        val service = Service(directory)
        fun withCartFull(description: String) =
            BASELINE.context { it.copyWith(errors = listOf(ErrorManifest("shop.cart.full", 409, description))) }
        service.record(withCartFull("The cart is full."))
        service.build(withCartFull("The cart holds no more items."))

        service.failure().assert().contains(
            "(0 additive change(s), 0 breaking one(s)",
            "review the diff and commit it. The record would rewrite 1 path(s) of baseline.json:\n" +
                "  - $CONTEXT.errors[shop.cart.full].description: \"The cart is full.\" -> " +
                "\"The cart holds no more items.\"\n",
        ).doesNotContain("Only members the framework writes differ")
        service.report.readText().assert().contains(
            "Baseline differences: 1 path(s) of baseline.json that updateWowManifestBaseline of $owner would rewrite\n" +
                "  - $CONTEXT.errors[shop.cart.full].description: ",
        )
    }

    @Test
    fun `a system command's schema or the framework's error order should be told as the framework's`(
        @TempDir directory: File,
    ) {
        val service = Service(directory)
        val delete = "wow.lifecycle.DeleteAggregate"
        service.record(withErrors("wow.a" to "A", "wow.b" to "B"))
        service.build(
            withErrors("wow.b" to "B", "wow.a" to "A").copyWith(
                defs = BASELINE.defs + (delete to (BASELINE.defs.getValue(delete) as Map<*, *> + ("description" to "Deletes it."))),
            ),
        )

        service.failure().assert().contains(
            "  - errors: order changed: [\"wow.a\",\"wow.b\"] -> [\"wow.b\",\"wow.a\"]\n",
            "  - \$defs[$delete].description: (absent) -> \"Deletes it.\"\n",
            framework,
        )
    }

    @Test
    fun `a framework difference beside one of the service's own should not be told as the framework's`(
        @TempDir directory: File,
    ) {
        val service = Service(directory)
        service.record(withErrors("wow.command.refused" to "old"))
        service.build(withErrors("wow.command.refused" to "new").context { it.copyWith(description = "The shop.") })

        service.failure().assert().contains("errors[wow.command.refused].description", "$CONTEXT.description")
            .doesNotContain("Only members the framework writes differ")
    }

    @Test
    fun `two long values that part late should be shown from where they part`() {
        val sentence = "The command was refused by the aggregate, which named its reason. "
        val values = (1..20).map { "value$it" }
        val differences = BaselineDifferences.of(
            mapOf("description" to sentence, "enum" to values),
            mapOf("description" to sentence + "Retry later.", "enum" to values + "value21"),
        ).map { it.toString() }

        differences.assert().containsExactly(
            "description: …its reason. \" -> …its reason. Retry later.\"",
            "enum: …9\",\"value20\"] -> …9\",\"value20\",\"value21\"]",
        )
        val long = "x".repeat(5000)
        BaselineDifferences.of(mapOf("v" to long + "a"), mapOf("v" to long + "b")).single().text
            .assert().endsWith("(differ past the first 4096 characters)")
    }

    @Test
    fun `a difference of the service's own should not be told as the framework's`(@TempDir directory: File) {
        val service = Service(directory)
        service.record(BASELINE)
        service.build(BASELINE.context { it.copyWith(description = "The shop.") })

        service.failure().assert().contains("  - $CONTEXT.description: (absent) -> \"The shop.\"\n")
            .doesNotContain("Only members the framework writes differ")
    }

    @Test
    fun `the message should name ten paths and count the rest, which the report names every one of`(
        @TempDir directory: File,
    ) {
        val service = Service(directory)
        val codes = (1..12).map { "shop.code$it" }
        service.record(withErrors(*codes.map { it to "old" }.toTypedArray()))
        service.build(withErrors(*codes.map { it to "new" }.toTypedArray()))

        val message = service.failure()
        message.assert().contains(
            "The record would rewrite 12 path(s) of baseline.json:\n",
            "  - errors[shop.code10].description: \"old\" -> \"new\"\n" +
                "  … and 2 more, every one in compatibility.txt\n",
        ).doesNotContain("errors[shop.code11]").doesNotContain("Only members the framework writes differ")
        service.report.readText().assert().contains(
            "  - errors[shop.code11].description: \"old\" -> \"new\"\n",
            "  - errors[shop.code12].description: \"old\" -> \"new\"\n",
        ).doesNotContain("more, every one in")
    }

    @Test
    fun `a classified change should be named beside one the comparison does not classify`(@TempDir directory: File) {
        val service = Service(directory)
        service.record(BASELINE)
        service.build(
            BASELINE.cart {
                it.copyWith(
                    description = "A cart.",
                    commands = it.commands + SystemCommands.lifecycle("shop", "cart", TRANSFER_SPACE),
                )
            },
        )

        service.failure().assert().contains(
            "(1 additive change(s), 0 breaking one(s)",
            "  - $CART.description: (absent) -> \"A cart.\"\n",
            "  - $CART.commands[$TRANSFER_SPACE]: (absent) -> {\"name\":\"$TRANSFER_SPACE\"",
        )
    }

    @Test
    fun `entries that only trade places should be named as an order changed`(@TempDir directory: File) {
        val service = Service(directory)
        service.record(withErrors("shop.a" to "A", "shop.b" to "B"))
        service.build(withErrors("shop.b" to "B", "shop.a" to "A"))

        service.failure().assert().contains(
            "The record would rewrite 1 path(s) of baseline.json:\n" +
                "  - errors: order changed: [\"shop.a\",\"shop.b\"] -> [\"shop.b\",\"shop.a\"]\n",
        )
    }

    @Test
    fun `a new compatibility line with nothing else changed should be named`(@TempDir directory: File) {
        val service = Service(directory)
        service.record(BASELINE)
        service.build(BASELINE, "11.0.0")

        service.failure().assert().contains(
            "The record would rewrite 1 path(s) of baseline.json:\n  - line: 10 -> 11\n",
        )
    }

    @Test
    fun `a break's failure should leave the differences in the report`(@TempDir directory: File) {
        val service = Service(directory)
        service.record(BASELINE)
        service.build(BASELINE.cart { it.copyWith(commands = it.commands - ADD_ITEM) }, "10.2.0")

        service.failure().assert().contains("1 breaking change(s) within its compatibility line 10")
            .doesNotContain("The record would rewrite")
        service.report.readText().assert().contains(
            "Baseline differences: ",
            "  - $CART.commands[AddItem]: {\"name\":\"AddItem\"",
            "-> (absent)\n",
        )
    }

    @Test
    fun `a tree no name keys should still end in the gate's own message`(@TempDir directory: File) {
        val service = Service(directory)
        fun withExamples(vararg examples: Any?): Manifest = BASELINE.copyWith(
            defs = BASELINE.defs + ("shop.CartState" to (BASELINE.defs.getValue("shop.CartState") as Map<*, *> + ("examples" to examples.toList()))),
        )
        // Duplicate names and a mixed list: no name keys the entries, so they are walked by position.
        service.record(withExamples(mapOf("name" to "a", "v" to 1), mapOf("name" to "a", "v" to 2), 3))
        service.build(withExamples(mapOf("name" to "a", "v" to 1), mapOf("name" to "a", "v" to 4), 3, listOf(5)))

        service.failure().assert().contains(
            "does not record the Manifest this build produces",
            "  - \$defs[shop.CartState].examples[1].v: 2 -> 4\n",
            "  - \$defs[shop.CartState].examples[3]: (absent) -> [5]\n",
        )
    }

    @Test
    fun `a service with no version should be told on no line`(@TempDir directory: File) {
        val service = Service(directory)
        fun unversioned(manifest: Manifest) =
            ManifestJson.write(manifest.copyWith(service = ServiceInfo("shop-service")), service.current)
        unversioned(BASELINE)
        ManifestTools.recordBaseline(service.current, service.baseline, false, File(directory, "record.txt"), owner)
        unversioned(BASELINE.context { it.copyWith(description = "The shop.") })

        service.failure().assert().contains(
            "recorded on the line (none), built on (none);",
            "  - $CONTEXT.description: (absent) -> \"The shop.\"\n",
        )
    }

    @Test
    fun `the walk should fall back by position where one side cannot be keyed, and compare nested plain lists whole`() {
        val recorded = mapOf(
            "queries" to listOf(mapOf("model" to "snapshot", "x" to 1)),
            "items" to listOf(mapOf("name" to "a"), mapOf("name" to "b")),
            "matrix" to listOf(listOf(1, 2)),
            "half" to listOf(mapOf("in" to "query", "v" to 1)),
        )
        val built = mapOf(
            "queries" to listOf(mapOf("model" to "snapshot", "x" to 2)),
            "items" to listOf(mapOf("name" to "a"), mapOf("title" to "b")),
            "matrix" to listOf(listOf(1, 3)),
            "half" to listOf(mapOf("in" to "query", "v" to 2)),
        )

        BaselineDifferences.of(recorded, built).map { it.toString() }.assert().containsExactly(
            "queries[snapshot].x: 1 -> 2",
            "items[1].name: \"b\" -> (absent)",
            "items[1].title: (absent) -> \"b\"",
            "matrix[0]: [1,2] -> [1,3]",
            "half[0].v: 1 -> 2",
        )
        BaselineDifferences.of(mapOf("list" to listOf(mapOf("v" to 1), 2)), mapOf("list" to listOf(mapOf("v" to 1))))
            .map { it.toString() }.assert().containsExactly("list[1]: 2 -> (absent)")
    }

    @Test
    fun `the walk should escape control characters, and tell a value no type of JSON renders apart`() {
        val nullText = object {
            override fun toString(): String = "null"
        }
        BaselineDifferences.of(mapOf("t" to "a\u0001"), mapOf("t" to "b")).single().toString()
            .assert().isEqualTo("t: \"a\\u0001\" -> \"b\"")
        BaselineDifferences.of(mapOf("v" to null), mapOf("v" to nullText)).single().text
            .assert().startsWith("null -> null (null -> ")
        BaselineDifferences.report(emptyList(), "baseline.json", "update").assert().isEqualTo(
            "Baseline differences: no path of baseline.json differs as the record writes it, though the recorded " +
                "baseline and the build differ.\n",
        )
    }

    @Test
    fun `the walk should key routes and parameters as the change lines do, and compare plain lists whole`() {
        val recorded = mapOf(
            "routes" to listOf(mapOf("method" to "GET", "path" to "/a", "x" to 1)),
            "parameters" to listOf(
                mapOf("name" to "id", "in" to "path", "required" to true),
                mapOf("name" to "id", "in" to "query", "required" to false),
            ),
            "aliases" to listOf("A", "B"),
        )
        val built = mapOf(
            "routes" to listOf(mapOf("method" to "GET", "path" to "/a", "x" to 2)),
            "parameters" to listOf(
                mapOf("name" to "id", "in" to "path", "required" to true),
                mapOf("name" to "id", "in" to "query", "required" to true),
            ),
            "aliases" to listOf("A", "C"),
        )

        BaselineDifferences.of(recorded, built).map { it.toString() }.assert().containsExactly(
            "routes[GET /a].x: 1 -> 2",
            "parameters[query:id].required: false -> true",
            "aliases: [\"A\",\"B\"] -> [\"A\",\"C\"]",
        )
    }

    @Test
    fun `the walk should cut long values, tell a missing side and a type, and find nothing in equal trees`() {
        val long = "x".repeat(200)
        val recorded = mapOf<String, Any?>(
            "text" to long,
            "count" to 1,
            "gone" to null,
            "deep" to mapOf("k" to "v\n\"q\""),
        )
        val built = mapOf<String, Any?>("text" to "short", "count" to 1L, "deep" to mapOf("k" to "w"))

        val differences = BaselineDifferences.of(recorded, built).map { it.toString() }
        differences.assert().containsExactly(
            "text: \"${"x".repeat(BaselineDifferences.VALUE_BOUND - 2)}… -> \"short\"",
            "count: 1 -> 1 (Int -> Long)",
            "gone: null -> (absent)",
            "deep.k: \"v\\n\\\"q\\\"\" -> \"w\"",
        )
        BaselineDifferences.of(recorded, recorded).assert().isEmpty()
        BaselineDifferences.frameworkOnly(emptyList()).assert().isFalse()
        BaselineDifferences.message(emptyList(), "baseline.json", "compatibility.txt", "update").assert().isEqualTo(
            " No path of baseline.json differs as the record writes it, though the recorded baseline and the build " +
                "differ.",
        )
    }
}
