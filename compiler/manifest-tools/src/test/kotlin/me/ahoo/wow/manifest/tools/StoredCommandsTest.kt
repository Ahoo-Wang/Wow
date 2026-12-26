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
 * Scheduled commands and once-scheduled markers (`storedCommands`) in [Baseline] (#8837, #8943, #10338, #10491):
 * a timer reads the body it stored with no revision and no `@Upgrade`, so a field its class gives up (`x-wow-given-up`
 * in `$defs`) never comes back at any type, and a command that leaves `schedules` keeps an empty `{ }` entry in
 * `storedCommands` so those checks stay on it for good.
 */
class StoredCommandsTest {
    enum class Scheduler { AGGREGATE, SAGA, NONE }

    class Release(
        val by: Scheduler,
        vararg val properties: Pair<String, Any?>,
        val name: String = ADD_ITEM,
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

    private class Build(directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
    }

    private fun releases(directory: File, releases: List<Release>): Build {
        val build = Build(directory)
        releases.forEachIndexed { index, release ->
            val manifest = release.manifest(VERSIONS[index])
            ManifestJson.write(manifest, build.current)
            if (index < releases.lastIndex) {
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
    fun `the gate should refuse a field a scheduled command's body gave up back at any shape`(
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
        }.message.assert().contains(refused.first())
        // The report keeps every change: the field back is unreadable, and not also an optional field added.
        build.report.readText().assert().contains(refused).doesNotContain("ADDITIVE")
        // Neither -PallowBreaking records it: it is the service's own stored history, not its contract.
        assertThrows<IllegalStateException> { build.record() }.message.assert().contains(refused.first())
    }

    @Test
    fun `a field given up is refused back whatever its type, and no flag records it`(@TempDir directory: File) {
        listOf(
            NULLABLE_STRING,
            mapOf("type" to listOf("string", "integer", "null")),
            NOTE_OBJECT,
        ).forEachIndexed { index, type ->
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
    fun `a scheduled command still in schedules gets no storedCommands entry even after giving up a field`(
        @TempDir directory: File,
    ) {
        val build = releases(
            directory,
            listOf(Release(AGG, NOTE to NULLABLE_STRING), GIVEN_UP, GIVEN_UP),
        )
        build.record()
        build.baseline.readText().assert().contains("\"x-wow-given-up\"").doesNotContain(STORED)
    }

    @Test
    fun `a scheduled command removed is refused as its timers no longer decode`(@TempDir directory: File) {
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
        Baseline.read(file).storedCommands.assert().isEqualTo(setOf(KEY))
        Baseline.read(file).legacy.assert().isNull()

        mapOf(
            "[]" to "at $STORED: expected a JSON object, got array",
            """{"$KEY":1}""" to "at $STORED.$KEY: expected a JSON object, got number",
            """{"$KEY":{"extra":1}}""" to "at $STORED.$KEY.extra: unexpected property (expected {})",
        ).forEach { (member, reason) ->
            file.writeText("""$head,"$STORED":$member}""")
            assertThrows<UnreadableBaselineException> { Baseline.read(file) }.reason.assert().isEqualTo(reason)
        }
    }

    @Test
    fun `entries should be written sorted as empty objects and read back as written`(@TempDir directory: File) {
        val file = File(directory, "baseline.json")
        val stored = setOf("shop.cart.Remove", KEY)
        Baseline.of(BASELINE, 10, storedCommands = stored).write(file)
        Baseline.read(file).storedCommands.assert().isEqualTo(stored)
        StoredCommands.write(stored).keys.toList().assert().containsExactly(KEY, "shop.cart.Remove")
        StoredCommands.write(stored)["shop.cart.Remove"].assert().isEqualTo(emptyMap<String, Any?>())
    }

    @Test
    fun `next should carry once-scheduled markers across generator revision changes and keep nothing when absent`() {
        val stored = Baseline.of(
            Release(AGG).manifest(VERSIONS[0]),
            10,
            storedCommands = setOf(KEY),
        )
        val current = Release(AGG).manifest(VERSIONS[1])
        StoredCommands.next(stored, current, emptyList()).assert().isEqualTo(setOf(KEY))
        StoredCommands.next(null, current, emptyList()).assert().isEmpty()
        val other = SchemaIntrospector.REVISION + 1
        StoredCommands.next(stored.copy(generatorRevision = other), current, emptyList()).assert().isEqualTo(setOf(KEY))
        val withoutPrior = Baseline.of(Release(AGG, NOTE to NULLABLE_STRING).manifest(VERSIONS[0]), 10, other)
        StoredCommands.next(withoutPrior, current, emptyList()).assert().isEmpty()
        val unscheduled = Release(Scheduler.NONE).manifest(VERSIONS[1])
        StoredCommands.next(withoutPrior, unscheduled, emptyList()).assert().isEqualTo(setOf(KEY))
        StoredCommands.next(stored, current.cart { it.copyWith(name = "basket") }, emptyList()).assert().isEmpty()
        StoredCommands.next(stored, current.context { it.copyWith(name = "store") }, emptyList()).assert().isEmpty()
    }

    @Test
    fun `once-scheduled markers and lostNames should survive a schema generator revision upgrade`(
        @TempDir directory: File,
    ) {
        val build = releases(
            directory,
            listOf(
                Release(AGG, NOTE to (NULLABLE_STRING + ("readOnly" to true))),
                Release(Scheduler.NONE),
                Release(Scheduler.NONE),
            ),
        )
        val beforeUpgrade = Baseline.read(build.baseline)
        beforeUpgrade.storedCommands.assert().isEqualTo(setOf(KEY))
        beforeUpgrade.lostNames.classes.assert().isEqualTo(mapOf("shop.AddItem" to setOf(NOTE)))

        // Simulate baseline recorded under an uncompared generator revision, then re-record under current revision.
        beforeUpgrade.copy(generatorRevision = SchemaIntrospector.REVISION + 1).write(build.baseline)
        ManifestTools.recordBaseline(build.current, build.baseline, false, build.recordReport, owner)
        Baseline.read(build.baseline).let { afterUpgrade ->
            afterUpgrade.generatorRevision.assert().isEqualTo(SchemaIntrospector.REVISION)
            afterUpgrade.storedCommands.assert().isEqualTo(setOf(KEY))
            afterUpgrade.lostNames.assert().isEqualTo(beforeUpgrade.lostNames)
        }
        ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner).assert().isZero()

        // Re-adding note after generator revision upgrade is still UNREADABLE!
        ManifestJson.write(Release(Scheduler.NONE, NOTE to NOTE_OBJECT).manifest(VERSIONS[3]), build.current)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner)
        }.message.assert().contains("$CART.commands[AddItem].schema.note")

        // Renaming the command via @Alias across a generator revision upgrade carries its storedCommands marker.
        Baseline.read(build.baseline).copy(generatorRevision = SchemaIntrospector.REVISION + 1).write(build.baseline)
        ManifestJson.write(Release(Scheduler.NONE, name = "PutItem").manifest(VERSIONS[3]), build.current)
        ManifestTools.recordBaseline(build.current, build.baseline, false, build.recordReport, owner)
        Baseline.read(build.baseline).storedCommands.assert().isEqualTo(setOf("shop.cart.PutItem"))
        Baseline.read(build.baseline).lostNames.assert().isEqualTo(beforeUpgrade.lostNames)
    }

    companion object {
        private const val ADD_ITEM = "AddItem"
        private const val NOTE = "note"
        private const val KEY = "shop.cart.AddItem"
        private const val STORED = Baseline.STORED_COMMANDS
        private const val UNREADABLE = "leave the service's own stored history unreadable, which no version allows"
        private val AGG = Scheduler.AGGREGATE
        private val GIVEN_UP = Release(AGG, NOTE to null)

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

        private fun refusedNote(command: String, field: String = NOTE) =
            "$CART.commands[$command].schema.$field: '$field' of"

        private fun row(name: String, refused: List<String>?, vararg releases: Release): Arguments =
            Arguments.of(name, releases.toList(), refused)

        @JvmStatic
        fun table(): List<Arguments> = refused() + refusedAcrossReleases() + controls()

        private fun refused(): List<Arguments> = listOf(
            row(
                "#8837: removed, then back at another type",
                listOf(refusedNote(ADD_ITEM)),
                Release(AGG, NOTE to NULLABLE_STRING),
                GIVEN_UP,
                Release(AGG, NOTE to NOTE_OBJECT),
            ),
            row(
                "removed as the command was renamed by @Alias, then back at another type",
                listOf(refusedNote("PutItem")),
                Release(AGG, NOTE to NULLABLE_STRING),
                Release(AGG, NOTE to null, name = "PutItem"),
                Release(AGG, NOTE to NOTE_OBJECT, name = "PutItem"),
            ),
            row(
                "removed in the release that stops scheduling it, then back at another type",
                listOf(refusedNote(ADD_ITEM)),
                Release(AGG, NOTE to NULLABLE_STRING),
                Release(Scheduler.NONE, NOTE to null),
                Release(Scheduler.NONE, NOTE to NOTE_OBJECT),
            ),
            row(
                "removed, kept through a release that stops scheduling it, then back at another type",
                listOf(refusedNote(ADD_ITEM)),
                Release(AGG, NOTE to NULLABLE_STRING),
                GIVEN_UP,
                Release(Scheduler.NONE, NOTE to null),
                Release(Scheduler.NONE, NOTE to NOTE_OBJECT),
            ),
        )

        private fun refusedAcrossReleases(): List<Arguments> = listOf(
            row(
                "removed, kept through a later rename by @Alias, then back at another type",
                listOf(refusedNote("PutItem")),
                Release(AGG, NOTE to NULLABLE_STRING),
                GIVEN_UP,
                Release(AGG, NOTE to null, name = "PutItem"),
                Release(AGG, NOTE to NOTE_OBJECT, name = "PutItem"),
            ),
            row(
                "scheduled by a saga: removed, then back at another type",
                listOf(refusedNote(ADD_ITEM)),
                Release(Scheduler.SAGA, NOTE to NULLABLE_STRING),
                Release(Scheduler.SAGA, NOTE to null),
                Release(Scheduler.SAGA, NOTE to NOTE_OBJECT),
            ),
            row(
                "a nested field removed, then back at another type",
                listOf("$CART.commands[AddItem].schema.line.price: 'price' of"),
                Release(AGG, "line" to schema("price" to nullable("number"), "sku" to STRING)),
                Release(AGG, "line" to givingUp("price" to null, "sku" to STRING)),
                Release(AGG, "line" to schema("price" to NULLABLE_STRING, "sku" to STRING)),
            ),
            row(
                "an object removed, then back with a required field",
                listOf("$CART.commands[AddItem].schema.line: 'line' of"),
                Release(AGG, "line" to schema("sku" to STRING)),
                Release(AGG, "line" to null),
                Release(AGG, "line" to nullableObject("sku" to STRING, "price" to STRING, required = listOf("price"))),
            ),
            row(
                "an object removed, then back, not nullable, with a required field: a client break besides",
                listOf(
                    "$CART.commands[AddItem].schema.line: 'line' of",
                    "$CART.commands[AddItem].schema.line: field added with a default that is not null",
                ),
                Release(AGG, "line" to schema("sku" to STRING)),
                Release(AGG, "line" to null),
                Release(AGG, "line" to schema("sku" to STRING, "price" to STRING, required = listOf("price"))),
            ),
        )

        private fun controls(): List<Arguments> = listOf(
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
