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
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.givingUp
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.subscription
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.StoredCommand
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/**
 * A command a baseline once scheduled stays a stored body for the gate after it leaves `schedules` (#8943): the timers
 * stored while it was scheduled still fire, so its removal, the removal of a former name, a narrowing of its body and a
 * removed field's return are judged as they are while it is scheduled (#8482, #8837). The baseline keeps an entry for
 * it from the record in which it leaves `schedules` ([StoredCommand]). Each row is a sequence of releases, one major
 * each, every one recorded and passing the gate but the last, which the gate refuses on every line or passes.
 */
class OnceScheduledCommandsTest {
    private val owner = "project ':shop-server'"

    /** The files of one build. */
    private class Build(directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        fun write(manifest: Manifest, index: Int) =
            ManifestJson.write(manifest.copyWith(service = ServiceInfo("shop-service", "${10 + index}.0.0")), current)

        fun record(owner: String, allowBreaking: Boolean = false, discardHistory: Boolean = false) =
            ManifestTools.recordBaseline(
                current,
                baseline,
                allowBreaking,
                recordReport,
                owner,
                discardHistory = discardHistory,
            )

        fun gate(owner: String): Int = ManifestTools.checkCompatibility(baseline, current, report, owner)
    }

    /** Records and gates each of [releases] but the last, which it writes as the build's Manifest. */
    private fun releases(directory: File, releases: List<Manifest>): Build {
        val build = Build(directory)
        releases.forEachIndexed { index, release ->
            build.write(release, index)
            if (index < releases.lastIndex) {
                build.record(owner)
                build.gate(owner).assert().isZero()
            }
        }
        return build
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("table")
    fun `the gate should judge a command that left schedules as a scheduled one`(
        @Suppress("UNUSED_PARAMETER") row: String,
        releases: List<Manifest>,
        refused: String?,
        @TempDir directory: File,
    ) {
        val build = releases(directory, releases)
        if (refused == null) {
            build.record(owner, allowBreaking = true)
            build.gate(owner).assert().isZero()
            return
        }
        assertThrows<IllegalStateException> { build.gate(owner) }.message.assert().contains(UNREADABLE, refused)
        // Neither -PallowBreaking records it: it is the service's own stored history, not its contract.
        assertThrows<IllegalStateException> { build.record(owner, allowBreaking = true) }
            .message.assert().contains(refused)
    }

    @Test
    fun `an unchanged service's baseline, recorded with no entry, passes and is not rewritten`(
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        // A baseline main recorded: the cart schedules AddItem, and no storedCommands.
        build.write(release(scheduled = true, NOTE to NULLABLE_STRING), 0)
        build.record(owner)
        val recorded = build.baseline.readText()
        recorded.assert().doesNotContain(Baseline.STORED_COMMANDS)
        // The first build after upgrading Wow: the same service, at the same version.
        build.write(release(scheduled = true, NOTE to NULLABLE_STRING), 0)
        build.gate(owner).assert().isZero()
        build.record(owner)
        build.baseline.readText().assert().isEqualTo(recorded)
    }

    @Test
    fun `the record that unschedules a command adds its entry, which stays the same until it is removed`(
        @TempDir directory: File,
    ) {
        val build = releases(
            directory,
            listOf(
                release(scheduled = true, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING),
                release(scheduled = true, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING),
            ),
        )
        build.record(owner)
        Baseline.read(build.baseline).storedCommands.assert().isEqualTo(mapOf(KEY to StoredCommand()))
        build.baseline.readText().assert().contains("\"${Baseline.STORED_COMMANDS}\" : {\n    \"$KEY\" : { }")
        // Given up with -PdiscardHistory, its removal records and drops the entry.
        build.write(release(scheduled = false, gone = true), 5)
        build.record(owner, allowBreaking = true, discardHistory = true)
        build.gate(owner).assert().isZero()
        build.baseline.readText().assert().doesNotContain(Baseline.STORED_COMMANDS)
    }

    @Test
    fun `a command still scheduled is refused in the words it was before`(@TempDir directory: File) {
        val path = "$CART.commands[AddItem]"
        mapOf(
            release(scheduled = true, gone = true) to
                "$path: scheduled command removed: pending timers holding $KEY can no longer decode their command " +
                "when they fire. Keep the command, or if it was renamed keep its former name with @Alias(\"AddItem\")",
            release(scheduled = true) to
                "$path.aliases: scheduled command alias PutItem removed: pending timers holding shop.cart.PutItem can " +
                "no longer decode their command when they fire. Keep it with @Alias(\"PutItem\")",
            release(scheduled = true, NOTE to NOTE_OBJECT, aliases = listOf("PutItem")) to
                "$path.schema.note: type narrowed from [null, string] to [null, object]: pending timers holding $KEY " +
                "can no longer decode their stored command body (scheduled commands have no revision or @Upgrade). " +
                "Keep the field optional or give it a default, or keep the former type",
        ).entries.forEachIndexed { index, (last, refused) ->
            val first = release(scheduled = true, NOTE to NULLABLE_STRING, aliases = listOf("PutItem"))
            val build = releases(File(directory, "$index"), listOf(first, last))
            assertThrows<IllegalStateException> { build.gate(owner) }.message.assert().contains("  - $refused\n")
        }
    }

    companion object {
        private const val KEY = "shop.cart.AddItem"
        private const val NOTE = "note"
        private const val UNREADABLE = "leave the service's own stored history unreadable, which no version allows"
        private val NULLABLE_STRING = mapOf("type" to listOf("string", "null"))
        private val NOTE_OBJECT = mapOf(
            "type" to listOf("object", "null"),
            "properties" to mapOf("text" to STRING),
            "required" to listOf("text"),
        )
        private const val FORMER = "timers stored while it was scheduled, which may still be pending, holding"

        /**
         * The service: the cart schedules `AddItem` when [scheduled] (its saga does, [bySaga]), whose name is [name]
         * with [aliases], whose body holds `productId` and [properties] ([required] among them; one of no schema
         * it gives up), and which is gone when [gone].
         */
        private fun release(
            scheduled: Boolean,
            vararg properties: Pair<String, Any?>,
            name: String = "AddItem",
            aliases: List<String> = emptyList(),
            required: List<String> = emptyList(),
            gone: Boolean = false,
            bySaga: Boolean = false,
        ): Manifest = BASELINE
            .addItem { it.copyWith(name = name, aliases = aliases) }
            .cart { cart ->
                cart.copyWith(
                    commands = cart.commands.filter { !gone || it.system },
                    schedules = listOf("shop.cart.$name").takeIf { scheduled && !bySaga },
                )
            }
            .subscription { it.copyWith(schedules = listOf("shop.cart.$name").takeIf { scheduled && bySaga }) }
            .def(
                "shop.AddItem",
                givingUp("productId" to STRING, *properties, required = listOf("productId") + required) +
                    (CLASS_KEYWORD to "shop.AddItem"),
            )

        private fun row(name: String, refused: String?, vararg releases: Manifest): Arguments =
            Arguments.of(name, releases.toList(), refused)

        @JvmStatic
        fun table(): List<Arguments> = refused() + refusedHowever() + controls()

        /** The sequences `main` records at a new major, as a client's break alone. */
        @Suppress("LongMethod") // One row a sequence.
        private fun refused(): List<Arguments> = listOf(
            row(
                "#8943: narrowed after it left schedules",
                "$CART.commands[AddItem].schema.note: type narrowed from [null, string] to [null, object]: $FORMER " +
                    "$KEY can no longer decode their stored command body (scheduled commands have no revision or " +
                    "@Upgrade). Keep the field optional or give it a default, or keep the former type",
                release(scheduled = true, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NOTE_OBJECT),
            ),
            row(
                "a required field added after it left schedules",
                "$CART.commands[AddItem].schema.note: required field added: $FORMER $KEY can no longer decode",
                release(scheduled = true),
                release(scheduled = false),
                release(scheduled = false, NOTE to STRING, required = listOf(NOTE)),
            ),
            row(
                "removed after it left schedules",
                "$CART.commands[AddItem]: formerly scheduled command removed: $FORMER $KEY can no longer decode " +
                    "their command when they fire. Keep the command, or if it was renamed keep its former name with " +
                    "@Alias(\"AddItem\")",
                release(scheduled = true),
                release(scheduled = false),
                release(scheduled = false, gone = true),
            ),
            row(
                "a former name dropped after it left schedules",
                "$CART.commands[AddItem].aliases: formerly scheduled command alias PutItem removed: $FORMER " +
                    "shop.cart.PutItem can no longer decode their command when they fire. Keep it with " +
                    "@Alias(\"PutItem\")",
                release(scheduled = true, aliases = listOf("PutItem")),
                release(scheduled = false, aliases = listOf("PutItem")),
                release(scheduled = false),
            ),
            row(
                "renamed by @Alias after it left schedules, then narrowed",
                "$CART.commands[PlaceItem].schema.note: type narrowed from [null, string] to [null, object]: " +
                    "$FORMER shop.cart.PlaceItem can no longer decode their stored command body",
                release(scheduled = true, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING, name = "PlaceItem", aliases = listOf("AddItem")),
                release(scheduled = false, NOTE to NOTE_OBJECT, name = "PlaceItem", aliases = listOf("AddItem")),
            ),
            row(
                "reader F1: a field removed after it left schedules, then back at another type",
                "$CART.commands[AddItem].schema.note: type narrowed from [null, string] to [null, object]: field " +
                    "'note' was previously removed from AddItem, so timers stored before its removal",
                release(scheduled = true, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to null),
                release(scheduled = false, NOTE to NOTE_OBJECT),
            ),
            row(
                "reader F2: unscheduled as it lost a field, then removed",
                "$CART.commands[AddItem]: formerly scheduled command removed: $FORMER $KEY can no longer decode",
                release(scheduled = true, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to null),
                release(scheduled = false, gone = true),
            ),
            row(
                "unscheduled, scheduled again, unscheduled, then narrowed",
                "$CART.commands[AddItem].schema.note: type narrowed from [null, string] to [null, object]: $FORMER",
                release(scheduled = true, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING),
                release(scheduled = true, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NOTE_OBJECT),
            ),
        )

        /** The same through a saga, a rename as it leaves, and the words of a command still scheduled with an entry. */
        private fun refusedHowever(): List<Arguments> = listOf(
            row(
                "scheduled by a saga, which stops scheduling it, then removed",
                "$CART.commands[AddItem]: formerly scheduled command removed: $FORMER $KEY can no longer decode",
                release(scheduled = true, bySaga = true),
                release(scheduled = false, bySaga = true),
                release(scheduled = false, bySaga = true, gone = true),
            ),
            row(
                "renamed by @Alias in the release that leaves schedules, then narrowed",
                "$CART.commands[PlaceItem].schema.note: type narrowed from [null, string] to [null, object]: $FORMER",
                release(scheduled = true, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING, name = "PlaceItem", aliases = listOf("AddItem")),
                release(scheduled = false, NOTE to NOTE_OBJECT, name = "PlaceItem", aliases = listOf("AddItem")),
            ),
            row(
                "still scheduled with an entry, then removed: refused in the words of a scheduled command",
                "$CART.commands[AddItem]: scheduled command removed: pending timers holding $KEY can no longer decode",
                release(scheduled = true, NOTE to NULLABLE_STRING),
                release(scheduled = true, NOTE to null),
                release(scheduled = true, gone = true),
            ),
            row(
                "renamed twice after it left schedules, the name between dropped: refused, as timers may hold it",
                "$CART.commands[PlaceItem]: formerly scheduled command removed: $FORMER shop.cart.PlaceItem can no " +
                    "longer decode their command when they fire. Keep the command, or if it was renamed keep its " +
                    "former name with @Alias(\"PlaceItem\")",
                release(scheduled = true),
                release(scheduled = false),
                release(scheduled = false, name = "PlaceItem", aliases = listOf("AddItem")),
                release(scheduled = false, name = "StoreItem", aliases = listOf("AddItem")),
            ),
        )

        /** What stays as `main` answers it. */
        private fun controls(): List<Arguments> = listOf(
            row(
                "control: a command never scheduled, removed, is a client's break alone",
                null,
                release(scheduled = false),
                release(scheduled = false),
                release(scheduled = false, gone = true),
            ),
            row(
                "control: a command never scheduled, narrowed, is a client's break alone",
                null,
                release(scheduled = false, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NULLABLE_STRING),
                release(scheduled = false, NOTE to NOTE_OBJECT),
            ),
            row(
                "control: renamed twice after it left schedules, every former name kept, as the refusal says",
                null,
                release(scheduled = true),
                release(scheduled = false),
                release(scheduled = false, name = "PlaceItem", aliases = listOf("AddItem")),
                release(scheduled = false, name = "StoreItem", aliases = listOf("AddItem", "PlaceItem")),
            ),
            row(
                "control: a field added optional after it left schedules",
                null,
                release(scheduled = true),
                release(scheduled = false),
                release(scheduled = false, NOTE to NULLABLE_STRING),
            ),
        )
    }
}
