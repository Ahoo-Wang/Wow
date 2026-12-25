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
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.addItem
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.givingUp
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.subscription
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.StoredCommand
import me.ahoo.wow.manifest.tools.compat.StoredCommands
import me.ahoo.wow.manifest.tools.compat.UnreadableBaselineException
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/**
 * The fields a scheduled command's body lost, which the baseline keeps as it keeps an event's (#8837): a timer stores
 * the body (`wow.schedule.ScheduleSet`, the snapshot's schedules, the timer row) and reads it when it fires, with no
 * revision and no `@Upgrade`, so a field removed in one release and added back at another shape in a later one leaves
 * every timer stored before the removal holding a value of the former shape. Each row is a sequence of releases, each
 * recorded and passing the gate but the last, which the gate refuses or passes. The class that loses a field gives it up
 * by name, and then never reads it again, at its former type either (#10338); [Release.before] is one that did not.
 */
class StoredCommandsTest {
    /** Who schedules `AddItem` in a release: the cart's decide functions, a saga of the context, or nobody. */
    enum class Scheduler { AGGREGATE, SAGA, NONE }

    /**
     * One release: who schedules the command, its name, and its body's properties besides `productId`, one of no schema a
     * field it gives up; recorded as a Wow of [before] #10338 did, which asked no class to name the field it lost.
     */
    class Release(
        val by: Scheduler,
        vararg val properties: Pair<String, Any?>,
        val name: String = ADD_ITEM,
        val before: Boolean = false,
    ) {
        override fun toString(): String = "$name by $by ${properties.map { it.first }}"
    }

    private val owner = "project ':shop-server'"

    private fun Release.manifest(version: String): Manifest {
        val reference = listOf("shop.cart.$name")
        val renamed = BASELINE.addItem {
            if (name == ADD_ITEM) it else it.copyWith(name = name, aliases = listOf(ADD_ITEM), routes = emptyList())
        }
        return renamed
            .cart { it.copyWith(schedules = reference.takeIf { by == Scheduler.AGGREGATE }) }
            .subscription { it.copyWith(schedules = reference.takeIf { by == Scheduler.SAGA }) }
            .def(
                "shop.AddItem",
                givingUp("productId" to STRING, *properties, required = listOf("productId")) +
                    (CLASS_KEYWORD to "shop.AddItem"),
            )
            .copyWith(service = ServiceInfo("shop-service", version))
    }

    /** The files of one build. */
    private class Build(directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
    }

