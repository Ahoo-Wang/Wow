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
import me.ahoo.wow.api.annotation.InternalWowApi
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Shared release-version parsing, directory discovery, and pre-release/released update rules for persisted sample
 * regression tests across backends (#10425).
 */
@InternalWowApi
object FrozenSamplesSupport {
    const val UPDATE_PROP: String = "wow-test.snapshot.update"

    @InternalWowApi
    data class FrozenRelease(
        val raw: String,
        val major: Int,
        val minor: Int,
        val patch: Int,
        val preRelease: String?,
    ) : Comparable<FrozenRelease> {
        val minorDirectory: String get() = "$major.$minor.0"
        val isPreReleaseOfMinor: Boolean get() = patch == 0 && preRelease != null
        val isMinorRelease: Boolean get() = patch == 0

        override fun compareTo(other: FrozenRelease): Int =
            compareValuesBy(this, other, FrozenRelease::major, FrozenRelease::minor, FrozenRelease::patch)

        @InternalWowApi
        companion object {
            private val VERSION = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$""")
            private val MINOR_DIR = Regex("""^(\d+)\.(\d+)\.0$""")

            fun parse(raw: String): FrozenRelease {
                val match = requireNotNull(VERSION.matchEntire(raw.trim())) {
                    "Unexpected project version in gradle.properties: '$raw'"
                }
                return FrozenRelease(
                    raw = raw.trim(),
                    major = match.groupValues[1].toInt(),
                    minor = match.groupValues[2].toInt(),
                    patch = match.groupValues[3].toInt(),
                    preRelease = match.groupValues[4].takeIf { it.isNotEmpty() },
                )
            }

            fun isMinorDirectory(name: String): Boolean = MINOR_DIR.matches(name)
        }
    }

    fun currentProjectRelease(start: Path = Path.of("").toAbsolutePath()): FrozenRelease {
        val properties = findGradleProperties(start)
        val raw = properties.readLines()
            .firstOrNull { it.startsWith("version=") }
            ?.substringAfter("version=")
            ?.trim()
            ?: error("Missing version= in $properties")
        return FrozenRelease.parse(raw)
    }

    /**
     * Lists versioned `frozen/<x.Y.0>/` directories under [root] belonging to [major], sorted by semantic version.
     */
    fun versionedDirectories(root: Path, major: Int): List<Path> {
        if (!root.exists()) return emptyList()
        return Files.list(root).use { stream ->
            stream.filter { it.isDirectory() && FrozenRelease.isMinorDirectory(it.name) }
                .map { it to FrozenRelease.parse(it.name) }
                .filter { (_, parsed) -> parsed.major == major }
                .toList()
                .sortedBy { (_, parsed) -> parsed }
                .map { (path, _) -> path }
        }
    }

    /**
     * Enforces the `#10425` writer contract for [files] (`fileName -> content`) under `[root]/[release.minorDirectory]`:
     * - Under `-Dwow-test.snapshot.update=true`:
     *   - Pre-releases of `x.Y.0` always rewrite ONLY `frozen/x.Y.0/`.
     *   - A stable `x.Y.0` release with a *missing* directory (a minor that skipped RCs) may create `frozen/x.Y.0/`.
     *   - An *existing* released `frozen/x.Y.0/` directory is NEVER rewritten (returns cleanly without modifying it).
     *   - A patch release (`x.Y.Z`, `Z > 0`) with a missing directory is refused.
     * - Without the update switch:
     *   - Every expected file in `frozen/<minor>/` must exist.
     *   - While [release] is a pre-release of `x.Y.0`, every file must match [files] byte-for-byte.
     *   - From `x.Y.0` on, contents are not compared against today's writer.
     */
    fun verifyOrUpdateReleaseDirectory(
        root: Path,
        release: FrozenRelease,
        files: Map<String, String>,
        update: Boolean,
        storeLabel: String,
    ) {
        val dir = root.resolve(release.minorDirectory)
        val targets = files.keys.associateWith { dir.resolve(it) }
        val allExist = targets.values.all { it.exists() }
        val anyExists = targets.values.any { it.exists() }
        if (update) {
            if (!release.isPreReleaseOfMinor && allExist) {
                return
            }
            check(release.isPreReleaseOfMinor || (release.isMinorRelease && !anyExists)) {
                "Refusing to rewrite released frozen $storeLabel sample directory $dir under version ${release.raw}."
            }
            dir.createDirectories()
            files.forEach { (name, content) ->
                targets.getValue(name).writeText(content)
            }
            return
        }
        check(allExist) {
            "Missing frozen $storeLabel sample directory for ${release.minorDirectory} (version ${release.raw}): " +
                "expected ${targets.values.joinToString(", ")}. Re-run with -D$UPDATE_PROP=true to record it."
        }
        if (release.isPreReleaseOfMinor) {
            files.forEach { (name, content) ->
                content.assert()
                    .describedAs("Frozen $storeLabel sample ${release.minorDirectory}/$name drifted")
                    .isEqualTo(targets.getValue(name).readText())
            }
        }
    }

    internal fun findGradleProperties(start: Path = Path.of("").toAbsolutePath()): Path {
        var dir: Path? = start.toAbsolutePath()
        while (dir != null) {
            val candidate = dir.resolve("gradle.properties")
            if (candidate.exists()) return candidate
            dir = dir.parent
        }
        error("Could not locate root gradle.properties from ${start.toAbsolutePath()}")
    }
}
