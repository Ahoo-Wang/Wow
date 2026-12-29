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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.ADD_ITEM
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.TRANSFER_SPACE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.ManifestTools.ALLOW_BREAKING
import me.ahoo.wow.manifest.tools.ManifestTools.DISCARD_HISTORY
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.UnreadableBaselineException
import me.ahoo.wow.manifest.tools.schema.MalformedSchemaException
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The baseline a service is held to ([Baseline]): the line a break needs, and the gate that reads it. */
class BaselinesTest {
    @Test
    fun `a break should need a later major, or a pre-release of a major's first version`() {
        Baseline.allowsBreaking(10, "10.1.0").assert().isFalse()
        Baseline.allowsBreaking(10, "10.0.1").assert().isFalse()
        Baseline.allowsBreaking(10, "10.1.0-rc.1").assert().isFalse()
        Baseline.allowsBreaking(10, "11.0.0").assert().isTrue()
        // Before a major's first release nothing is promised (decision D306): Wow's own 10.0.0 pre-releases.
        Baseline.allowsBreaking(10, "10.0.0-alpha.6").assert().isTrue()
        Baseline.allowsBreaking(null, "10.0.0-beta.1").assert().isTrue()
        // No version, or none to compare with: no break.
        Baseline.allowsBreaking(10, null).assert().isFalse()
        Baseline.allowsBreaking(null, "11.0.0").assert().isFalse()
        Baseline.allowsBreaking(10, "unspecified").assert().isFalse()
    }

    @Test
    fun `the gate should fail on no baseline, a break within the line and a stale baseline, naming the update`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val owner = "project ':shop-server'"
        fun gate() = ManifestTools.checkCompatibility(baseline, current, report, owner)
        fun record(allowBreaking: Boolean = false) =
            ManifestTools.recordBaseline(current, baseline, allowBreaking, recordReport, owner)
        fun build(manifest: Manifest, version: String) =
            ManifestJson.write(manifest.copyWith(service = ServiceInfo("shop-service", version)), current)
        val broken = BASELINE.cart { it.copyWith(commands = it.commands - ADD_ITEM) }
        val additive = BASELINE.cart {
            it.copyWith(commands = it.commands + SystemCommands.lifecycle("shop", "cart", TRANSFER_SPACE))
        }

        build(BASELINE, "10.1.0")
        assertThrows<IllegalStateException> { gate() }.message.assert().isEqualTo(
            "project ':shop-server' has no Manifest baseline (${baseline.absolutePath}): run updateWowManifestBaseline of " +
                "project ':shop-server' to record the Manifest this build produces, review it and commit it.",
        )
        record()
        Baseline.read(baseline).line.assert().isEqualTo(10)
        Baseline.read(baseline).generatorRevision.assert().isEqualTo(SchemaIntrospector.REVISION)
        Baseline.read(baseline).manifest.service.assert().isEqualTo(ServiceInfo("shop-service"))
        gate().assert().isZero()

        // A break within the line fails the gate, and the baseline refuses to record it.
        build(broken, "10.2.0")
        assertThrows<IllegalStateException> { gate() }.message.assert().contains(
            "The Manifest of project ':shop-server' has 1 breaking change(s) within its compatibility line 10 " +
                "(version 10.2.0):\n  - $CART.commands[AddItem]: command removed\n",
            // An alias keeps a renamed command's senders, not an event's readers (#7521).
            "keep a renamed command's old name as an alias and an event's name",
            "add a new event beside the old one",
            "a break needs the service's next major version, then run updateWowManifestBaseline of project ':shop-server'",
        ).doesNotContain(directory.path)
        assertThrows<IllegalStateException> { record() }.message.assert().contains(
            "project ':shop-server' refuses to record 1 breaking change(s) within its compatibility line 10",
            "for a pre-release, record it with -Pwow.manifest.allowBreaking",
        )

        // An additive change keeps the contract, but the baseline must record it.
        build(additive, "10.2.0")
        assertThrows<IllegalStateException> { gate() }.message.assert().contains(
            "The Manifest baseline of project ':shop-server' does not record the Manifest this build produces " +
                "(1 additive change(s), 0 breaking one(s) a new major or an open pre-release allows; recorded on " +
                "the line 10, built on 10;",
            "run updateWowManifestBaseline of project ':shop-server', review the diff and commit it.",
        )
        record()
        gate().assert().isZero()