    /** Records and gates each of [releases] but the last, which it writes as the build's Manifest. */
    private fun releases(directory: File, releases: List<Release>): Build {
        val build = Build(directory)
        releases.forEachIndexed { index, release ->
            val manifest = release.manifest(VERSIONS[index])
            ManifestJson.write(manifest, build.current)
            if (release.before) {
                val lost = StoredCommands.next(Baseline.read(build.baseline), manifest, emptyList())
                Baseline.of(manifest, 10 + index, storedCommands = lost).write(build.baseline)
            } else if (index < releases.lastIndex) {
                ManifestTools.recordBaseline(build.current, build.baseline, false, build.recordReport, owner)
                ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner).assert().isZero()
            }
        }
        return build
    }

    private fun Build.record(discardHistory: Boolean = false) = ManifestTools.recordBaseline(
        current,
        baseline,
        allowBreaking = true,
        recordReport,
        owner,
        discardHistory = discardHistory,
    )

    @ParameterizedTest(name = "{0}")
    @MethodSource("table")
    fun `the gate should refuse a field a scheduled command's body lost back at a shape its stored value does not read`(
        @Suppress("UNUSED_PARAMETER") row: String,
        releases: List<Release>,
        refused: List<String>?,
        @TempDir directory: File,
    ) {
        val build = releases(directory, releases)
        if (refused == null) {
            build.record()
            ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner).assert().isZero()
            return
        }
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner)
        }.message.assert().contains(UNREADABLE, refused.first())
        // The report keeps every change: the field back is unreadable, and not also an optional field added.
        build.report.readText().assert().contains(refused).doesNotContain("ADDITIVE")
        // Neither -PallowBreaking records it: it is the service's own stored history, not its contract.
        assertThrows<IllegalStateException> { build.record() }.message.assert().contains(refused.first())
    }

    /** At its former type too, which a value stored before would read: what is given up is never read again. */
    @Test
    fun `a field given up is refused back whatever its type, and no flag records it`(@TempDir directory: File) {
        listOf(NULLABLE_STRING, NOTE_OBJECT).forEachIndexed { index, type ->
            val build = releases(
                File(directory, "$index"),
                listOf(Release(AGG, NOTE to NULLABLE_STRING), GIVEN_UP, Release(AGG, NOTE to type)),
            )
            val recorded = build.baseline.readText()
            listOf(
                { ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner) },
                { build.record(discardHistory = true) },
            ).forEach { run ->
                assertThrows<IllegalStateException> { run() }.message.assert().contains(
                    "read, which no version and no flag allows",
                    "$CART.commands[AddItem].schema.note: 'note' of shop.AddItem is not read as it was, though pending " +
                        "timers holding $KEY may store it",
                    "add a new command",
                )
            }
            build.baseline.readText().assert().isEqualTo(recorded)
        }
    }

    @Test
    fun `a field back at its former type leaves its command's entry with no field`(@TempDir directory: File) {
        val build = releases(
            directory,
            listOf(
                Release(AGG, NOTE to NULLABLE_STRING),
                Release(AGG, before = true),
                Release(AGG, NOTE to NULLABLE_STRING),
            ),
        )
        Baseline.read(build.baseline).storedCommands.assert().isEqualTo(
            mapOf(KEY to StoredCommand(mapOf(NOTE to NULLABLE_STRING))),
        )
        build.record()
        ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner).assert().isZero()
        Baseline.read(build.baseline).storedCommands.assert().isEqualTo(mapOf(KEY to StoredCommand()))
        build.baseline.readText().assert().contains("\"$STORED\" : {\n    \"$KEY\" : { }")
    }

    @Test
    fun `discardHistory should record a field back at another type and clear it`(@TempDir directory: File) {
        val build = releases(
            directory,
            listOf(
                Release(AGG, NOTE to NULLABLE_STRING),
                Release(AGG, before = true),
                Release(AGG, NOTE to NOTE_OBJECT),
            ),
        )
        build.record(discardHistory = true)
        ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner).assert().isZero()
        Baseline.read(build.baseline).storedCommands.assert().isEqualTo(mapOf(KEY to StoredCommand()))
    }

    @Test
    fun `a scheduled command that lost no field gets no entry`(@TempDir directory: File) {
        val build = releases(
            directory,
            listOf(Release(AGG, NOTE to NULLABLE_STRING), Release(AGG, NOTE to NULLABLE_STRING, "count" to STRING)),
        )
        build.record()
        build.baseline.readText().assert().doesNotContain(STORED)
    }

    /** Not this change's rule but #8482's, which keeps an entry from being dropped while its command is scheduled. */
    @Test
    fun `a scheduled command with an entry removed is refused as its timers no longer decode`(
        @TempDir directory: File,
    ) {
        val build = releases(directory, listOf(Release(AGG, NOTE to NULLABLE_STRING), GIVEN_UP, GIVEN_UP))
        ManifestJson.write(
            GIVEN_UP.manifest(VERSIONS[2]).cart { cart ->
                cart.copyWith(commands = cart.commands.filter { it.system }, schedules = null)
            },
            build.current,
        )
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner)
        }.message.assert().contains(
            UNREADABLE,
            "$CART.commands[AddItem]: scheduled command removed: pending timers holding $KEY can no longer decode",
        )
    }

    @Test
    fun `a baseline without storedCommands should read as none, and a malformed one should be refused`(
        @TempDir directory: File,
    ) {
        val file = File(directory, "baseline.json")
        val head = """{"format":1,"line":10,"generatorRevision":1,"contexts":[]"""
        file.writeText("$head}")
        Baseline.read(file).storedCommands.assert().isEmpty()
        file.writeText("""$head,"$STORED":{"$KEY":{}}}""")
        Baseline.read(file).storedCommands.assert().isEqualTo(mapOf(KEY to StoredCommand()))
        file.writeText("""$head,"$STORED":{"$KEY":{"fields":{"note":{"type":"string"}},"${'$'}defs":{"d":{}}}}}""")
        Baseline.read(file).storedCommands.assert().isEqualTo(
            mapOf(KEY to StoredCommand(mapOf(NOTE to STRING), mapOf("d" to emptyMap<String, Any?>()))),
        )
        // A field's schema may be a boolean, as any JSON Schema.
        file.writeText("""$head,"$STORED":{"$KEY":{"fields":{"note":true}}}}""")
        Baseline.read(file).storedCommands.assert().isEqualTo(mapOf(KEY to StoredCommand(mapOf(NOTE to true))))
        mapOf(
            "[]" to "at $STORED: expected a JSON object, got array",
            """{"$KEY":1}""" to "at $STORED.$KEY: expected a JSON object, got number",
            """{"$KEY":{"fields":[]}}""" to "at $STORED.$KEY.fields: expected a JSON object, got array",
            """{"$KEY":{"fields":{"note":"string"}}}""" to
                "at $STORED.$KEY.fields.note: expected a JSON Schema object or boolean, got string",
            """{"$KEY":{"${'$'}defs":[]}}""" to "at $STORED.$KEY.${'$'}defs: expected a JSON object, got array",
        ).forEach { (member, reason) ->
            file.writeText("""$head,"$STORED":$member}""")
            assertThrows<UnreadableBaselineException> { Baseline.read(file) }.reason.assert().isEqualTo(reason)
        }
    }

    @Test
    fun `entries should be written sorted, leaving out an empty part, and read back as written`(
        @TempDir directory: File,
    ) {
        val file = File(directory, "baseline.json")
        val stored = mapOf(
            "shop.cart.Remove" to StoredCommand(),
            KEY to StoredCommand(mapOf(NOTE to mapOf(REF to "#/\$defs/shop.Note")), mapOf("shop.Note" to STRING)),
        )
        Baseline.of(BASELINE, 10, storedCommands = stored).write(file)
        Baseline.read(file).storedCommands.assert().isEqualTo(stored)
        StoredCommands.write(stored).keys.toList().assert().containsExactly(KEY, "shop.cart.Remove")
        StoredCommands.write(stored)["shop.cart.Remove"].assert().isEqualTo(emptyMap<String, Any?>())
    }

    @Test
    fun `next should carry prior storedCommands across generator revision changes and keep nothing when absent`() {
        val stored = Baseline.of(
            Release(AGG).manifest(VERSIONS[0]),
            10,
            storedCommands = mapOf(KEY to StoredCommand(mapOf(NOTE to STRING))),
        )
        val current = Release(AGG).manifest(VERSIONS[1])
        StoredCommands.next(stored, current, emptyList()).assert().isEqualTo(stored.storedCommands)
        StoredCommands.next(null, current, emptyList()).assert().isEmpty()
        // Across a generator revision change, prior stored-command tombstones are preserved (#8944).
        val other = SchemaIntrospector.REVISION + 1
        StoredCommands.next(stored.copy(generatorRevision = other), current, emptyList())
            .assert().isEqualTo(stored.storedCommands)
        // Without prior tombstones, a generator revision change does not diff schemas across revisions.
        val withoutPrior = Baseline.of(Release(AGG, NOTE to NULLABLE_STRING).manifest(VERSIONS[0]), 10, other)
        StoredCommands.next(withoutPrior, current, emptyList()).assert().isEmpty()
        // A command leaving schedules during a generator revision change still gets a once-scheduled marker (#8943).
        val unscheduled = Release(Scheduler.NONE).manifest(VERSIONS[1])
        StoredCommands.next(withoutPrior, unscheduled, emptyList())
            .assert().isEqualTo(mapOf(KEY to StoredCommand()))
        StoredCommands.next(stored, current.cart { it.copyWith(name = "basket") }, emptyList()).assert().isEmpty()
        StoredCommands.next(stored, current.context { it.copyWith(name = "store") }, emptyList()).assert().isEmpty()
    }

    @Test
    fun `stored command tombstones and once-scheduled markers should survive a schema generator revision upgrade`(
        @TempDir directory: File,
    ) {
        val build = releases(
            directory,
            listOf(Release(AGG, NOTE to NULLABLE_STRING), GIVEN_UP, GIVEN_UP),
        )
        val beforeUpgrade = Baseline.read(build.baseline)
        beforeUpgrade.storedCommands.assert().isEqualTo(mapOf(KEY to StoredCommand(mapOf(NOTE to NULLABLE_STRING))))

        // Simulate baseline recorded under another schema generator revision, then re-record under current revision.
        beforeUpgrade.copy(generatorRevision = SchemaIntrospector.REVISION + 1).write(build.baseline)
        ManifestTools.recordBaseline(build.current, build.baseline, false, build.recordReport, owner)
        Baseline.read(build.baseline).let { afterUpgrade ->
            afterUpgrade.generatorRevision.assert().isEqualTo(SchemaIntrospector.REVISION)
            afterUpgrade.storedCommands.assert().isEqualTo(beforeUpgrade.storedCommands)
        }
        ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner).assert().isZero()

        // Re-adding note at an incompatible type after the generator revision upgrade is still UNREADABLE!
        ManifestJson.write(Release(AGG, NOTE to NOTE_OBJECT).manifest(VERSIONS[3]), build.current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner)
        }.message.assert().contains(UNREADABLE, NOTE_NARROWED)

        // Renaming the command via @Alias across a generator revision upgrade carries its storedCommands entry.
        Baseline.read(build.baseline).copy(generatorRevision = SchemaIntrospector.REVISION + 1).write(build.baseline)
        ManifestJson.write(Release(AGG, NOTE to null, name = "PutItem").manifest(VERSIONS[3]), build.current)
        ManifestTools.recordBaseline(build.current, build.baseline, false, build.recordReport, owner)
        Baseline.read(build.baseline).storedCommands.assert().isEqualTo(
            mapOf("shop.cart.PutItem" to StoredCommand(mapOf(NOTE to NULLABLE_STRING))),
        )
    }

    companion object {
        private const val ADD_ITEM = "AddItem"
        private const val NOTE = "note"
        private const val KEY = "shop.cart.AddItem"
        private const val STORED = Baseline.STORED_COMMANDS
        private const val REF = "\$ref"
        private const val UNREADABLE = "leave the service's own stored history unreadable, which no version allows"
        private val AGG = Scheduler.AGGREGATE
        private val GIVEN_UP = Release(AGG, NOTE to null)

        // Each release a new major: what a field back at another shape breaks of the contract a major allows.
        private val VERSIONS = listOf("10.1.0", "11.0.0", "12.0.0", "13.0.0", "14.0.0")

        private fun nullable(type: String) = mapOf("type" to listOf(type, "null"))

        private fun nullableObject(vararg properties: Pair<String, Any?>, required: List<String>) =
            schema(*properties, required = required) + ("type" to listOf("object", "null"))
        private val NULLABLE_STRING = nullable("string")
        private val NOTE_OBJECT = mapOf(
            "type" to listOf("object", "null"),
            "properties" to mapOf("text" to STRING),
            "required" to listOf("text"),
        )

        private fun narrowed(command: String, field: String, from: String, to: String) =
            "$CART.commands[$command].schema.$field: type narrowed from $from to $to: field '$field' was previously " +
                "removed from $command, so timers stored before its removal still hold its earlier value and no " +
                "longer read when they fire (a scheduled command has no revision or @Upgrade). Use a new field name, " +
                "or keep the former type"

        private val NOTE_NARROWED = narrowed(ADD_ITEM, NOTE, "[null, string]", "[null, object]")

        private fun row(name: String, refused: List<String>?, vararg releases: Release): Arguments =
            Arguments.of(name, releases.toList(), refused)

        @JvmStatic
        fun table(): List<Arguments> = refused() + refusedAcrossReleases() + controls()

        /** The sequences `main` records as an optional field added, which leave stored timers unreadable. */
        private fun refused(): List<Arguments> = listOf(
            row(
                "#8837: removed, then back at another type",
                listOf(NOTE_NARROWED),
                Release(AGG, NOTE to NULLABLE_STRING),
                GIVEN_UP,
                Release(AGG, NOTE to NOTE_OBJECT),
            ),
            row(
                "removed as the command was renamed by @Alias, then back at another type",
                listOf(narrowed("PutItem", NOTE, "[null, string]", "[null, object]")),
                Release(AGG, NOTE to NULLABLE_STRING),
                Release(AGG, NOTE to null, name = "PutItem"),
                Release(AGG, NOTE to NOTE_OBJECT, name = "PutItem"),
            ),
            row(
                "removed in the release that stops scheduling it, then back at another type",
                listOf(NOTE_NARROWED),
                Release(AGG, NOTE to NULLABLE_STRING),
                Release(Scheduler.NONE, NOTE to null),
                Release(Scheduler.NONE, NOTE to NOTE_OBJECT),
            ),
            row(
                "removed, kept through a release that stops scheduling it, then back at another type",
                listOf(NOTE_NARROWED),
                Release(AGG, NOTE to NULLABLE_STRING),
                GIVEN_UP,
                Release(Scheduler.NONE, NOTE to null),
                Release(Scheduler.NONE, NOTE to NOTE_OBJECT),
            ),
        )

        /** The same, with the entry carried through releases between the removal and the field's return. */
        private fun refusedAcrossReleases(): List<Arguments> = listOf(
            row(
                "removed, kept through a later rename by @Alias, then back at another type",
                listOf(narrowed("PutItem", NOTE, "[null, string]", "[null, object]")),
                Release(AGG, NOTE to NULLABLE_STRING),
                GIVEN_UP,
                Release(AGG, NOTE to null, name = "PutItem"),
                Release(AGG, NOTE to NOTE_OBJECT, name = "PutItem"),
            ),
            row(
                "removed, back at its type, removed again, then back at another type",
                listOf(NOTE_NARROWED),
                Release(AGG, NOTE to NULLABLE_STRING),
                Release(AGG, before = true),
                Release(AGG, NOTE to NULLABLE_STRING),
                GIVEN_UP,
                Release(AGG, NOTE to NOTE_OBJECT),
            ),
            row(
                "scheduled by a saga: removed, then back at another type",
                listOf(NOTE_NARROWED),
                Release(Scheduler.SAGA, NOTE to NULLABLE_STRING),
                Release(Scheduler.SAGA, NOTE to null),
                Release(Scheduler.SAGA, NOTE to NOTE_OBJECT),
            ),
            row(
                "a nested field removed, then back at another type",
                listOf(narrowed(ADD_ITEM, "line.price", "[null, number]", "[null, string]")),
                Release(AGG, "line" to schema("price" to nullable("number"), "sku" to STRING)),
                Release(AGG, "line" to givingUp("price" to null, "sku" to STRING)),
                Release(AGG, "line" to schema("price" to NULLABLE_STRING, "sku" to STRING)),
            ),
            row(
                "an object removed, then back with a required field its stored value lacks",
                listOf(
                    "$CART.commands[AddItem].schema.line.price: required field added: field 'line' was previously " +
                        "removed from AddItem, so timers stored before its removal",
                ),
                Release(AGG, "line" to schema("sku" to STRING)),
                Release(AGG, "line" to null),
                Release(AGG, "line" to nullableObject("sku" to STRING, "price" to STRING, required = listOf("price"))),
            ),
            row(
                "an object removed, then back, not nullable, with a required field: a client break besides",
                listOf(
                    "$CART.commands[AddItem].schema.line.price: required field added: field 'line' was previously " +
                        "removed from AddItem",
                    "$CART.commands[AddItem].schema.line: field added with a default that is not null",
                ),
                Release(AGG, "line" to schema("sku" to STRING)),
                Release(AGG, "line" to null),
                Release(AGG, "line" to schema("sku" to STRING, "price" to STRING, required = listOf("price"))),
            ),
        )

        /** The sequences whose stored value still reads: they pass before and after (#8837). */
        private fun controls(): List<Arguments> = listOf(
            row(
                "control: back at a wider type",
                null,
                Release(AGG, NOTE to NULLABLE_STRING),
                Release(AGG, before = true),
                Release(AGG, NOTE to mapOf("type" to listOf("string", "integer", "null"))),
            ),
            row(
                "control: back at its former type",
                null,
                Release(AGG, NOTE to NULLABLE_STRING),
                Release(AGG, before = true),
                Release(AGG, NOTE to NULLABLE_STRING),
            ),
            row(
                "control: a new field name at another type",
                null,
                Release(AGG, NOTE to NULLABLE_STRING),
                GIVEN_UP,
                Release(AGG, NOTE to null, "memo" to NOTE_OBJECT),
            ),
            row(
                "control: a command never scheduled",
                null,
                Release(Scheduler.NONE, NOTE to NULLABLE_STRING),
                Release(Scheduler.NONE),
                Release(Scheduler.NONE, NOTE to NOTE_OBJECT),
            ),
        )
    }
}
