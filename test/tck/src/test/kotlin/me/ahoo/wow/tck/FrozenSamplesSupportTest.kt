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

package me.ahoo.wow.tck

import me.ahoo.test.asserts.assert
import me.ahoo.wow.tck.FrozenSamplesSupport.FrozenRelease
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

class FrozenSamplesSupportTest {
    @Test
    fun `parses, orders, and rejects release versions`() {
        val rc = FrozenRelease.parse(" 10.0.0-rc.32 ")
        rc.raw.assert().isEqualTo("10.0.0-rc.32")
        rc.major.assert().isEqualTo(10)
        rc.minor.assert().isEqualTo(0)
        rc.patch.assert().isEqualTo(0)
        rc.preRelease.assert().isEqualTo("rc.32")
        rc.minorDirectory.assert().isEqualTo("10.0.0")
        rc.isPreReleaseOfMinor.assert().isTrue()
        rc.isMinorRelease.assert().isTrue()

        val ga = FrozenRelease.parse("10.0.0")
        ga.preRelease.assert().isNull()
        ga.isPreReleaseOfMinor.assert().isFalse()
        ga.isMinorRelease.assert().isTrue()

        val patch = FrozenRelease.parse("10.0.1")
        patch.minorDirectory.assert().isEqualTo("10.0.0")
        patch.isPreReleaseOfMinor.assert().isFalse()
        patch.isMinorRelease.assert().isFalse()

        val patchRc = FrozenRelease.parse("10.0.1-rc.1")
        patchRc.isPreReleaseOfMinor.assert().isFalse()
        patchRc.isMinorRelease.assert().isFalse()

        listOf(
            FrozenRelease.parse("11.0.0"),
            FrozenRelease.parse("10.2.0"),
            FrozenRelease.parse("10.0.1"),
            FrozenRelease.parse("10.0.0"),
        ).sorted().map { it.raw }.assert().containsExactly("10.0.0", "10.0.1", "10.2.0", "11.0.0")

        assertThrows<IllegalArgumentException> { FrozenRelease.parse("not-a-version") }
        assertThrows<IllegalArgumentException> { FrozenRelease.parse("10.0") }
    }

    @Test
    fun `currentProjectRelease reads root gradle properties and fails cleanly when missing`(@TempDir tempDir: Path) {
        val current = FrozenSamplesSupport.currentProjectRelease()
        current.major.assert().isGreaterThanOrEqualTo(10)

        val validRoot = tempDir.resolve("valid").apply { createDirectories() }
        validRoot.resolve("gradle.properties").writeText("org.gradle.caching=true\nversion=10.3.0-rc.1\n")
        val nested = validRoot.resolve("sub/module").apply { createDirectories() }
        FrozenSamplesSupport.currentProjectRelease(nested).raw.assert().isEqualTo("10.3.0-rc.1")

        val noVersion = tempDir.resolve("no-version").apply { createDirectories() }
        noVersion.resolve("gradle.properties").writeText("org.gradle.caching=true\n")
        assertThrows<IllegalStateException> { FrozenSamplesSupport.currentProjectRelease(noVersion) }

        val isolated = tempDir.resolve("no-gradle-props").apply { createDirectories() }
        assertThrows<IllegalStateException> { FrozenSamplesSupport.findGradleProperties(isolated) }
    }

    @Test
    fun `versionedDirectories filters to minor directories of the requested major and handles missing roots`(
        @TempDir tempDir: Path,
    ) {
        FrozenSamplesSupport.versionedDirectories(tempDir.resolve("does-not-exist"), major = 10)
            .assert().isEmpty()

        val root = tempDir.resolve("frozen").apply { createDirectories() }
        root.resolve("10.2.0").createDirectories()
        root.resolve("10.0.0").createDirectories()
        root.resolve("10.1.0").createDirectories()
        root.resolve("9.9.0").createDirectories()
        root.resolve("10.0.1").createDirectories()
        root.resolve("scratch").createDirectories()
        root.resolve("10.3.0").writeText("regular file, not a directory\n")
        root.resolve("README.md").writeText("stray file\n")

        FrozenSamplesSupport.versionedDirectories(root, major = 10).map { it.name }
            .assert().containsExactly("10.0.0", "10.1.0", "10.2.0")
    }