        // The next major may break: the gate allows it, and the baseline records it on the new line.
        build(broken, "11.0.0")
        assertThrows<IllegalStateException> { gate() }.message.assert().contains("does not record the Manifest")
        report.readText().assert().contains("breaking changes allowed")
        record()
        Baseline.read(baseline).line.assert().isEqualTo(11)
        gate().assert().isZero()

        // A pre-release of a major's first version keeps the line open: a break passes and records.
        build(BASELINE, "11.0.0-beta.1")
        record()
        gate().assert().isZero()

        // Within a closed line, -Pwow.manifest.allowBreaking records a break, and the report says so.
        build(broken, "11.1.0")
        record(allowBreaking = true)
        recordReport.readText().assert().contains(
            "With -Pwow.manifest.allowBreaking: recorded 1 breaking change(s) within the line",
        )
    }

    @Test
    fun `a service with no version should record no line, and break nothing`(@TempDir directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val owner = "project ':shop-server'"
        fun gate() = ManifestTools.checkCompatibility(baseline, current, report, owner)
        fun record() = ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)

        ManifestJson.write(BASELINE.copyWith(service = ServiceInfo("shop-service")), current)
        record()
        baseline.readText().assert().doesNotContain("\"${Baseline.LINE}\"")
            .contains("\"${Baseline.GENERATOR_REVISION}\" : ${SchemaIntrospector.REVISION}")
        Baseline.read(baseline).line.assert().isNull()
        Baseline.read(baseline).generatorRevision.assert().isEqualTo(SchemaIntrospector.REVISION)
        recordReport.readText().assert().startsWith("Recorded on the compatibility line (none) (version (none))")
        gate().assert().isZero()
        report.readText().assert().contains("Compatibility line (none), version (none): breaking changes fail")

        val broken = BASELINE.cart { it.copyWith(commands = it.commands - ADD_ITEM) }
        ManifestJson.write(broken.copyWith(service = ServiceInfo("shop-service")), current)
        assertThrows<IllegalStateException> { gate() }.message.assert()
            .contains("has 1 breaking change(s) within its compatibility line (none) (version (none))")
        assertThrows<IllegalStateException> { record() }.message.assert()
            .contains("refuses to record 1 breaking change(s) within its compatibility line (none) (version (none))")
    }

    @Test
    fun `an unreadable baseline should fail with file and guidance, and allowBreaking should record anew over it`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val owner = "project ':shop-server'"
        ManifestJson.write(BASELINE.copyWith(service = ServiceInfo("shop-service", "10.1.0")), current)

        val damaged = mapOf(
            "empty" to "",
            "invalid JSON" to "{not json",
            "array root" to "[]",
            "null root" to "null",
            "empty object" to "{}",
            "wrong format" to """{"format":"9.0","generatorRevision":1,"contexts":[]}""",
            "non-integer line" to """{"format":"10.0","line":"ten","generatorRevision":1,"contexts":[]}""",
            "missing generatorRevision" to """{"format":1,"line":10,"contexts":[]}""",
            "non-integer generatorRevision" to """{"format":1,"generatorRevision":"one","contexts":[]}""",
            "zero generatorRevision" to """{"format":1,"generatorRevision":0,"contexts":[]}""",
            "negative generatorRevision" to """{"format":1,"generatorRevision":-1,"contexts":[]}""",
            "overflow generatorRevision" to """{"format":1,"generatorRevision":2147483648,"contexts":[]}""",
        )
        damaged.forEach { (kind, content) ->
            baseline.parentFile.mkdirs()
            baseline.writeText(content)
            assertThrows<IllegalStateException> {
                ManifestTools.checkCompatibility(baseline, current, report, owner)
            }.message.assert().describedAs("checkCompatibility on $kind")
                .contains("baseline.json", "Expected", "updateWowManifestBaseline", "-Pwow.manifest.allowBreaking")
            assertThrows<IllegalStateException> {
                ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
            }.message.assert().describedAs("recordBaseline on $kind")
                .contains("baseline.json", "Expected", "delete baseline.json", "-Pwow.manifest.allowBreaking")
            // Recording anew compares nothing, so it gives up what each flag guards: one alone does not (#8431).
            assertThrows<IllegalStateException> {
                ManifestTools.recordBaseline(current, baseline, true, recordReport, owner)
            }.message.assert().describedAs("recordBaseline with allowBreaking alone on $kind")
                .contains("-Pwow.manifest.allowBreaking -Pwow.manifest.discardHistory to record anew over it")
            ManifestTools.recordBaseline(current, baseline, true, recordReport, owner, discardHistory = true)
            recordReport.readText().assert().describedAs("report on $kind").contains(
                "With -Pwow.manifest.allowBreaking -Pwow.manifest.discardHistory: replaced unreadable baseline " +
                    "baseline.json",
            )
            ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
        }
    }

    @Test
    fun `a baseline with a wrong-type schema keyword or cyclic ref should refuse cleanly and allow recovery`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val owner = "project ':shop-server'"
        val valid = BASELINE.copyWith(service = ServiceInfo("shop-service", "10.1.0"))
        ManifestJson.write(valid, current)

        val badKeyword = BASELINE.copyWith(
            defs = BASELINE.defs + ("shop.AddItem" to mapOf("type" to "object", "allOf" to "not-a-list")),
        )
        Baseline.of(badKeyword, 10).write(baseline)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains(
            "baseline.json",
            "commands[AddItem].schema.allOf",
            "expected a JSON array",
            "string"
        )
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, false, recordReport, owner)
        }.message.assert().contains("baseline.json", "allOf", "-Pwow.manifest.allowBreaking")
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, true, recordReport, owner)
        }.message.assert().contains("-Pwow.manifest.allowBreaking -Pwow.manifest.discardHistory to record anew")
        ManifestTools.recordBaseline(current, baseline, true, recordReport, owner, discardHistory = true)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        val cyclic = BASELINE.copyWith(
            defs = BASELINE.defs + mapOf(
                "shop.AddItem" to mapOf("\$ref" to "#/\$defs/shop.Loop"),
                "shop.Loop" to mapOf("\$ref" to "#/\$defs/shop.AddItem"),
            ),
        )
        Baseline.of(cyclic, 10).write(baseline)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains(
            "has an unreadable Manifest baseline (baseline.json)",
            "commands[AddItem].schema",
            "Cyclic \$ref",
            "non-cyclic",
            "run updateWowManifestBaseline of project ':shop-server'",
        )
        ManifestTools.recordBaseline(current, baseline, true, recordReport, owner, discardHistory = true)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // A malformed schema in the current manifest (not the baseline) must never be bypassed by allowBreaking.
        assertRefusesMalformedCurrent(current) {
            ManifestTools.recordBaseline(current, baseline, true, recordReport, owner)
        }
    }

    private fun assertRefusesMalformedCurrent(current: File, action: () -> Unit) {
        val malformedCurrent = BASELINE.copyWith(
            service = ServiceInfo("shop-service", "10.1.0"),
            defs = BASELINE.defs + ("shop.AddItem" to mapOf("type" to "object", "allOf" to "bad-current")),
        )
        ManifestJson.write(malformedCurrent, current)
        assertThrows<IllegalArgumentException>(action).message.assert().contains(current.name, "allOf")

        val cyclicCurrent = BASELINE.copyWith(
            service = ServiceInfo("shop-service", "10.1.0"),
            defs = BASELINE.defs + mapOf(
                "shop.AddItem" to mapOf("\$ref" to "#/\$defs/shop.Loop"),
                "shop.Loop" to mapOf("\$ref" to "#/\$defs/shop.AddItem"),
            ),
        )
        ManifestJson.write(cyclicCurrent, current)
        assertThrows<MalformedSchemaException>(action).also { failure ->
            failure.source.assert().isEqualTo(current.name)
            failure.message.assert().contains(current.name, "Cyclic \$ref")
        }
    }

    @Test
    fun `a baseline with a wrong-type schema keyword fails the gate with the unreadable-baseline remedy`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val owner = "project ':shop-server'"
        ManifestJson.write(BASELINE.copyWith(service = ServiceInfo("shop-service", "10.1.0")), current)
        val wrongShape = BASELINE.copyWith(
            defs = BASELINE.defs + (
                "shop.AddItem" to linkedMapOf("properties" to "not an object", "type" to "object")
                ),
        )
        Baseline.of(wrongShape, 10).write(baseline)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.assert().contains(
            "project ':shop-server' has an unreadable Manifest baseline (baseline.json): Invalid JSON Schema in " +
                "baseline.json at contexts[shop].aggregates[cart].commands[AddItem].schema.properties: expected a " +
                "JSON object, got string. Expected a valid Manifest baseline JSON object",
            "run updateWowManifestBaseline of project ':shop-server'",
            "-Pwow.manifest.allowBreaking -Pwow.manifest.discardHistory",
        )
        ManifestTools.recordBaseline(current, baseline, true, recordReport, owner, discardHistory = true)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()

        // A malformed schema in the current manifest (not the baseline) is not blamed on the baseline.
        assertRefusesMalformedCurrent(current) {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }
    }

    @Test
    fun `a baseline of another generator revision should report the revision mismatch, and record what goes by name compared`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val owner = "project ':shop-server'"
        val otherRevision = SchemaIntrospector.REVISION + 1
        // Even with a change that would otherwise read as breaking on the same generator revision, a different
        // generator revision is reported as a revision mismatch rather than a list of breaks (#8551).
        val broken = BASELINE.cart { it.copyWith(commands = it.commands - ADD_ITEM) }
        Baseline.of(BASELINE, 10, generatorRevision = otherRevision).write(baseline)
        ManifestJson.write(broken.copyWith(service = ServiceInfo("shop-service", "10.2.0")), current)

        val failure = assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.orEmpty()
        failure.assert()
            .contains(
                "The Manifest baseline of project ':shop-server' (baseline.json) was recorded by schema generator " +
                    "revision $otherRevision, but this build uses revision ${SchemaIntrospector.REVISION}",
                "run updateWowManifestBaseline of project ':shop-server', review the diff and commit it.",
            )
            .doesNotContain("breaking change", "command removed", "unreadable")
        report.readText().assert().contains("schema generator revision $otherRevision")

        // What goes by name is still compared across the revision change: the removed command is refused within the
        // line without -Pwow.manifest.allowBreaking (#9835).
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, allowBreaking = false, report = recordReport, owner = owner)
        }.message.orEmpty().assert().contains("breaking change", "AddItem")
        val warnings = mutableListOf<String>()
        ManifestTools.recordBaseline(
            current,
            baseline,
            allowBreaking = true,
            report = recordReport,
            owner = owner,
            warn = { warnings += it },
        )
        val expectedNote = "Schema generator revision changed from $otherRevision to ${SchemaIntrospector.REVISION}: " +
            "recorded baseline.json comparing what goes by name with the earlier generator revision's, not its \$defs " +
            "schemas; review the diff."
        warnings.assert().containsExactly(expectedNote)
        recordReport.readText().assert().contains(
            "Schema generator revision ${SchemaIntrospector.REVISION}",
            expectedNote,
        )
        Baseline.read(baseline).let { recorded ->
            recorded.line.assert().isEqualTo(10)
            recorded.generatorRevision.assert().isEqualTo(SchemaIntrospector.REVISION)
        }
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    @Test
    fun `Baseline read decodes Long line values and exposes file and reason on UnreadableBaselineException`(
        @TempDir directory: File,
    ) {
        Baseline(BASELINE, 10).generatorRevision.assert().isEqualTo(SchemaIntrospector.REVISION)
        Baseline.of(BASELINE.copyWith(service = null), null).let { nameless ->
            nameless.manifest.service.assert().isNull()
            nameless.line.assert().isNull()
            nameless.generatorRevision.assert().isEqualTo(SchemaIntrospector.REVISION)
        }
        assertThrows<IllegalArgumentException> { Baseline.of(BASELINE, 10, generatorRevision = 0) }
        val file = File(directory, "baseline.json")
        file.writeText("""{"format":1,"line":2147483648,"generatorRevision":1,"contexts":[]}""")
        Baseline.read(file).let { decoded ->
            decoded.line.assert().isEqualTo(2147483648L.toInt())
            decoded.generatorRevision.assert().isEqualTo(1)
        }

        file.writeText("   ")
        val unreadable = assertThrows<UnreadableBaselineException> { Baseline.read(file) }
        unreadable.file.assert().isEqualTo(file)
        unreadable.reason.assert().isEqualTo("the file is empty")
        unreadable.cause.assert().isNull()

        file.writeText("{bad")
        val invalidJson = assertThrows<UnreadableBaselineException> { Baseline.read(file) }
        invalidJson.file.assert().isEqualTo(file)
        invalidJson.reason.assert().contains("invalid JSON")
        invalidJson.cause.assert().isNotNull()

        file.writeText("""{"format":"10.0","generatorRevision":1,"contexts":["not-an-object"]}""")
        val invalidManifest = assertThrows<UnreadableBaselineException> { Baseline.read(file) }
        invalidManifest.reason.assert().isNotEmpty()
        invalidManifest.cause.assert().isNotNull()
    }

    @Test
    fun `across a generator revision change, what goes by name is refused and a schema change is not compared (#9835)`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/baseline.txt")
        val owner = "project ':shop-server'"
        val revised = BASELINE.cart { cart -> cart.copyWith(events = cart.events.map { it.copyWith(revision = 2) }) }
        fun recordOver(earlier: Manifest, built: Manifest, flags: Boolean = false) {
            Baseline.of(earlier, 10, generatorRevision = SchemaIntrospector.REVISION + 1).write(baseline)
            ManifestJson.write(built.copyWith(service = ServiceInfo("shop-service", "10.2.0")), current)
            ManifestTools.recordBaseline(
                current,
                baseline,
                allowBreaking = flags,
                report = report,
                owner = owner,
                discardHistory = flags,
            )
        }
        val refused = mapOf(
            "an event removed" to (BASELINE to BASELINE.cart { it.copyWith(events = emptyList()) }),
            "an event's revision lowered" to (revised to BASELINE),
            "an aggregate removed" to (BASELINE to BASELINE.context { it.copyWith(aggregates = emptyList()) }),
        )
        refused.forEach { (case, change) ->
            val (earlier, built) = change
            assertThrows<IllegalStateException> { recordOver(earlier, built) }.message.orEmpty().assert()
                .describedAs(case).contains("refuses to record")
            recordOver(earlier, built, flags = true)
            Baseline.read(baseline).generatorRevision.assert().describedAs(case).isEqualTo(SchemaIntrospector.REVISION)
        }
        // A command timers stored, which the baseline no longer schedules, removed: unreadable, as on one revision.
        Baseline.of(BASELINE, 10, generatorRevision = SchemaIntrospector.REVISION + 1)
            .copy(storedCommands = setOf("shop.cart.AddItem")).write(baseline)
        ManifestJson.write(
            BASELINE.cart { it.copyWith(commands = it.commands - ADD_ITEM) }
                .copyWith(service = ServiceInfo("shop-service", "10.2.0")),
            current,
        )
        assertThrows<IllegalStateException> {
            ManifestTools.recordBaseline(current, baseline, allowBreaking = true, report = report, owner = owner)
        }.message.orEmpty().assert().contains("leave the service's own stored history unreadable", "AddItem")
        // Another generator's schemas are not compared: a field's type changed is recorded, as on main.
        val retyped = BASELINE.copyWith(
            defs = BASELINE.defs + ("shop.ItemAdded" to schema("productId" to mapOf("type" to "integer"))),
        )
        recordOver(BASELINE, retyped)
        Baseline.read(baseline).generatorRevision.assert().isEqualTo(SchemaIntrospector.REVISION)
        report.readText().assert().contains("Schema generator revision changed from", "not its \$defs schemas")
    }

    @Test
    @Suppress("LongMethod") // Every version line, flag and generator revision the notice is told on.
    fun `a moved state fingerprint warns on check and record across version lines, flags, and earlier generator revisions`(
        @TempDir directory: File,
    ) {
        val owner = "project ':shop-server'"
        val moved = BASELINE.cart { it.copyWith(state = it.state.copyWith(fingerprint = "b")) }
        val expectedNotice = "$CART.snapshot.stateRevision: the state's JSON shape changed at state revision 1: " +
            "stored snapshots keep the earlier shape until their aggregates commit again or are loaded past the " +
            "cache, and snapshot queries answer Wow-Freshness: behind while any is left; leave it if that will do, " +
            "or write @AggregateRoot(stateRevision = 2) to have them written again"
        val versions = listOf("10.1.0", "10.0.0-SNAPSHOT", "11.0.0")
        val flagCombos = listOf(false to false, true to false, false to true, true to true)

        versions.forEach { version ->
            flagCombos.forEach { (allowBreaking, discardHistory) ->
                val caseDir = File(directory, "$version-$allowBreaking-$discardHistory")
                val baseline = File(caseDir, "manifest/baseline.json")
                val current = File(caseDir, "build/manifest.json")
                val report = File(caseDir, "build/report/compatibility.txt")
                val recordReport = File(caseDir, "build/report/baseline.txt")
                Baseline.of(BASELINE, 10).write(baseline)
                ManifestJson.write(moved.copyWith(service = ServiceInfo("shop-service", version)), current)

                assertThrows<IllegalStateException> {
                    ManifestTools.checkCompatibility(baseline, current, report, owner)
                }.message.orEmpty().assert()
                    .describedAs("check on $version allowBreaking=$allowBreaking discardHistory=$discardHistory")
                    .contains("does not record the Manifest", "Warnings:\n  - $expectedNotice")

                val warnings = mutableListOf<String>()
                ManifestTools.recordBaseline(
                    current,
                    baseline,
                    allowBreaking,
                    recordReport,
                    owner,
                    discardHistory = discardHistory,
                    warn = { warnings += it },
                )
                warnings.assert()
                    .describedAs("record on $version allowBreaking=$allowBreaking discardHistory=$discardHistory")
                    .containsExactly(expectedNotice)
                ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
            }
        }

        // What one flag alone records comes beside the notice: a break of the state, and an event's history given up.
        val stateBroken = moved.def("shop.CartState", schema())
        val eventRemoved = moved.cart { it.copyWith(events = emptyList()) }
        listOf(
            Triple(ALLOW_BREAKING, stateBroken, "1 breaking change(s) within the line"),
            Triple(DISCARD_HISTORY, eventRemoved, "$CART.events[ItemAdded]: event removed"),
        ).forEach { (flag, built, recorded) ->
            assertNoticeBesideFlag(File(directory, flag), flag, built, recorded, expectedNotice)
        }

        // Earlier generator revision with a moved fingerprint: check reports generator mismatch; record warns of both.
        val earlierDir = File(directory, "earlier-generator")
        val baseline = File(earlierDir, "manifest/baseline.json")
        val current = File(earlierDir, "build/manifest.json")
        val report = File(earlierDir, "build/report/compatibility.txt")
        val recordReport = File(earlierDir, "build/report/baseline.txt")
        Baseline.of(BASELINE, 10, generatorRevision = SchemaIntrospector.REVISION - 1).write(baseline)
        ManifestJson.write(moved.copyWith(service = ServiceInfo("shop-service", "10.2.0")), current)

        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, report, owner)
        }.message.orEmpty().assert().contains("was recorded by schema generator revision")

        val warnings = mutableListOf<String>()
        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner, warn = { warnings += it })
        warnings.assert().anyMatch { it.startsWith("Schema generator revision changed from") }
            .contains(expectedNotice)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }

    /** At 10.1.0, only [flag] records [built]: the record reports what it [recorded] and still warns of [notice]. */
    private fun assertNoticeBesideFlag(
        directory: File,
        flag: String,
        built: Manifest,
        recorded: String,
        notice: String,
    ) {
        val owner = "project ':shop-server'"
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val warnings = mutableListOf<String>()
        fun record(given: String) = ManifestTools.recordBaseline(
            current,
            baseline,
            allowBreaking = given == ALLOW_BREAKING,
            report = recordReport,
            owner = owner,
            discardHistory = given == DISCARD_HISTORY,
            warn = { warnings += it },
        )
        Baseline.of(BASELINE, 10).write(baseline)
        ManifestJson.write(built.copyWith(service = ServiceInfo("shop-service", "10.1.0")), current)

        val other = if (flag == ALLOW_BREAKING) DISCARD_HISTORY else ALLOW_BREAKING
        assertThrows<IllegalStateException> { record(other) }.message.orEmpty().assert()
            .describedAs("record with $other").contains("refuses to record 1 ")
        warnings.assert().describedAs("record with $other").isEmpty()

        record(flag)
        val flagged = "With -P$flag: recorded $recorded"
        recordReport.readText().assert().describedAs("report with $flag").contains(flagged, "ADDITIVE $notice")
        warnings.filterNot { it.startsWith(flagged) }.assert().describedAs("warned with $flag").containsExactly(notice)
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }
}
