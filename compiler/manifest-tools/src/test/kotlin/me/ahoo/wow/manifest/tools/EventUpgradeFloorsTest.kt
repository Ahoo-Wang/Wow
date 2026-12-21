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
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.EventFloors
import me.ahoo.wow.manifest.tools.compat.UnreadableBaselineException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The gate keeps the earliest revision a typed consumer reads of an event of a published stream from rising (#7644,
 * D635 §6.2): a consumer on the JVM with the service's api reads an earlier revision through the `@Upgrade` functions
 * the event's class carries, which the compiler lists beside the module's fragment
 * ([Manifest.EVENT_UPGRADES_DIRECTORY]) and the baseline records (`eventUpgrades`). Each row records its first release,
 * then gates its second.
 */
class EventUpgradeFloorsTest {
    /**
     * One release of `ItemAdded`: its revision, the floor its class's upgrades give (its revision with none), whether
     * its aggregate publishes a stream, and whether the service compiles its class ([own]), which no consumer of
     * another context takes, rather than taking it from its api module.
     */
    class Release(
        val revision: Int,
        val floor: Int? = null,
        val published: Boolean = true,
        val own: Boolean = false,
    ) {
        override fun toString(): String = "revision $revision" + (floor?.let { ", floor $it" } ?: "") +
            (if (published) "" else ", no stream") + (if (own) ", own class" else "")
    }

    private val owner = "project ':shop-server'"

    /** What a baseline records of [this] release's floor: the floor, when below its revision. */
    private fun Release.recorded(): Map<String, Int> =
        floor?.takeIf { it < revision }?.let { mapOf(ITEM_ADDED to it) }.orEmpty()

    /** The files of one build, and the class path of the release it builds. */
    private class Build(val directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")
        val classes = File(directory, "build/classes")
    }

    private fun Release.manifest(version: String): Manifest {
        val manifest = BASELINE.itemAdded { it.copyWith(revision = revision) }
            .copyWith(service = ServiceInfo("shop-service", version))
        return if (published) manifest else manifest.context { it.copyWith(published = emptyList()) }
    }

    /** Builds [release]: its Manifest, and its module's floors on the class path. */
    private fun Build.build(release: Release, version: String = VERSION) {
        ManifestJson.write(release.manifest(version), current)
        classes.deleteRecursively()
        if (!release.own) floors(classes, mapOf(ITEM_ADDED to (release.floor ?: release.revision)))
    }

    private fun floors(entry: File, floors: Map<String, Any?>) {
        val file = File(entry, "${Manifest.EVENT_UPGRADES_DIRECTORY}/shop-domain.json")
        file.parentFile.mkdirs()
        file.writeText(ManifestJson.pretty(floors))
    }

    private fun Build.record(allowBreaking: Boolean = false) =
        ManifestTools.recordBaseline(current, baseline, allowBreaking, recordReport, owner, listOf(classes))

    private fun Build.gate(): Int = ManifestTools.checkCompatibility(baseline, current, report, owner, listOf(classes))

