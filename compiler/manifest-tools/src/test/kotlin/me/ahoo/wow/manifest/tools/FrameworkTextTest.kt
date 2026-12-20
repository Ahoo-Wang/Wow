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
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.DELETE
import me.ahoo.wow.manifest.tools.codegen.FrameworkText
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.BaselineDifference
import me.ahoo.wow.manifest.tools.compat.BaselineGate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The framework's own text, which a service's baseline need not equal (#9029, decision B). */
class FrameworkTextTest {
    private val owner = "project ':shop-server'"

    private class Service(directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        private val recordReport = File(directory, "build/report/baseline.txt")

        fun build(manifest: Manifest, version: String = "10.1.0") =
            ManifestJson.write(manifest.copyWith(service = ServiceInfo("shop-service", version)), current)

        fun record(manifest: Manifest, version: String = "10.1.0") {
            build(manifest, version)
            ManifestTools.recordBaseline(current, baseline, false, recordReport, "project ':shop-server'")
        }

        fun gate(): Int = ManifestTools.checkCompatibility(baseline, current, report, "project ':shop-server'")

        fun failure(): String = assertThrows<IllegalStateException> { gate() }.message.orEmpty()
    }

    private fun refused(
        description: String = "The command was refused.",
        status: Int = 409,
        retry: RetryAdvice = RetryAdvice.NONE,
        retryAfter: Int? = null,
    ): Manifest = BASELINE.copyWith(
        errors = listOf(ErrorManifest("wow.command.refused", status, description, retry, retryAfter)),
    )

    private fun withDelete(vararg members: Pair<String, Any?>): Manifest =
        BASELINE.copyWith(defs = BASELINE.defs + (DELETE to (BASELINE.defs.getValue(DELETE) as Map<*, *> + members)))

    @Test
    fun `a reworded framework error should pass the gate, be reported, and be rewritten by the next record`(
        @TempDir directory: File,
    ) {
        val service = Service(directory)
        service.record(refused())
        service.build(refused("The aggregate refused the command.", retry = RetryAdvice.SAME_REQUEST, retryAfter = 1))

        service.gate().assert().isZero()
        service.report.readText().assert().contains(
            "Framework text: 3 path(s) of baseline.json differ in the framework's own text alone",
            "which the baseline need not equal; the next updateWowManifestBaseline of $owner rewrites them:\n" +
                "  - errors[wow.command.refused].description: \"The command was refused.\" -> " +
                "\"The aggregate refused the command.\"\n",
            "  - errors[wow.command.refused].retry: (absent) -> ",
            "  - errors[wow.command.refused].retryAfter: (absent) -> 1\n",
        ).doesNotContain("Baseline differences")
        service.baseline.readText().assert().contains("The command was refused.")

        service.record(refused("The aggregate refused the command.", retry = RetryAdvice.SAME_REQUEST, retryAfter = 1))
        service.baseline.readText().assert().contains("The aggregate refused the command.")
            .doesNotContain("The command was refused.")
        service.gate().assert().isZero()
        service.report.readText().assert().doesNotContain("Framework text")
    }

    @Test
    fun `a framework error whose status moves should still fail`(@TempDir directory: File) {
        val service = Service(directory)
        service.record(refused())
        service.build(refused(status = 400), "10.2.0")

        service.failure().assert().contains(
            "1 breaking change(s) within its compatibility line 10",
            "errors[wow.command.refused]: status changed from 409 to 400",
        )
        // On an open line the break is allowed, and the status is still what the baseline must equal.
        service.build(refused(status = 400), "11.0.0-beta.1")
        service.failure().assert().contains("  - errors[wow.command.refused].status: 409 -> 400\n")
    }

    @Test
    fun `a system command's words should pass, and its shape still fail`(@TempDir directory: File) {
        val service = Service(directory)
        service.record(BASELINE)

        service.build(
            withDelete(
                "title" to "Delete",
                "description" to "Deletes the aggregate.",
                "properties" to mapOf("reason" to mapOf("type" to "string", "description" to "Why.")),
            ),
        )
        // A property added is a shape, which the comparison judges, the property's words with it.
        service.failure().assert().contains("commands[$DELETE].schema.reason: field added")
        service.report.readText().assert().contains("  - \$defs[$DELETE].properties: (absent) -> {\"reason\":")

        service.baseline.delete()
        service.record(withDelete("properties" to mapOf("reason" to mapOf("type" to "string"))))
        service.build(
            withDelete(
                "title" to "Delete",
                "description" to "Deletes the aggregate.",
                "properties" to mapOf("reason" to mapOf("type" to "string", "description" to "Why.")),
            ),
        )
        service.gate().assert().isZero()
        service.report.readText().assert().contains(
            "Framework text: 3 path(s)",
            "  - \$defs[$DELETE].properties.reason.description: (absent) -> \"Why.\"\n",
        )

        // A property named as an annotation keyword is a property: its removal is a shape.
        service.baseline.delete()
        service.record(withDelete("properties" to mapOf("title" to mapOf("type" to "string"))))
        service.build(withDelete("properties" to emptyMap<String, Any?>()))
        service.failure()
        val removed = "  - \$defs[$DELETE].properties.title: {\"type\":\"string\"} -> (absent)\n"
        service.report.readText().assert().contains(removed).doesNotContain("Framework text")
    }

    @Test
    fun `a system command's keywords that say how a value is read or written should still fail`(
        @TempDir directory: File,
    ) {
        val service = Service(directory)
        service.record(withDelete("properties" to mapOf("reason" to mapOf("type" to "string"))))
        listOf("readOnly" to true, "writeOnly" to true, "default" to "none", "deprecated" to true).forEach { keyword ->
            service.build(withDelete("properties" to mapOf("reason" to mapOf("type" to "string", keyword))))
            service.failure().assert().contains("  - \$defs[$DELETE].properties.reason.${keyword.first}: (absent) -> ")
        }
    }

    @Test
    fun `a baseline unequal to the build at no path the record writes should still be told stale`() {
        val recorded = Baseline.of(BASELINE.copyWith(requires = listOf("b", "a")), 10)
        val built = Baseline.of(BASELINE.copyWith(requires = listOf("a", "b")), 10)

        val none = emptyList<BaselineDifference>()
        BaselineGate.drift(recorded, built).assert().isEqualTo(none to none)
        BaselineGate.drift(built, built).assert().isEqualTo(null to none)
    }

    @Test
    fun `the service's own words should still fail`(@TempDir directory: File) {
        val service = Service(directory)
        val addItem = BASELINE.defs.getValue("shop.AddItem") as Map<*, *>
        service.record(BASELINE)
        service.build(
            BASELINE.copyWith(
                defs = BASELINE.defs + ("shop.AddItem" to (addItem + ("description" to "Adds."))),
            ),
        )

        service.failure().assert().contains("  - \$defs[shop.AddItem].description: (absent) -> \"Adds.\"\n")
            .doesNotContain("Only members the framework writes differ")
    }

    @Test
    fun `stripping should keep values, a service's codes and what it cannot read`() {
        val enum = listOf(mapOf("description" to "a value"))
        val tree = mapOf(
            "errors" to listOf(
                mapOf("code" to "shop.full", "description" to "kept"),
                mapOf("code" to "wow.x", "status" to 400, "description" to "dropped", "retry" to "after"),
                mapOf("status" to 500),
                "not an object",
            ),
            "\$defs" to mapOf(
                "wow.Cmd" to mapOf(
                    "description" to "dropped",
                    "enum" to enum,
                    "const" to mapOf("title" to "kept"),
                    "anyOf" to listOf(mapOf("title" to "dropped", "type" to "string")),
                    "properties" to mapOf("title" to mapOf("type" to "string", "description" to "dropped")),
                    "x-wow-note" to mapOf("description" to "kept"),
                    "readOnly" to true,
                    "patternProperties" to "not an object",
                ),
                "shop.Cmd" to mapOf("description" to "kept"),
            ),
            "line" to 10,
        )

        FrameworkText.strip(tree).assert().isEqualTo(
            mapOf(
                "errors" to listOf(
                    mapOf("code" to "shop.full", "description" to "kept"),
                    mapOf("code" to "wow.x", "status" to 400),
                    mapOf("status" to 500),
                    "not an object",
                ),
                "\$defs" to mapOf(
                    "wow.Cmd" to mapOf(
                        "enum" to enum,
                        "const" to mapOf("title" to "kept"),
                        "anyOf" to listOf(mapOf("type" to "string")),
                        "properties" to mapOf("title" to mapOf("type" to "string")),
                        "x-wow-note" to mapOf("description" to "kept"),
                        "readOnly" to true,
                        "patternProperties" to "not an object",
                    ),
                    "shop.Cmd" to mapOf("description" to "kept"),
                ),
                "line" to 10,
            ),
        )
        FrameworkText.strip(mapOf("errors" to "odd", "\$defs" to 1)).assert()
            .isEqualTo(mapOf("errors" to "odd", "\$defs" to 1))
    }
}