    @Test
    fun `pre-release update rewrites only its own minor directory and verifies drift when update is off`(
        @TempDir root: Path,
    ) {
        val dir10 = root.resolve("10.0.0").apply { createDirectories() }
        dir10.resolve("a.json").writeText("{\"v\":\"10.0.0\"}\n")
        dir10.resolve("b.sql").writeText("-- 10.0.0\n")

        val rc11 = FrozenRelease.parse("10.1.0-rc.1")
        val initial = mapOf("a.json" to "{\"v\":1}\n", "b.sql" to "-- v1\n")
        val updated = mapOf("a.json" to "{\"v\":2}\n", "b.sql" to "-- v2\n")

        // Missing directory fails when update=false.
        assertThrows<IllegalStateException> {
            FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, rc11, initial, update = false, "TestStore")
        }

        // Pre-release update=true creates 10.1.0/ and then rewrites it on subsequent update=true calls.
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, rc11, initial, update = true, "TestStore")
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, rc11, initial, update = false, "TestStore")
        assertThrows<AssertionError> {
            FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, rc11, updated, update = false, "TestStore")
        }
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, rc11, updated, update = true, "TestStore")

        root.resolve("10.1.0/a.json").readText().assert().isEqualTo("{\"v\":2}\n")
        root.resolve("10.1.0/b.sql").readText().assert().isEqualTo("-- v2\n")
        // Earlier released directory stays untouched.
        dir10.resolve("a.json").readText().assert().isEqualTo("{\"v\":\"10.0.0\"}\n")
        dir10.resolve("b.sql").readText().assert().isEqualTo("-- 10.0.0\n")
    }

    @Test
    fun `released directories stay immutable while missing brand-new stable minors may be recorded once`(
        @TempDir root: Path,
    ) {
        val dir10 = root.resolve("10.0.0").apply { createDirectories() }
        dir10.resolve("a.json").writeText("{\"released\":true}\n")
        dir10.resolve("b.sql").writeText("-- released\n")

        val ga = FrozenRelease.parse("10.0.0")
        val patch = FrozenRelease.parse("10.0.1")
        val nextMinor = FrozenRelease.parse("10.1.0")
        val changed = mapOf("a.json" to "{\"released\":false}\n", "b.sql" to "-- changed\n")

        // Existing released 10.0.0 is never rewritten or compared under GA or patch, even with update=true.
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, ga, changed, update = false, "TestStore")
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, ga, changed, update = true, "TestStore")
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, patch, changed, update = true, "TestStore")
        dir10.resolve("a.json").readText().assert().isEqualTo("{\"released\":true}\n")
        dir10.resolve("b.sql").readText().assert().isEqualTo("-- released\n")

        // A brand-new stable minor with no RC records its missing directory once, then locks it.
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, nextMinor, changed, update = true, "TestStore")
        root.resolve("10.1.0/a.json").readText().assert().isEqualTo("{\"released\":false}\n")
        val later = mapOf("a.json" to "{\"later\":true}\n", "b.sql" to "-- later\n")
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, nextMinor, later, update = true, "TestStore")
        root.resolve("10.1.0/a.json").readText().assert().isEqualTo("{\"released\":false}\n")

        // A partial directory (only some expected files exist) is refused on stable update=true.
        val partialDir = root.resolve("10.2.0").apply { createDirectories() }
        partialDir.resolve("a.json").writeText("{\"partial\":true}\n")
        assertThrows<IllegalStateException> {
            FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(
                root,
                FrozenRelease.parse("10.2.0"),
                changed,
                update = true,
                "TestStore",
            )
        }

        // A patch release with a missing minor directory is refused even with update=true.
        assertThrows<IllegalStateException> {
            FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(
                root,
                FrozenRelease.parse("10.3.1"),
                changed,
                update = true,
                "TestStore",
            )
        }
    }
}
