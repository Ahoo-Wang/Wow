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

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.test.asserts.assert
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The frozen samples of this module, one directory per minor (`src/test/resources/frozen/<x.Y.0>/`), by the rule every
 * frozen sample keeps (#10425), which `:tck` has for the backends:
 *
 * - while the version of `gradle.properties` is a pre-release of `x.Y.0`, that directory is what today's writer writes,
 *   and `-Dwow-test.snapshot.update=true` rewrites it and no other;
 * - once `x.Y.0` is released its directory is never written again and no longer compared with the writer, only read;
 * - a released minor that never had one may write it once; a patch may not.
 */
internal object FrozenSamples {
    private const val UPDATE_PROP = "wow-test.snapshot.update"
    private val ROOT: Path = Path.of("src/test/resources/frozen")
    private val VERSION = Regex("""^version=(\d+)\.(\d+)\.(\d+)(-[0-9A-Za-z.-]+)?\s*$""", RegexOption.MULTILINE)
    private val MINOR = Regex("""^(\d+)\.(\d+)\.0$""")

    private data class Release(val major: Int, val minor: Int, val patch: Int, val preRelease: Boolean) {
        val directory: Path get() = ROOT.resolve("$major.$minor.0")
    }

    private val release: Release by lazy {
        val properties = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("gradle.properties") }.first { it.exists() }
        val match = checkNotNull(VERSION.find(properties.readText())) { "$properties names no version." }
        Release(
            major = match.groupValues[1].toInt(),
            minor = match.groupValues[2].toInt(),
            patch = match.groupValues[3].toInt(),
            preRelease = match.groupValues[4].isNotEmpty(),
        )
    }

    /** Holds [files], each a name and what today's writer writes, to the current minor's directory. */
    fun verifyOrUpdate(files: Map<String, String>) {
        val targets = files.mapKeys { (name, _) -> release.directory.resolve(name) }
        val unreleased = release.patch == 0 && release.preRelease
        if (System.getProperty(UPDATE_PROP) == "true") {
            if (!unreleased && targets.keys.all { it.exists() }) return
            check(unreleased || release.patch == 0 && targets.keys.none { it.exists() }) {
                "The frozen samples of the released ${release.directory} are never rewritten."
            }
            release.directory.createDirectories()
            targets.forEach { (file, content) -> file.writeText(content) }
            return
        }
        targets.forEach { (file, content) ->
            check(file.exists()) { "No frozen sample $file: run with -D$UPDATE_PROP=true to write it." }
            if (unreleased) {
                content.assert().describedAs("Frozen sample $file (rewrite with -D$UPDATE_PROP=true)")
                    .isEqualTo(file.readText())
            }
        }
    }

    /** The directory of each minor of the current major that has one, the earliest first. */
    fun directories(): List<Path> {
        if (!ROOT.exists()) return emptyList()
        return Files.list(ROOT).use { paths ->
            paths.filter { it.isDirectory() }.toList()
                .mapNotNull { path -> MINOR.matchEntire(path.name)?.destructured?.let { path to it } }
                .filter { (_, version) -> version.component1().toInt() == release.major }
                .sortedBy { (_, version) -> version.component2().toInt() }
                .map { (path, _) -> path }
        }
    }
}
