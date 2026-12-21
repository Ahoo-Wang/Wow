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
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import me.ahoo.wow.manifest.tools.compat.Baseline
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
    /** One release of `ItemAdded`: its revision, and the floor its class's upgrades give, null for none. */
    class Release(val revision: Int, val floor: Int? = null, val published: Boolean = true) {
        override fun toString(): String = "revision $revision" + (floor?.let { ", floor $it" } ?: "") +
            (if (published) "" else ", no stream")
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
        release.floor?.let { floors(classes, mapOf(ITEM_ADDED to it)) }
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

    @Test
    fun `a baseline floor that is not a revision is unreadable`(@TempDir directory: File) {
        val build = releases(directory, Release(2, floor = 1), Release(2, floor = 1))
        build.baseline.writeText(build.baseline.readText().replace("\"$ITEM_ADDED\" : 1", "\"$ITEM_ADDED\" : 0"))
        assertThrows<UnreadableBaselineException> { Baseline.read(build.baseline) }.message.assert()
            .contains("at eventUpgrades.$ITEM_ADDED: expected a revision of 1 or more")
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