    /** Records [first] and gates it, then builds [second]. */
    private fun releases(directory: File, first: Release, second: Release): Build {
        val build = Build(directory)
        build.build(first)
        build.record()
        build.gate()
        build.build(second)
        return build
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("passing")
    fun `the gate should pass a release that keeps what a typed consumer reads`(
        first: Release,
        second: Release,
        @TempDir directory: File,
    ) {
        val build = releases(directory, first, second)
        build.record()
        build.gate()
        Baseline.read(build.baseline).eventUpgrades.assert().isEqualTo(second.recorded())
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("refused")
    fun `the gate should refuse a release that raises the earliest revision a typed consumer reads`(
        first: Release,
        second: Release,
        expected: String,
        @TempDir directory: File,
    ) {
        val build = releases(directory, first, second)
        val failure = assertThrows<IllegalStateException> { build.gate() }.message
        failure.assert().contains("breaking change(s) within its compatibility line 10", "$EVENT.upgrades", expected)
        build.report.readText().assert().contains("BREAKING $EVENT.upgrades: the earliest revision", expected)
        assertThrows<IllegalStateException> { build.record() }.message.assert().contains(expected)
        // A break of the contract, not of the service's own history: -PallowBreaking records it.
        build.record(allowBreaking = true)
        Baseline.read(build.baseline).eventUpgrades.assert().isEqualTo(second.recorded())
    }

    @Test
    fun `the refusal names the upgrade to move and the companion object to move it into`(@TempDir directory: File) {
        val build = releases(directory, Release(1), Release(2))
        assertThrows<IllegalStateException> { build.gate() }.message.assert().contains(
            "the earliest revision a typed consumer on the JVM reads of the event ItemAdded, which the published " +
                "stream wow.shop.cart.state carries, raised from 1 to 2",
            "a consumer that takes this api parks its records published at revision 1 for good, as nothing on the " +
                "event's class upgrades them. Write the @Upgrade functions of ItemAdded from revision 1 in the " +
                "companion object of shop.ItemAdded (a static method of a Java class), in its api module, not in the " +
                "domain module",
        )
    }

    @Test
    fun `a pre-release before a major's first version lets a floor rise`(@TempDir directory: File) {
        val build = releases(directory, Release(1), Release(2))
        ManifestJson.write(Release(2).manifest("11.0.0-rc.1"), build.current)
        build.record()
        build.recordReport.readText().assert().contains("BREAKING $EVENT.upgrades")
        build.gate()
    }

    @Test
    fun `the report says what each consumer reads of a published event whose revision rose`(@TempDir directory: File) {
        val build = releases(directory, Release(2, floor = 1), Release(3, floor = 1))
        build.record()
        build.recordReport.readText().assert().contains(
            "ADDITIVE $EVENT.revision: revision raised from 2 to 3. A typed consumer on the JVM with this api reads " +
                "its records from revision 1 on. A consumer generated from the Manifest reads revision 3 alone",
        )
    }

    @Test
    fun `the report says only what a generated consumer reads of an event whose class the service compiles`(
        @TempDir directory: File,
    ) {
        val build = releases(directory, Release(1, own = true), Release(2, own = true))
        build.record()
        build.recordReport.readText().assert().contains(
            "ADDITIVE $EVENT.revision: revision raised from 1 to 2. A consumer generated from the Manifest reads " +
                "revision 2 alone\n",
        )
    }

    @Test
    fun `the report says nothing of consumers for an event no stream carries`(@TempDir directory: File) {
        val build = releases(directory, Release(1, published = false), Release(2, floor = 1, published = false))
        build.record()
        build.recordReport.readText().assert().contains("ADDITIVE $EVENT.revision: revision raised from 1 to 2\n")
    }

    @Test
    fun `the floors of a jar on the class path are read`(@TempDir directory: File) {
        val build = releases(directory, Release(1), Release(2))
        val staged = File(directory, "staged").also { floors(it, mapOf(ITEM_ADDED to 1)) }
        val jar = File(directory, "shop-domain.jar")
        ZipOutputStream(jar.outputStream()).use { zip ->
            staged.walkTopDown().filter { it.isFile }.forEach { file ->
                zip.putNextEntry(ZipEntry(file.relativeTo(staged).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        ManifestTools.recordBaseline(build.current, build.baseline, false, build.recordReport, owner, listOf(jar))
        ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner, listOf(jar))
        Baseline.read(build.baseline).eventUpgrades.assert().isEqualTo(mapOf(ITEM_ADDED to 1))
    }

    @Test
    fun `a floor list that is not one of revisions fails naming where it was found`(@TempDir directory: File) {
        val build = releases(directory, Release(1), Release(2))
        floors(build.classes, mapOf(ITEM_ADDED to "one"))
        assertThrows<IllegalStateException> { build.gate() }.message.assert()
            .contains("shop-domain.json cannot be read as event upgrade floors", "at $ITEM_ADDED")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadableBaselines")
    fun `a baseline whose floors are not revisions is unreadable`(
        raw: String,
        expected: String,
        @TempDir directory: File,
    ) {
        val build = releases(directory, Release(2, floor = 1), Release(2, floor = 1))
        val recorded = build.baseline.readText()
        val floors = Regex("\"eventUpgrades\" : \\{[^}]*}")
        floors.containsMatchIn(recorded).assert().isTrue()
        build.baseline.writeText(recorded.replace(floors, "\"eventUpgrades\" : $raw"))
        assertThrows<UnreadableBaselineException> { Baseline.read(build.baseline) }.message.assert().contains(expected)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadableFloors")
    fun `a floor list that is not a JSON object of revisions fails naming it`(
        text: String,
        expected: String,
        @TempDir directory: File,
    ) {
        val build = releases(directory, Release(1), Release(2))
        File(build.classes, "${Manifest.EVENT_UPGRADES_DIRECTORY}/shop-domain.json").apply {
            parentFile.mkdirs()
            writeText(text)
        }
        assertThrows<IllegalStateException> { build.gate() }.message.assert()
            .contains("shop-domain.json cannot be read as event upgrade floors", expected)
    }

    @Test
    fun `what else lies on the class path is no floor list`(@TempDir directory: File) {
        val build = releases(directory, Release(1), Release(2, floor = 1))
        // Beside the list: a file that is no JSON, and a file on a class path entry that is neither a directory nor a jar.
        File(build.classes, "${Manifest.EVENT_UPGRADES_DIRECTORY}/notes.txt").writeText("not a floor list")
        val jar = File(directory, "other.jar")
        ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("${Manifest.EVENT_UPGRADES_DIRECTORY}/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("${Manifest.EVENT_UPGRADES_DIRECTORY}/notes.txt"))
            zip.write("not a floor list".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("META-INF/wow/other.json"))
            zip.write("[]".toByteArray())
            zip.closeEntry()
        }
        val classpath = listOf(build.classes, jar, File(directory, "classes.zip").apply { writeText("") })
        ManifestTools.recordBaseline(build.current, build.baseline, false, build.recordReport, owner, classpath)
        ManifestTools.checkCompatibility(build.baseline, build.current, build.report, owner, classpath)
        Baseline.read(build.baseline).eventUpgrades.assert().isEqualTo(mapOf(ITEM_ADDED to 1))
    }

    @Test
    fun `a floor at the event's revision is not recorded`(@TempDir directory: File) {
        val build = releases(directory, Release(2), Release(2, floor = 2))
        build.record()
        build.gate()
        Baseline.read(build.baseline).eventUpgrades.assert().isEmpty()
    }

    @Test
    fun `the refusal names a nested class by its source name, and an event of no class as such`() {
        val published = BASELINE.itemAdded { it.copyWith(revision = 2) }
        // The class its schema names, not the schema's key, which is the event's name in its contract.
        val nested = published.def(
            "shop.ItemAdded",
            published.defs.getValue("shop.ItemAdded").let { it as Map<*, *> }
                .mapKeys { it.key.toString() } + (CLASS_KEYWORD to "shop.Cart\$ItemAdded"),
        )
        val floors = EventFloors(emptyMap(), mapOf(ITEM_ADDED to 2))
        fun refusal(current: Manifest) = ManifestCompatibility.compare(
            BASELINE,
            current,
            emptyList(),
            "baseline",
            "current",
            floors = floors,
        ).breaking.single { it.path == "$EVENT.upgrades" }.description
        refusal(nested).assert().contains("in the companion object of shop.Cart.ItemAdded (")
        refusal(published.itemAdded { it.copyWith(schema = "inline") }).assert()
            .contains("in the companion object of the event's class (")
    }

    @Test
    fun `a renamed event is judged by its former name in the baseline and its new one in the build`() {
        val baseline = BASELINE.itemAdded { it.copyWith(revision = 2) }
        val renamed = baseline.itemAdded { it.copyWith(name = "ItemPut", aliases = listOf("ItemAdded")) }
        fun upgrades(recorded: Map<String, Int>, built: Map<String, Int>) = ManifestCompatibility.compare(
            baseline,
            renamed,
            emptyList(),
            "baseline",
            "current",
            floors = EventFloors(recorded, built),
        ).breaking.filter { it.path.endsWith(".upgrades") }.map { it.description }
        upgrades(mapOf(ITEM_ADDED to 1), mapOf("shop.cart.ItemPut" to 1)).assert().isEmpty()
        upgrades(mapOf(ITEM_ADDED to 1), mapOf("shop.cart.ItemPut" to 2)).single().assert()
            .contains("of the event ItemPut", "raised from 1 to 2")
        // The baseline's floor is its former name's: one under the new name is no record of the event's.
        upgrades(mapOf("shop.cart.ItemPut" to 1), mapOf("shop.cart.ItemPut" to 2)).assert().isEmpty()
        // The build's is the new name's: one under the former name is no event of the build's, which is not judged.
        upgrades(mapOf(ITEM_ADDED to 1), mapOf(ITEM_ADDED to 2)).assert().isEmpty()
    }

    @Test
    fun `the comparison without a class path judges no floor`() {
        val report = ManifestCompatibility.compare(BASELINE, BASELINE.itemAdded { it.copyWith(revision = 2) })
        report.breaking.assert().isEmpty()
        report.render().assert().contains("ADDITIVE $EVENT.revision: revision raised from 1 to 2\n")
    }

    companion object {
        private const val VERSION = "10.1.0"
        private const val ITEM_ADDED = "shop.cart.ItemAdded"
        private const val EVENT = "$CART.events[ItemAdded]"

        @JvmStatic
        fun unreadableBaselines(): List<Arguments> = listOf(
            Arguments.of("[ 1 ]", "at eventUpgrades: expected a JSON object, got array"),
            Arguments.of("{ \"$ITEM_ADDED\" : \"1\" }", "at eventUpgrades.$ITEM_ADDED: expected a revision of 1"),
            Arguments.of("{ \"$ITEM_ADDED\" : 4294967297 }", "at eventUpgrades.$ITEM_ADDED: expected a revision of 1"),
            Arguments.of("{ \"$ITEM_ADDED\" : 0 }", "at eventUpgrades.$ITEM_ADDED: expected a revision of 1"),
        )

        @JvmStatic
        fun unreadableFloors(): List<Arguments> = listOf(
            Arguments.of("{ \"$ITEM_ADDED\" : ", ""),
            Arguments.of("[ 1 ]", "expected a JSON object of revisions"),
            Arguments.of("{ \"$ITEM_ADDED\" : 1.5 }", "at $ITEM_ADDED, expected a revision of 1 or more"),
        )

        /** D635 §6.2's rows that pass, today and after. */
        @JvmStatic
        fun passing(): List<Arguments> = listOf(
            // Revision 1 -> 2 with the upgrade from 1 on the event's class.
            Arguments.of(Release(1), Release(2, floor = 1)),
            // Revision 2, read from 2 alone, -> 3 with the upgrade from 2 on the class: the floor stays 2.
            Arguments.of(Release(2), Release(3, floor = 2)),
            // The event as the baseline has it, with or without upgrades on its class.
            Arguments.of(Release(2, floor = 1), Release(2, floor = 1)),
            Arguments.of(Release(2), Release(2)),
            // An upgrade added to the class at the same revision lowers the floor.
            Arguments.of(Release(2), Release(2, floor = 1)),
            // An aggregate that publishes no stream has no typed consumer of its events.
            Arguments.of(Release(1, published = false), Release(2, published = false)),
            Arguments.of(Release(2, floor = 1, published = false), Release(2, published = false)),
            // A class the service compiles, which no consumer of another context takes: a one-module service.
            Arguments.of(Release(1, own = true), Release(2, own = true)),
            Arguments.of(Release(2, floor = 1), Release(3, own = true)),
        )

        /** D635 §6.2's rows the gate refuses, each passing on `main`. */
        @JvmStatic
        fun refused(): List<Arguments> = listOf(
            // Revision 1 -> 2 with the upgrade from 1 left in the domain module.
            Arguments.of(Release(1), Release(2), "raised from 1 to 2"),
            // The same revision, the upgrade from 1 gone from the class.
            Arguments.of(Release(2, floor = 1), Release(2), "raised from 1 to 2"),
            // Revision 2, read from 1, -> 3 with the upgrade from 2 alone on the class.
            Arguments.of(Release(2, floor = 1), Release(3, floor = 2), "raised from 1 to 2"),
            // Revision 1 -> 3 with neither upgrade on the class.
            Arguments.of(
                Release(1),
                Release(3),
                "raised from 1 to 3: a consumer that takes this api parks its records published at revisions 1 to 2",
            ),
        )
    }
}
